package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.util.List;

/**
 * «Экран открытого чата»: то, что Raine видит, открыв переписку.
 * Шапка, сами сообщения и указания, как себя вести в чате этого типа.
 */
public final class ChatScreen {

    private final MessageFormatter formatter;

    /** Приписки к сообщениям истории — подключаются снаружи. */
    private final List<HistoryNote> notes = new java.util.ArrayList<>();

    /** У скольких последних сообщений разглядывать вложения. */
    private int recentDepth = 8;

    /**
     * Сколько знаков истории отдавать модели за одно открытие чата. Описания
     * вложений бывают огромными (страница кода, длинное видео), и без предела
     * один «open» выедал весь контекст момента — она не успевала ничего
     * ответить. Старое отрезаем, свежее оставляем: разговор идёт с конца.
     */
    private static final int MAX_HISTORY_CHARS = 12_000;

    public ChatScreen recentDepth(int depth) {
        this.recentDepth = depth;
        return this;
    }

    public MessageFormatter formatter() {
        return formatter;
    }

    public ChatScreen(MessageFormatter formatter) {
        this.formatter = formatter;
    }

    public ChatScreen note(HistoryNote note) {
        notes.add(note);
        return this;
    }

    /**
     * @param text текст для модели
     * @param kind тип чата — по нему вызывающий решает, какие инструменты выдать
     */
    public record Screen(String text, ChatKind kind) {}

    /** @param messages от старых к новым — порядок чтения переписки */
    public Screen render(TdApi.Chat chat, List<TdApi.Message> messages, MessageFormatter.ChatView view) {
        ChatKind kind = ChatKind.of(chat);

        String header = "You switched to the chat \"%s\" in Telegram (chat_id=%d). You see last messages:\n"
                .formatted(ControlMarkers.attr(chat.title), chat.id);
        List<String> renderedMessages = new java.util.ArrayList<>(messages.size());

        if (messages.isEmpty()) {
            renderedMessages.add("This chat is empty. There is no visible conversation history.\n");
        }

        // вложения свежих сообщений разглядываются заранее и все сразу: по одному
        // это минута молчания, пока собеседник смотрит на непрочитанное
        int from = Math.max(0, messages.size() - recentDepth);
        List<TdApi.Message> recent = messages.subList(from, messages.size());
        MediaAhead.look(formatter.media(), recent);

        for (TdApi.Message message : messages) {
            String rendered = recent.contains(message)
                    ? formatter.format(message, view)
                    : formatter.formatBriefly(message, view);
            for (HistoryNote note : notes) {
                rendered = note.addTo(chat, message, rendered);
            }
            renderedMessages.add(rendered);
        }

        StringBuilder text = new StringBuilder(header);
        int first = renderedMessages.size();
        int length = 0;
        while (first > 0) {
            int next = renderedMessages.get(first - 1).length();
            // Always keep the newest message whole, even if it exceeds the budget.
            if (first < renderedMessages.size() && length + next > MAX_HISTORY_CHARS) break;
            length += next;
            first--;
        }
        if (first > 0) {
            text.append("(Earlier messages are omitted — you see the most recent part of the chat.)\n");
        }
        for (int i = first; i < renderedMessages.size(); i++) text.append(renderedMessages.get(i));

        // вайб чата: модель видит, как здесь принято общаться, и подстраивается
        // под энергию. Анализ только чужих сообщений — свои не учитываются
        int vibeFrom = Math.max(0, Math.min(first, messages.size()));
        String vibe = ChatVibe.describe(messages.subList(vibeFrom, messages.size()), view.myId());
        if (!vibe.isEmpty()) {
            text.append('\n').append(vibe).append('\n');
        }

        text.append("\nChat type: ").append(kind.name()).append('\n');
        // пояснение, что физически можно в чате такого типа: она не должна
        // пытаться ответить в канал или гадать, чем личный чат отличается
        text.append(switch (kind) {
            case DM -> "This is a private chat with %s.\n".formatted(ControlMarkers.attr(chat.title));
            case GROUP -> "This is a group chat called \"%s\".\n".formatted(ControlMarkers.attr(chat.title));
            case CHANNEL -> "This is a channel: you can't respond in telegram channels. "
                    + "You can still react, share a post (#forward_message), or save it to your meme box.\n";
        });
        return new Screen(text.toString(), kind);
    }
}
