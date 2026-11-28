package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * Превращает сообщение Telegram в разметку, которую видит модель.
 * <p>
 * Это часть имитации телефона: модель не работает с объектами Telegram,
 * она «читает переписку» в виде тегов {@code <message sender="..">}.
 */
public final class MessageFormatter {

    /** Разрешает имя по идентификатору пользователя или чата. */
    @FunctionalInterface
    public interface NameResolver {
        String nameOf(long id);
    }

    /**
     * Подсказка пола по идентификатору. Пустая строка — неизвестно.
     * «f» — женский, «m» — мужской. Нужна, чтобы модель не писала
     * «он сказал» про девушку или «она написал» про парня.
     */
    @FunctionalInterface
    public interface GenderResolver {
        String genderOf(long id);

        GenderResolver UNKNOWN = id -> "";
    }

    /** Достаёт сообщение, на которое отвечают. Пусто, если удалено или недоступно. */
    @FunctionalInterface
    public interface ReplyLookup {
        Optional<TdApi.Message> find(long chatId, long messageId);

        ReplyLookup NONE = (chatId, messageId) -> Optional.empty();
    }

    /**
     * Время сообщений показывается в локальной зоне сервера, а не в UTC.
     * Иначе модель видит «02:00» у сообщения, отправленного в 05:00 по Москве,
     * и начинает путаться: «он написал в 5 утра» / «сейчас 2 ночи».
     */
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
                    .withZone(java.time.ZoneId.systemDefault());

    private final NameResolver names;
    private final ReplyLookup replies;
    private final MediaDescriber media;
    private final GenderResolver genders;
    private final java.util.function.LongPredicate knownTelegramBot;

    public MessageFormatter(NameResolver names, ReplyLookup replies) {
        this(names, replies, MediaDescriber.NONE, GenderResolver.UNKNOWN);
    }

    public MessageFormatter(NameResolver names, ReplyLookup replies, MediaDescriber media) {
        this(names, replies, media, GenderResolver.UNKNOWN);
    }

    public MessageFormatter(NameResolver names, ReplyLookup replies, MediaDescriber media,
                            GenderResolver genders) {
        this(names, replies, media, genders, id -> false);
    }

    public MessageFormatter(NameResolver names, ReplyLookup replies, MediaDescriber media,
                            GenderResolver genders, java.util.function.LongPredicate knownTelegramBot) {
        this.names = names;
        this.replies = replies;
        this.media = media;
        this.genders = genders;
        this.knownTelegramBot = knownTelegramBot;
    }

    /**
     * Состояние чата, нужное для разметки.
     *
     * @param myId                    идентификатор самой Raine — её сообщения не помечаются непрочитанными
     * @param lastReadInboxMessageId  граница прочитанного
     */
    public record ChatView(long myId, long lastReadInboxMessageId) {}

    MediaDescriber media() {
        return media;
    }

    public String format(TdApi.Message message, ChatView view) {
        return format(message, view, "message", false);
    }

    /**
     * @param isTarget пометка «вот это искали» ставится атрибутом в самом теге,
     *                 а не строкой сверху: так она не путается с содержимым
     *                 соседнего сообщения
     */
    public String format(TdApi.Message message, ChatView view, boolean isTarget) {
        return format(message, view, "message", isTarget);
    }

    /**
     * То же, но без разглядывания вложений: у старых сообщений в истории видно
     * только их тип. Разобрать десяток картинок стоит минуту, а разговор идёт
     * про последние из них — за остальными всегда можно вернуться поиском.
     */
    public String formatBriefly(TdApi.Message message, ChatView view) {
        return new MessageFormatter(names, replies, MediaDescriber.NONE, genders, knownTelegramBot).format(message, view);
    }

    private String format(TdApi.Message message, ChatView view, String tag) {
        return format(message, view, tag, false);
    }

    private String format(TdApi.Message message, ChatView view, String tag, boolean isTarget) {
        StringBuilder attributes = new StringBuilder(tag)
                .append(isTarget ? " target" : "")
                .append(" message_id=\"").append(message.id).append('"')
                .append(" date=\"").append(DATE.format(Instant.ofEpochSecond(message.date))).append('"');

        if (message.sendingState instanceof TdApi.MessageSendingStatePending) {
            attributes.append(" sending_state=\"PENDING_NOT_CONFIRMED\"");
        } else if (message.sendingState instanceof TdApi.MessageSendingStateFailed) {
            attributes.append(" sending_state=\"FAILED_NOT_SENT\"");
        }
        long senderId = senderId(message.senderId);
        if (message.topicId instanceof TdApi.MessageTopicForum forum) {
            attributes.append(" topic_id=\"").append(forum.forumTopicId).append('"');
        }
        if (senderId != view.myId() && message.id > view.lastReadInboxMessageId()) {
            attributes.append(" unread");
        }

        if (message.authorSignature != null && !message.authorSignature.isEmpty()) {
            attributes.append(" author_signature=\"").append(ControlMarkers.attr(message.authorSignature)).append('"');
        }

        appendSender(attributes, message, senderId);
        appendReactions(attributes, message);

        StringBuilder body = new StringBuilder();
        // вложенный reply_to разворачиваем только на один уровень, иначе цепочка ответов
        // раздувает контекст без пользы
        if (!"reply_to".equals(tag) && message.replyTo instanceof TdApi.MessageReplyToMessage reply) {
            long chatId = reply.chatId == 0 ? message.chatId : reply.chatId;
            body.append(replies.find(chatId, reply.messageId)
                    .map(original -> format(original, view, "reply_to"))
                    .orElse("<reply_to>Удалённое сообщение</reply_to>\n"));
        }
        body.append(MessageContent.describe(message.content));

        // описание встаёт под вложением: сначала «прислал фото», потом что на нём
        // расшифровка голосового и описание картинки — тоже чужой текст,
        // и служебные маркеры в них так же недопустимы
        String described = ControlMarkers.sanitize(media.describe(message));
        if (!described.isBlank()) {
            body.append('\n').append(described.strip());
        }

        // Кнопки бота — часть сообщения: без них она видит текст, но не может
        // нажать «Да»/«Отмена». Данные callback наружу не отдаём, только номер
        // кнопки: нажимает она инструментом, а не текстом.
        if ("message".equals(tag)) {
            String buttons = describeButtons(message);
            if (!buttons.isEmpty()) {
                body.append('\n').append(buttons.strip());
            }
        }

        return "<%s>\n%s\n</%s>\n".formatted(attributes, body.toString().strip(), tag);
    }

    /** Список кнопок сообщения: номер, подпись и что кнопка делает. */
    private static String describeButtons(TdApi.Message message) {
        if (message.replyMarkup instanceof TdApi.ReplyMarkupInlineKeyboard keyboard) {
            if (keyboard.rows == null) {
                return "";
            }
            StringBuilder out = new StringBuilder("<buttons message_id=\"")
                    .append(message.id).append("\">\n");
            int index = 0;
            for (TdApi.InlineKeyboardButton[] row : keyboard.rows) {
                for (TdApi.InlineKeyboardButton button : row) {
                    out.append('[').append(index++).append("] ")
                            .append(ControlMarkers.sanitize(button.text == null ? "" : button.text))
                            .append(" | ").append(describeInline(button.type)).append('\n');
                }
            }
            return out.append("</buttons>\n").toString();
        }
        if (message.replyMarkup instanceof TdApi.ReplyMarkupShowKeyboard keyboard) {
            if (keyboard.rows == null) {
                return "";
            }
            StringBuilder out = new StringBuilder("<buttons message_id=\"")
                    .append(message.id).append("\" reply_keyboard=\"true\">\n");
            int index = 0;
            for (TdApi.KeyboardButton[] row : keyboard.rows) {
                for (TdApi.KeyboardButton button : row) {
                    out.append('[').append(index++).append("] ")
                            .append(ControlMarkers.sanitize(button.text == null ? "" : button.text))
                            .append(button.type instanceof TdApi.KeyboardButtonTypeText
                                    ? " | sends this text" : " | asks Telegram for data")
                            .append('\n');
                }
            }
            return out.append("</buttons>\n").toString();
        }
        return "";
    }

    private static String describeInline(TdApi.InlineKeyboardButtonType type) {
        if (type instanceof TdApi.InlineKeyboardButtonTypeCallback) {
            return "callback";
        }
        if (type instanceof TdApi.InlineKeyboardButtonTypeUrl url) {
            return "link: " + ControlMarkers.sanitize(url.url);
        }
        if (type instanceof TdApi.InlineKeyboardButtonTypeCopyText text) {
            return "copies: " + ControlMarkers.sanitize(text.text);
        }
        if (type instanceof TdApi.InlineKeyboardButtonTypeWebApp) {
            return "mini app";
        }
        return "button";
    }

    /**
     * Реакции показываются как в обычном клиенте: до трёх — с именами тех,
     * кто поставил, дальше — числом. Кто именно отреагировал, важнее счётчика:
     * по этому видно отношение конкретного человека.
     */
    private void appendReactions(StringBuilder attributes, TdApi.Message message) {
        if (message.interactionInfo == null || message.interactionInfo.reactions == null) {
            return;
        }
        StringBuilder reactions = new StringBuilder();
        for (TdApi.MessageReaction reaction : message.interactionInfo.reactions.reactions) {
            String piece;
            if (reaction.type instanceof TdApi.ReactionTypeEmoji emoji) {
                piece = "(" + emoji.emoji;
            } else if (reaction.type instanceof TdApi.ReactionTypeCustomEmoji custom) {
                // премиум-реакция: показываем id, чтобы она могла скопировать
                // и поставить себе такую же через react_with_emoji
                piece = "(premium custom:" + custom.customEmojiId;
            } else {
                continue;
            }
            if (!reactions.isEmpty()) {
                reactions.append(';');
            }
            reactions.append(piece);
            if (reaction.totalCount > 3 || reaction.recentSenderIds == null) {
                reactions.append(' ').append(reaction.totalCount).append(')');
                continue;
            }
            reactions.append(" by ");
            for (int i = 0; i < reaction.recentSenderIds.length; i++) {
                if (i > 0) {
                    reactions.append(", ");
                }
                reactions.append(ControlMarkers.attr(names.nameOf(senderId(reaction.recentSenderIds[i]))));
            }
            reactions.append(')');
        }
        if (!reactions.isEmpty()) {
            attributes.append(" reactions=\"").append(reactions).append('"');
        }
    }

    /**
     * Для Telegram отправитель пересланного — тот, кто переслал. Модель из-за этого
     * приписывает ему авторство, поэтому поля меняем местами: {@code sender} —
     * настоящий автор, {@code forwarded_by} — тот, кто поделился.
     */
    private void appendSender(StringBuilder attributes, TdApi.Message message, long senderId) {
        String senderName = names.nameOf(senderId);

        if (message.forwardInfo != null) {
            long originId = originId(message.forwardInfo.origin);
            if (originId != 0) {
                attributes.append(" sender=\"").append(ControlMarkers.attr(names.nameOf(originId))).append('"');
                if (message.forwardInfo.origin instanceof TdApi.MessageOriginUser) {
                    attributes.append(" sender_user_id=\"").append(originId).append('"');
                }
                if (message.forwardInfo.origin instanceof TdApi.MessageOriginUser && knownTelegramBot.test(originId)) {
                    attributes.append(" sender_type=\"telegram_bot\"");
                }
            } else {
                // переслал не человек, а канал без раскрытого автора: без пометки
                // сообщение в разметке остаётся вообще без отправителя
                attributes.append(" sender=\"(hidden author)\"");
            }
            if (senderName != null && !senderName.isBlank()) {
                attributes.append(" forwarded_by=\"").append(ControlMarkers.attr(senderName)).append('"');
            }
            return;
        }

        if (senderName != null && !senderName.isBlank()) {
            attributes.append(" sender=\"").append(ControlMarkers.attr(senderName)).append('"');
            String gender = genders.genderOf(senderId);
            if (!gender.isEmpty()) {
                // подсказка модели, чтобы не путала «он/она». «f» — женский,
                // «m» — мужской. Не всегда верно, но в большинстве случаев хватает
                attributes.append(" gender=\"").append(gender.equals("f") ? "female" : "male").append('"');
            }
        }
        if (message.senderId instanceof TdApi.MessageSenderUser) {
            attributes.append(" sender_user_id=\"").append(senderId).append('"');
        }
        if (message.senderId instanceof TdApi.MessageSenderUser && knownTelegramBot.test(senderId)) {
            attributes.append(" sender_type=\"telegram_bot\"");
        }
    }

    private static long senderId(TdApi.MessageSender sender) {
        return switch (sender) {
            case TdApi.MessageSenderUser user -> user.userId;
            case TdApi.MessageSenderChat chat -> chat.chatId;
            case null, default -> 0L;
        };
    }

    private static long originId(TdApi.MessageOrigin origin) {
        return switch (origin) {
            case TdApi.MessageOriginChannel channel -> channel.chatId;
            case TdApi.MessageOriginUser user -> user.senderUserId;
            case TdApi.MessageOriginChat chat -> chat.senderChatId;
            case null, default -> 0L;
        };
    }

}
