package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;

/**
 * Текст уведомления — то, что Raine видит, не открывая чат.
 * <p>
 * Содержимого сообщения здесь намеренно нет: как на экране блокировки,
 * видно только от кого пришло. Чтобы прочитать, нужно открыть чат.
 */
public final class Notifications {

    private Notifications() {}

    /** Открывающий тег: по нему же уведомление ищут, когда чат уже открыт и оно устарело. */
    public static String openingTag(long chatId) {
        return "<notification chat_id=\"%d\">\n".formatted(chatId);
    }

    public static String directMessage(TdApi.Chat chat) {
        return wrap(chat.id, "You received a direct message from %s (chat_id = %d)"
                .formatted(ControlMarkers.attr(chat.title), chat.id));
    }

    public static String groupMessage(TdApi.Chat chat, String senderName, long senderId, String messageText, String replyContext) {
        StringBuilder body = new StringBuilder();
        body.append("%s (user_id = %d) sent a message in group chat \"%s\" (chat_id = %d)"
                .formatted(ControlMarkers.attr(senderName), senderId, ControlMarkers.attr(chat.title), chat.id));

        if (replyContext != null && !replyContext.isBlank()) {
            body.append("\n[Reply to: ").append(ControlMarkers.sanitize(replyContext)).append("]");
        }

        if (messageText != null && !messageText.isBlank()) {
            // обрезка по кодовым точкам: substring режет эмодзи пополам и
            // оставляет полусуррогат
            String preview = ControlMarkers.cut(messageText, 120);
            body.append("\nMessage: ").append(ControlMarkers.sanitize(preview));
        }

        body.append("\nIn a group you don't answer every message. Read the room, then speak only if ")
                .append("you actually have something to add — a joke, an opinion, a fact, a question. ")
                .append("Staying quiet is normal here. ")
                .append("Only respond if it's addressed to you (reply to your message, mention, direct question) ")
                .append("or you genuinely have something to say.");

        return wrap(chat.id, body.toString());
    }

    public static String channelPost(TdApi.Chat chat) {
        return wrap(chat.id, "Channel \"%s\" (chat_id=%d) created a new post"
                .formatted(ControlMarkers.attr(chat.title), chat.id));
    }

    private static String wrap(long chatId, String body) {
        return openingTag(chatId) + body + "\n</notification>\n"
                + "You don't have any chat open. Use #open_chat_by_id with the chat_id above to open it. "
                + "You don't have to answer right now: if you're busy or it doesn't need a reply "
                + "this second, #leave_on_read with the same chat_id lets you read it and come back later. "
                + "Silence is allowed — pretending you replied is not.";
    }
}
