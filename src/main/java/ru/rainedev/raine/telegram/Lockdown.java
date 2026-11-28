package ru.rainedev.raine.telegram;

import it.tdlight.jni.TdApi;
import ru.rainedev.raine.phone.ChatKind;

/**
 * С кем вообще позволено разговаривать.
 * <p>
 * Ограничение проверяется и на входящих, и при попытке открыть чат самой.
 * Фильтровать только уведомления недостаточно: найдя человека поиском, она
 * открыла бы чат по идентификатору и написала бы в обход запрета.
 * <p>
 * Она — самостоятельная личность, никому не подчинённая: никакого режима
 * «только владелец» здесь нет и быть не может.
 */
public final class Lockdown {

    public enum Mode {
        /** Разговаривает со всеми. */
        NONE,
        /** Только с теми, кто записан в контакты. */
        CONTACTS_ONLY;

        public static Mode of(String value) {
            // опечатка в настройке не должна молча открывать её всему миру:
            // незнакомое значение трактуется как самый строгий режим
            return switch (value == null ? "" : value.trim().toLowerCase()) {
                case "none", "public", "everyone" -> NONE;
                case "contacts", "contacts_only" -> CONTACTS_ONLY;
                default -> CONTACTS_ONLY;
            };
        }
    }

    private volatile Mode mode;
    private final long accountId;
    private volatile boolean allowChannels;

    public Lockdown(Mode mode, long accountId) {
        this(mode, accountId, true);
    }

    /**
     * @param allowChannels читать ли каналы, когда круг общения сужен. Обычно да:
     *                      канал — это лента, а не собеседник. Но иногда хочется
     *                      тишины совсем
     */
    public Lockdown(Mode mode, long accountId, boolean allowChannels) {
        this.mode = mode;
        this.accountId = accountId;
        this.allowChannels = allowChannels;
    }

    public Mode mode() {
        return mode;
    }

    /** Круг общения меняется на ходу: правка настроек не должна требовать перезапуска. */
    public void mode(Mode mode) {
        this.mode = mode;
    }

    public void allowChannels(boolean allowed) {
        this.allowChannels = allowed;
    }

    public boolean allowsChannels() {
        return allowChannels;
    }

    public boolean allows(TdApi.Chat chat, boolean isContact) {
        if (mode == Mode.NONE || chat == null) {
            return mode == Mode.NONE;
        }
        // каналы — это лента новостей: ответить туда нельзя, и написать ей оттуда
        // тоже. Читать их не запрещаем даже в строгом режиме
        if (ChatKind.of(chat) == ChatKind.CHANNEL) {
            return allowChannels;
        }
        // чат с собой (saved messages) — это она сама, не собеседник
        if (chat.type instanceof TdApi.ChatTypePrivate priv && priv.userId == accountId) {
            return true;
        }
        // групповой чат, в котором она состоит, — это круг знакомых по определению:
        // её туда позвали, и переписка там общая, а не личная
        return ChatKind.of(chat) == ChatKind.GROUP || isContact;
    }

    public boolean allowsSender(long senderId, boolean isContact) {
        if (mode == Mode.NONE) {
            return true;
        }
        // самой себе — всегда: заметки в saved messages никто не фильтрует
        return senderId == accountId || isContact;
    }
}
