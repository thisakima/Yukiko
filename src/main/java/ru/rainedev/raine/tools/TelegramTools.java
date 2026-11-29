package ru.rainedev.raine.tools;

import it.tdlight.jni.TdApi;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.core.LifeLoop;
import ru.rainedev.raine.core.Numbers;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.phone.ControlMarkers;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.phone.MessageContent;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.telegram.Polls;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;

import ru.rainedev.raine.ui.WebUi;

/** Инструменты для работы с Telegram. Состав зависит от того, где Raine сейчас находится. */
public final class TelegramTools {

    private static final Logger log = LoggerFactory.getLogger(TelegramTools.class);

    /**
     * Единственное жёсткое ограничение на текст — предел самого Telegram
     * (4096 символов). Всё остальное про стиль решают промпты, а не код.
     */
    private static final int MAX_MESSAGE_LENGTH = 4096;

    /** Столько сообщений подряд — уже не разговор, а поток. */

    /** Больше этого числа сообщений при открытии чата не подгружается никогда. */
    private static final int HISTORY_DEPTH = 30;

    /** Сколько чатов показывать в списке. */
    private static final int CHAT_LIST_DEPTH = 30;

    private static final int SEARCH_LIMIT = 20;

    /** Больше уже не поиск, а вываливание переписки в контекст. */
    private static final int MAX_SEARCH_LIMIT = 50;

    /** Сколько сообщений показывать вокруг найденного. */
    private static final int AROUND_DEPTH = 10;

    /** Шире окно делать нельзя: контекст затопит. */
    private static final int MAX_AROUND = 25;

    /** Столько стикеров помещается в избранном и недавних. */

    private static final int CONTACT_LIMIT = 50;

    /** Длиннее превью в списке чатов не нужно. */
    private static final int PREVIEW_LENGTH = 80;

    private final Telegram telegram;
    private final TelegramActions actions;
    private final ChatScreen screen;
    private java.nio.file.Path gallery = java.nio.file.Path.of("data/gallery");
    private java.nio.file.Path voiceDir = java.nio.file.Path.of("data/voice_messages");
    /** Короткие номера гифок: 64-битный id модель переписывает с ошибкой. */
    private final ru.rainedev.raine.core.RefIndex gifRefs = ru.rainedev.raine.core.ShortRefs.GIFS;

    /** Длительности записанных голосовых: Telegram нужна точная, а не по размеру. */
    private final java.util.Map<String, Integer> voiceDurations = new java.util.concurrent.ConcurrentHashMap<>();
    private java.nio.file.Path videoDir = java.nio.file.Path.of("data/gallery");
    private java.util.function.Supplier<String> speechPrompt =
            () -> "Exactly what you want to say in the voice message";

    private ru.rainedev.raine.vision.TelegramMedia media;
    private final StickerTools stickers;
    private ru.rainedev.raine.speech.VoiceGenerator voice;
    private ru.rainedev.raine.image.ImageGenerator camera;
    private ru.rainedev.raine.image.OutfitStore outfitStore;
    private PhotoOutcome photoOutcome = (chatId, ready, message) -> { };

    /**
     * Последний видимый текст, отправленный ею в каждый чат. Нужен, чтобы
     * отличать настоящее исправление опечатки («*допиваю») от пустого, которое
     * лишь повторяет то же слово («*досматриваю» поверх «досматриваю»). Живёт
     * между ходами: модель замечает свою опечатку в истории и «правит» её уже
     * следующим сообщением.
     */

    /**
     * Текущее состояние Юкико: время дня, локация, самочувствие, настроение,
     * что делает прямо сейчас. Используется для фото (чтобы селфи отражало
     * реальное состояние — маска при болезни, пижама вечером, рюкзак в
     * колледже) и для самоконтроля — она всегда знает, где она и что с ней.
     */
    private java.util.function.Supplier<String> currentSituation = () -> "";

    /**
     * Неотвеченные сообщения: кому она написала и не получила ответа.
     * Нужно, чтобы она возвращалась к ним сама, как живой человек.
     */
    private ru.rainedev.raine.memory.PendingReplies pendingReplies;

    /**
     * Отложенные ответы: она пообещала написать позже («щас», «потом»)
     * и реально должна вернуться. Без этого «щас» = пустая фраза.
     */
    private ru.rainedev.raine.memory.DeferredReplies deferredReplies;
    private ru.rainedev.raine.core.Rest rest;
    private ru.rainedev.raine.memory.JournalWriter journalWriter;
    private java.util.function.Supplier<String> journalSystemPrompt = () -> "";

    /** Коробка мемов: то, что она сама решила сохранить и кинуть потом. */
    private MemeLibrary memeBox;

    /** Отношения с людьми: близость, обиды, её собственные заметки. */
    private ru.rainedev.raine.memory.Relationships relationships;

    /**
     * Эмоциональный след: как на неё повлиял разговор. Живой человек не
     * обнуляется между чатами — поругался, и ещё раздражён, когда пишет
     * другой. Этот инструмент даёт ей ту же непрерывность.
     */
    private ru.rainedev.raine.core.EmotionalResidue residue;

    /** Сообщает, чем закончилась фоновая съёмка. */
    @FunctionalInterface
    public interface PhotoOutcome {
        void report(long chatId, boolean ready, String message);
    }

    /**
     * Групповые звонки и видеочаты живут в RaineApp: только там есть доступ к
     * мосту WebRTC и к состоянию звонка. Инструменты лишь спрашивают его.
     */
    public interface GroupCalls {
        String join(long chatId, boolean video);

        String leave(long chatId);

        String info(long chatId);

        String create(long chatId, String title, boolean rtmp);
    }

    private GroupCalls groupCalls;

    public interface PersonalCalls {
        String call(long userId);
        String hangUp(int callId);
        String status();
    }

    private PersonalCalls personalCalls;

    /** Антидетект-браузер для сайтов, режущих автоматизацию (TikTok и подобные). */
    private ru.rainedev.raine.browser.CamoufoxBridge camoufox;

    public void camoufox(ru.rainedev.raine.browser.CamoufoxBridge bridge) {
        this.camoufox = bridge;
    }

    public void personalCalls(PersonalCalls calls) {
        this.personalCalls = calls;
    }

    public Tool callUser() {
        return Tool.named("call_user")
                .describedAs("Start a personal Telegram voice call. Choose a user_id from a chat or contact; "
                        + "the result is a call_id and means only that calling started, not that they answered.")
                .requiredInteger("user_id", "Telegram user id to call, not a message or group id")
                .build(args -> {
                    long userId = Numbers.longAt(args, "user_id", 0);
                    if (userId <= 0) return "Need a positive user_id.";
                    if (actions instanceof TelegramActions.ReadOnly) {
                        return "Read-only mode: no call was started.";
                    }
                    return personalCalls == null ? "Personal calls are unavailable." : personalCalls.call(userId);
                });
    }

    public Tool hangUpCall() {
        return Tool.named("hang_up_call")
                .describedAs("End a personal Telegram call, including one that is still ringing.")
                .requiredInteger("call_id", "Call id returned by call_user or shown in a call event")
                .build(args -> {
                    long id = Numbers.longAt(args, "call_id", 0);
                    if (id <= 0 || id > Integer.MAX_VALUE) return "Need a valid call_id.";
                    return personalCalls == null ? "Personal calls are unavailable." : personalCalls.hangUp((int) id);
                });
    }

    public Tool personalCallStatus() {
        return Tool.named("personal_call_status")
                .describedAs("List known personal calls and their call IDs, including calls that may still be ringing.")
                .build(args -> personalCalls == null ? "Personal calls are unavailable." : personalCalls.status());
    }

    public void groupCalls(GroupCalls groupCalls) {
        this.groupCalls = groupCalls;
    }

    /** Папки чатов приходят обновлением, а не запросом: их хранит RaineApp. */
    private java.util.function.Supplier<java.util.List<TdApi.ChatFolderInfo>> chatFolders = java.util.List::of;

    public void chatFolders(java.util.function.Supplier<java.util.List<TdApi.ChatFolderInfo>> chatFolders) {
        this.chatFolders = chatFolders;
    }

    /** Последняя отправленная живая геолокация: чтобы её можно было остановить. */
    private final java.util.Map<String, TdApi.LiveLocation> liveLocations =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String locationKey(long chatId, long messageId) {
        return chatId + ":" + messageId;
    }
    private final TypingRhythm rhythm;
    /** Только для человеческого ритма печати, не для решений. */
    private final java.util.random.RandomGenerator random = new java.util.Random();

    /** Насколько часто напоминать, что можно не только писать текстом. */
    private static final double LIVELIER_REMINDER = 0.02;

    private final ru.rainedev.raine.telegram.Lockdown lockdown;

    /** Повадки из настроек: объём истории, стикеры, напоминания. */
    private ru.rainedev.raine.config.Config.Behaviour behaviour =
            new ru.rainedev.raine.config.Config.Behaviour(2000, false, true, LIVELIER_REMINDER);

    public void behaviour(ru.rainedev.raine.config.Config.Behaviour behaviour) {
        this.behaviour = behaviour;
    }

    /**
     * Чаты, открытые за этот ход. Для Telegram «открытый чат» — это состояние:
     * пока он открыт, туда идут обновления и отметки прочтения. Оставлять их
     * открытыми навсегда — значит выглядеть человеком, у которого раскрыты
     * сразу все переписки.
     */
    private final java.util.Set<Long> opened = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * Чат, который открыт прямо сейчас: нужен инструментам без chat_id.
     * chatId и скоуп живут в одном референсе — одна volatile-запись, поэтому
     * инструмент видит согласованную пару «чат + его скоуп» и не отправит
     * в чат, открытый параллельным ходом.
     */
    private record OpenChat(long id, Object scope) {}
    private volatile OpenChat openChat = new OpenChat(0, new Object());
    private volatile Object chatScope = new Object();

    private long currentChatId() {
        return openChat.id();
    }

    private void setOpenChat(long chatId, Object scope) {
        openChat = new OpenChat(chatId, scope);
        chatScope = scope;
    }

    /** Called on the brain thread, including before writing conversation memory. */
    public synchronized void reconcileConfirmed() {
        if (telegram == null) return;
        for (TdApi.Message message : telegram.delivery().drainConfirmed()) {
            confirmed(message);
        }
    }

    private final java.util.Map<Long, Long> lastIncoming = new java.util.HashMap<>();
    private final java.util.Map<Long, Long> lastConfirmed = new java.util.HashMap<>();

    public synchronized void observeIncoming(TdApi.Message message) {
        if (message.isOutgoing) return;
        lastIncoming.merge(message.chatId, message.id, Math::max);
        if (message.id < lastConfirmed.getOrDefault(message.chatId, Long.MIN_VALUE)) return;
        if (pendingReplies != null) pendingReplies.markAnswered(message.chatId);
        if (deferredReplies != null) deferredReplies.cancelIfAnswered(message.chatId);
    }

    private void confirmed(TdApi.Message message) {
        if (loop != null && message.date > 0) loop.messageConfirmed(message.date * 1000L);
        if (message.id <= lastConfirmed.getOrDefault(message.chatId, Long.MIN_VALUE)) return;
        lastConfirmed.put(message.chatId, message.id);
        if (!(message.content instanceof TdApi.MessageText text) || text.text == null) return;
        String visible = text.text.text;
        // A delayed success update must not resurrect a thread already answered.
        if (message.id <= lastIncoming.getOrDefault(message.chatId, Long.MIN_VALUE)) return;
        if (pendingReplies != null) pendingReplies.markSent(message.chatId, "chat " + message.chatId, visible);
        if (deferredReplies != null) {
            try {
                TdApi.Chat chat = telegram.chatCached(message.chatId);
                if (chat.type instanceof TdApi.ChatTypePrivate) {
                    deferredReplies.checkLastSent(message.chatId, chat.title, visible);
                }
            } catch (RuntimeException e) {
                log.debug("Не удалось проверить обещание в чате {}: {}", message.chatId, e.getMessage());
            }
        }
    }

    /** Ход закончен: выходим из всех чатов, куда заходили. */
    public void closeOpened() {
        // Сбрасываем привязку до сетевых операций: их ошибка не должна оставить старый чат активным.
        setOpenChat(0, new Object());
        try {
            reconcileConfirmed();
        } finally {
            for (Long chatId : opened) {
                try {
                    actions.stopTyping(chatId);
                } catch (RuntimeException e) {
                    log.debug("Не удалось снять печать в чате {}: {}", chatId, e.getMessage());
                }
                closeOpenedChat(chatId);
            }
        }
    }

    /** Records reply stats for the dashboard. */
    private void recordReplyStats(long chatId, boolean isGroup) {
        WebUi.STATS.recordReply(chatId, isGroup);
    }


    /** Determines if a chat is a group/channel vs private. */
    private boolean isGroupChat(long chatId) {
        try {
            TdApi.Chat chat = telegram.chatCached(chatId);
            return chat.type instanceof TdApi.ChatTypeBasicGroup
                    || chat.type instanceof TdApi.ChatTypeSupergroup;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Сейчас она пишет по своему порыву, а не отвечает на уведомление. */
    private java.util.function.BooleanSupplier actingOnImpulse = () -> false;

    private LifeLoop loop;

    public TelegramTools(Telegram telegram, TelegramActions actions, ChatScreen screen,
                         ru.rainedev.raine.telegram.Lockdown lockdown,
                         LifeLoop loop) {
        this(telegram, actions, screen, lockdown, loop, null);
    }

    public TelegramTools(Telegram telegram, TelegramActions actions, ChatScreen screen,
                         ru.rainedev.raine.telegram.Lockdown lockdown,
                         LifeLoop loop, ru.rainedev.raine.core.Surroundings surroundings) {
        this.telegram = telegram;
        this.actions = actions;
        this.screen = screen;
        this.lockdown = lockdown;
        this.loop = loop;
        this.rhythm = surroundings != null ? new TypingRhythm(random, surroundings) : new TypingRhythm(random);
        this.stickers = new StickerTools(telegram, actions);
        this.stickers.allowedTo(chatId -> allowed(telegram.chatCached(chatId)));
    }

    public StickerTools stickers() {
        return stickers;
    }

    /**
     * Живой цикл создаётся позже инструментов: в момент сборки TelegramTools
     * его ещё нет. Раньше поле оставалось null навсегда, и, например,
     * write_diary всегда писал страницу без разговора — без того, что
     * происходило в этот момент.
     */
    public void loop(LifeLoop loop) {
        this.loop = loop;
    }

    public void actingOnImpulse(java.util.function.BooleanSupplier flag) {
        this.actingOnImpulse = flag;
    }

    /** Съёмка подключается отдельно: без ключа генерации инструмента просто не будет. */
    public void camera(ru.rainedev.raine.image.ImageGenerator camera, java.nio.file.Path gallery,
                       PhotoOutcome outcome) {
        this.camera = camera;
        this.gallery = gallery;
        this.photoOutcome = outcome;
    }

    public void gallery(java.nio.file.Path gallery) {
        this.gallery = gallery;
    }

    public void outfits(ru.rainedev.raine.image.OutfitStore store) { outfitStore = store; }

    public Tool currentOutfit() {
        return Tool.simple("current_outfit", "Look up the outfit you are wearing and when you last changed it.", args ->
                outfitStore.current().map(ru.rainedev.raine.image.OutfitStore.Outfit::status)
                        .orElse("No saved outfit. Use #set_outfit when you get dressed."));
    }

    public Tool setOutfit() {
        return Tool.named("set_outfit")
                .describedAs("Save the complete outfit you are putting on now. Use when you get dressed or actually change something, not just for a new photo. This replaces the previous outfit.")
                .requiredString("clothes", "Current clothes with colors and layers, in one short line")
                .requiredString("accessories", "Current glasses, jewelry, hair accessories, makeup or manicure as applicable; 'none' is valid")
                .build(args -> "Current outfit saved.\n" + outfitStore.change(args.path("clothes").asText(""),
                        args.path("accessories").asText("")).description());
    }

    /**
     * Поставщик текущего состояния: время, локация, самочувствие, настроение.
     * Используется при генерации фото и в других местах, где ей надо
     * понимать, где она и что с ней прямо сейчас.
     */
    public void currentSituation(java.util.function.Supplier<String> situation) {
        this.currentSituation = situation;
    }

    public void pendingReplies(ru.rainedev.raine.memory.PendingReplies pendingReplies) {
        this.pendingReplies = pendingReplies;
    }

    public ru.rainedev.raine.memory.PendingReplies pendingReplies() {
        return pendingReplies;
    }

    public void deferredReplies(ru.rainedev.raine.memory.DeferredReplies deferredReplies) {
        this.deferredReplies = deferredReplies;
    }

    /** Сон и офлайн — по решению модели, а не по таймеру. */
    public void rest(ru.rainedev.raine.core.Rest rest) {
        this.rest = rest;
    }

    /** Личный дневник — модель решает, когда его писать. */
    public void journalWriter(ru.rainedev.raine.memory.JournalWriter journalWriter,
                              java.util.function.Supplier<String> systemPrompt) {
        this.journalWriter = journalWriter;
        this.journalSystemPrompt = systemPrompt == null ? () -> "" : systemPrompt;
    }

    public void memeBox(MemeLibrary memeBox) {
        this.memeBox = memeBox;
    }

    public MemeLibrary memeBox() {
        return memeBox;
    }

    public void relationships(ru.rainedev.raine.memory.Relationships relationships) {
        this.relationships = relationships;
    }

    public void residue(ru.rainedev.raine.core.EmotionalResidue residue) {
        this.residue = residue;
    }

    /**
     * Отметить, как на неё повлиял разговор. Живой человек не обнуляется
     * эмоционально между чатами: поругался — ещё раздражён, обрадовался —
     * весь день на подъёме. Этот инструмент даёт ей ту же непрерывность.
     * Код ничего не придумывает за неё — она сама решает, что чувствует.
     */
    public Tool feel() {
        return Tool.named("feel")
                .describedAs("Record how something in this conversation made you feel, so the feeling "
                        + "carries into your next chats instead of resetting. Use it after a moment "
                        + "that actually landed — a fight, a compliment, something funny, a disappointment, "
                        + "flirting, a boring exchange that drained you. Skip small talk and neutral "
                        + "exchanges: real people don't journal every 'hi'. Call this only when the "
                        + "feeling is worth keeping. If a specific recorded feeling no longer applies, "
                        + "use action='resolve' with its exact label and cause from emotional_residue.")
                .optionalString("action", "record (default) or resolve a specific recorded feeling")
                .requiredString("label", "Short feeling name: раздражение, радость, обида, усталость, "
                        + "вдохновение, нежность, скука, злость, грусть, азарт, etc.")
                .requiredString("why", "In your own words, what caused it (one short line)")
                .optionalString("intensity", "For record: weak, medium (default), or strong")
                .build(arguments -> {
                    if (residue == null) return "Not available.";
                    String label = arguments.path("label").asText("").strip();
                    String why = arguments.path("why").asText("").strip();
                    String action = arguments.path("action").asText("record").strip().toLowerCase(java.util.Locale.ROOT);
                    String intensityStr = arguments.path("intensity").asText("medium").strip().toLowerCase();
                    if (label.isEmpty() || why.isEmpty()) {
                        return "Need both label and why.";
                    }
                    if (action.equals("resolve")) {
                        return residue.resolve(label, why) ? "That specific feeling was released."
                                : "No recorded feeling matched that label and cause; nothing changed.";
                    }
                    if (!action.equals("record")) return "Unknown action; use record or resolve.";
                    double intensity = switch (intensityStr) {
                        case "weak", "слабо", "слабый" -> 0.25;
                        case "strong", "сильно", "сильный", "очень" -> 0.9;
                        default -> 0.55;
                    };
                    residue.feel(label, why, intensity);
                    return "Noted. This feeling will stay with you for a while and color your next conversations.";
                });
    }

    /** Скорость печати зависит от состояния: сонная печатает медленнее. */
    public void rhythmSpeed(java.util.function.DoubleSupplier factor) {
        this.rhythm.speedFactor(factor);
    }

    public ru.rainedev.raine.memory.Relationships relationships() {
        return relationships;
    }

    /**
     * Сохранить мем из сообщения в свою коробку, чтобы кинуть потом.
     * Что считать смешным — решает она, код не отбирает.
     */
    public Tool saveMeme(long openChatId) {
        return Tool.named("save_meme")
                .describedAs("Saves a photo, gif or sticker from a message into your meme box so you can "
                        + "send it to someone later. Real people collect memes and throw them at friends "
                        + "days later. Use it when something is genuinely funny, not for everything.")
                .requiredInteger("message_id", "Id of the message with the picture/gif/sticker to save")
                .optionalString("chat_id", "Optional. Chat the message is in. Defaults to the open chat.")
                .build(arguments -> {
                    if (memeBox == null) {
                        return "Meme box is not available.";
                    }
                    long messageId = ru.rainedev.raine.core.Numbers.longAt(arguments, "message_id", 0);
                    long where = ru.rainedev.raine.core.Numbers.longAt(arguments, "chat_id", 0);
                    if (where == 0) {
                        where = openChatId;
                    }
                    if (messageId == 0) {
                        return "Provide the message_id of the meme you want to keep.";
                    }
                    String name = memeBox.save(where, messageId);
                    if (name.isEmpty()) {
                        return "Couldn't save that — it has no picture, gif or sticker in it.";
                    }
                    return "Saved to your meme box as %s. Send it later with #send_telegram_message "
                            .formatted(name) + "using photo_filename.";
                });
    }

    /** Коробка мемов — что у неё вообще есть кинуть. */
    public Tool memeList() {
        return Tool.simple("meme_list",
                "Shows your meme box: pictures and gifs you saved earlier with a short description "
                        + "of each. Use it when you want to send someone a meme that fits the moment.",
                arguments -> memeBox == null ? "Meme box is not available." : memeBox.list());
    }

    /** Опрос в канале или группе. */
    public Tool createPoll(long chatId) {
        return Tool.named("create_poll")
                .describedAs("Create a regular poll in the open chat when voting would add something to the conversation. "
                        + "Choose the question, options, and settings yourself. Voter identities are hidden by default.")
                .requiredString("question", "The poll question, short and casual")
                .requiredStringArray("options", "At least two distinct answer options as a JSON array")
                .optionalBoolean("anonymous", "Hide voters' identities (default true; channels require true)")
                .optionalBoolean("multiple_answers", "Allow choosing several options (default false)")
                .optionalBoolean("allow_revoting", "Allow voters to change their answer (default true)")
                .optionalInteger("topic_id", "Forum topic ID shown in the open chat; omit outside forums")
                .build(arguments -> {
                    if (actions instanceof TelegramActions.ReadOnly) return "Read-only mode: no poll was created.";
                    Polls.Draft draft = pollDraft(arguments);
                    Integer topic = MessageTarget.forumTopicId(arguments);
                    TdApi.Chat chat = telegram.chat(chatId);
                    boolean channel = ChatKind.of(chat) == ChatKind.CHANNEL;
                    if (!canCreatePoll(chat, channel && telegram.canPostMessages(chatId))) {
                        return "Telegram doesn't support creating a poll in this chat, or you cannot post here.";
                    }
                    if (channel && !draft.anonymous()) return "Telegram requires anonymous polls in channels. No poll was created.";
                    if (topic != null) {
                        if (!(chat.type instanceof TdApi.ChatTypeSupergroup group) || group.isChannel) {
                            return "A topic_id can only be used in a forum group. No poll was created.";
                        }
                        var target = telegram.read(new TdApi.GetForumTopic(chatId, topic));
                        if (target == null || target.info == null || target.info.isClosed) {
                            return "The selected topic is unavailable or closed. No poll was created.";
                        }
                    }
                    long id = actions.sendPoll(chatId, draft, topic);
                    return id > 0 ? "Poll created; message_id=" + id + "." : "No poll was confirmed.";
                });
    }

    private boolean canCreatePoll(TdApi.Chat chat, boolean ownChannel) {
        return switch (chat.type) {
            case TdApi.ChatTypeBasicGroup ignored -> true;
            case TdApi.ChatTypeSupergroup group -> !group.isChannel || ownChannel;
            case TdApi.ChatTypePrivate user -> user.userId == telegram.myId() || telegram.isBot(user.userId);
            case null, default -> false;
        };
    }

    static Polls.Draft pollDraft(com.fasterxml.jackson.databind.JsonNode args) {
        var options = args.path("options");
        if (!args.path("question").isTextual() || !options.isArray()) {
            throw new IllegalArgumentException("Provide a question and a JSON array of option texts.");
        }
        List<String> labels = new java.util.ArrayList<>();
        for (var option : options) {
            if (!option.isTextual()) throw new IllegalArgumentException("Each option must be text.");
            labels.add(option.textValue());
        }
        return new Polls.Draft(args.path("question").textValue(), labels,
                pollFlag(args, "anonymous", true), pollFlag(args, "multiple_answers", false),
                pollFlag(args, "allow_revoting", true));
    }

    private static boolean pollFlag(com.fasterxml.jackson.databind.JsonNode args, String field, boolean fallback) {
        if (!args.has(field)) return fallback;
        var value = args.get(field);
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be true or false.");
        return value.booleanValue();
    }


    /** Чужие истории — что она может посмотреть и на что ответить. */
    public Tool storyList() {
        return Tool.simple("story_list",
                "Shows whose stories are up right now (chat, title, story id). "
                        + "Watching stories and replying to them is a normal part of Telegram life.",
                arguments -> {
                    List<ru.rainedev.raine.telegram.Telegram.StoryRef> stories;
                    try {
                        stories = telegram.activeStories(20, 3);
                    } catch (RuntimeException e) {
                        return "Couldn't load stories: " + e.getMessage();
                    }
                    if (stories.isEmpty()) {
                        return "Nobody has active stories right now.";
                    }
                    StringBuilder out = new StringBuilder("<active_stories>\n");
                    for (var s : stories) {
                        out.append("<story chat_id=\"").append(s.chatId())
                                .append("\" title=\"").append(s.title())
                                .append("\" story_id=\"").append(s.storyId()).append("\" />\n");
                    }
                    return out.append("</active_stories>\nReply to one with #reply_to_story.").toString();
                });
    }

    /** Ответ на чужую историю — уходит автору в личку. */
    public Tool replyToStory() {
        return Tool.named("reply_to_story")
                .describedAs("Replies to someone's story. The reply lands in your DM with that person, "
                        + "like a normal story reply. Keep it short and natural - that's how people "
                        + "react to stories.")
                .requiredInteger("chat_id", "chat_id of the story author (from #story_list)")
                .requiredInteger("story_id", "story_id from #story_list")
                .requiredString("text", "Your reply - short, casual, like a real reaction")
                .build(arguments -> {
                    long chatId = ru.rainedev.raine.core.Numbers.longAt(arguments, "chat_id", 0);
                    int storyId = (int) ru.rainedev.raine.core.Numbers.longAt(arguments, "story_id", 0);
                    String text = arguments.path("text").asText("").strip();
                    if (chatId == 0 || storyId == 0 || text.isEmpty()) {
                        return "Provide chat_id, story_id and text.";
                    }
                    if (!allowed(telegram.chatCached(chatId))) {
                        return "You can't write to that chat.";
                    }
                    actions.replyToStory(chatId, storyId, text);
                    log.info("Ответ на историю {} в чате {}", storyId, chatId);
                    return "Story reply sent.";
                });
    }

    /**
     * Голос в опросе. Люди голосуют в чужих опросах постоянно — особенно
     * в рофловых, где варианты нарочно абсурдные. Она голосует по-своему:
     * за то, что ей реально ближе или что смешнее, а не за «правильный» ответ.
     */
    public Tool votePoll(long chatId) {
        return Tool.named("vote_poll")
                .describedAs("Set your complete selection in a poll in the open chat. Use the exact option IDs shown "
                        + "in the chat or #inspect_poll. Decide whether to vote at all and which answers you prefer.")
                .requiredInteger("message_id", "message_id of the poll")
                .requiredIntegerArray("option_ids", "Exact zero-based option IDs, e.g. [0] or [0,2]. [] withdraws your vote if permitted.")
                .build(arguments -> {
                    if (actions instanceof TelegramActions.ReadOnly) return "Read-only mode: no vote was submitted.";
                    long messageId = pollMessageId(arguments);
                    var selected = pollSelection(arguments);
                    var poll = loadPoll(chatId, messageId).poll;
                    var change = Polls.vote(poll, selected);
                    if (change.isEmpty()) return "Your selection is already the same. No vote was submitted.";
                    int[] ids = change.get();
                    actions.votePoll(chatId, messageId, ids);
                    return ids.length == 0 ? "Vote withdrawn." : "Vote recorded for option IDs " + java.util.Arrays.toString(ids) + ".";
                });
    }

    public Tool inspectPoll(long chatId) {
        return Tool.named("inspect_poll")
                .describedAs("Read the current question, option IDs, results if visible, and your vote in the open chat. Does not vote.")
                .requiredInteger("message_id", "message_id of the poll")
                .build(args -> MessageContent.describe(loadPoll(chatId, pollMessageId(args))));
    }

    public Tool closePoll(long chatId) {
        return Tool.named("close_poll")
                .describedAs("End voting in a poll you can edit in the open chat. Use when the vote is finished.")
                .requiredInteger("message_id", "message_id of the poll to close")
                .build(args -> {
                    if (actions instanceof TelegramActions.ReadOnly) return "Read-only mode: no poll was closed.";
                    long messageId = pollMessageId(args);
                    if (loadPoll(chatId, messageId).poll.isClosed) return "This poll is already closed.";
                    var properties = telegram.read(new TdApi.GetMessageProperties(chatId, messageId));
                    if (properties == null || !properties.canBeEdited) return "You don't have permission to close this poll.";
                    telegram.perform(new TdApi.StopPoll(chatId, messageId, null));
                    telegram.forgetMessage(chatId, messageId);
                    return "Poll closed.";
                });
    }

    private TdApi.MessagePoll loadPoll(long chatId, long messageId) {
        var message = telegram.read(new TdApi.GetMessage(chatId, messageId));
        if (message != null && message.chatId == chatId && message.content instanceof TdApi.MessagePoll result
                && result.poll != null) return result;
        throw new IllegalArgumentException("That message is not a poll in the open chat.");
    }

    private static long pollMessageId(com.fasterxml.jackson.databind.JsonNode args) {
        return Numbers.longAt(args, "message_id").filter(id -> id > 0)
                .orElseThrow(() -> new IllegalArgumentException("Provide the poll's message_id."));
    }

    static List<Integer> pollSelection(com.fasterxml.jackson.databind.JsonNode args) {
        var options = args.path("option_ids");
        if (!options.isArray()) throw new IllegalArgumentException("Provide the exact option_ids as an array.");
        var selected = new java.util.ArrayList<Integer>();
        for (var option : options) {
            if (!option.isIntegralNumber() || !option.canConvertToInt() || option.intValue() < 0) {
                throw new IllegalArgumentException("option_ids must contain nonnegative integers, not labels.");
            }
            selected.add(option.intValue());
        }
        return List.copyOf(selected);
    }

    /**
     * Заметка о человеке. Она сама решает, что запомнить и как к нему
     * относиться: код не подбирает слова и не оценивает людей.
     */    public Tool noteAboutPerson() {
        return Tool.named("note_about_person")
                .describedAs("Write down something about a person - an inside joke, a detail you want "
                        + "to remember, how they made you feel, AND their gender once you figure it out. "
                        + "This is YOUR memory of them, in your own words. Use it when something worth "
                        + "remembering happens, not after every message.")
                .requiredInteger("user_id", "user_id of the person (from the message sender info)")
                .requiredString("note", "What you want to remember about them, in your own words")
                .optionalString("feeling", "Optional: warm, cold or neutral - how you feel about them now")
                .optionalInteger("closeness", "Optional estimated closeness 0-100, based on actual relationship history; omit if unsure")
                .optionalString("gender",
                        "Their gender: 'female', 'male', or leave empty if you don't know yet. "
                                + "Decide from their own words first ('я пошла'/'я пошёл', 'мы с девчонками'), "
                                + "and if that's not enough you can look at their avatar with #get_chat_photo "
                                + "(anime pics, memes and logos don't count). Names like Саша/Женя/Никита "
                                + "and nicknames like @dark_lord666 are not evidence. Update it when you "
                                + "learn more; it's fine to be wrong at first.")
                .build(arguments -> {
                    if (relationships == null) {
                        return "Not available.";
                    }
                    long userId = ru.rainedev.raine.core.Numbers.longAt(arguments, "user_id", 0);
                    String note = arguments.path("note").asText("").strip();
                    String feeling = arguments.path("feeling").asText("neutral").strip();
                    String gender = arguments.path("gender").asText("").strip();
                    Integer closeness = null;
                    if (arguments.has("closeness")) {
                        var value = ru.rainedev.raine.core.Numbers.longAt(arguments, "closeness");
                        if (value.isEmpty() || value.get() < 0 || value.get() > 100) {
                            return "Closeness must be a whole number from 0 to 100.";
                        }
                        closeness = value.get().intValue();
                    }
                    if (userId == 0 || note.isEmpty()) {
                        return "Provide user_id and note.";
                    }
                    String name = telegram.nameOf(userId);
                    relationships.note(userId, name, note, feeling, gender, closeness);
                    return "Noted" + (gender.isEmpty() ? "." : " (gender: " + gender + ").");
                });
    }

    /**
     * Снимок. Готовый файл кладётся в галерею, а отправляется отдельно —
     * так она может посмотреть на результат и переснять, если не понравился.
     * <p>
     * Контекст (время, локация, состояние из рабочей памяти) подмешивается
     * к описанию автоматически: модель генератора получает указание учесть
     * текущее состояние — и фото отражает реальность (маска при болезни,
     * пижама ночью, рюкзак в колледже, дождь за окном).
     */
    public Tool takePhoto() {
        return Tool.named("take_photo")
                .describedAs("Generate a picture for your gallery. The finished filename arrives in a separate notification. This does not share it.")
                .requiredString("photo_desc", "What to show, grounded in the current character context")
                .requiredBoolean("self_in_frame", "True if you are visible, even in a group photo or reflection; false for subjects without you")
                .build(arguments -> {
                    String wish = arguments.path("photo_desc").asText("").strip();
                    if (wish.isEmpty()) {
                        throw new LowQualityException("Опиши, что должно быть на снимке.");
                    }
                    if (camera.isBusy()) {
                        return "You are already taking a photo. Wait until it is ready — you will be told. "
                                + "Do not start another one.";
                    }

                    boolean selfInFrame = arguments.path("self_in_frame").asBoolean();
                    var outfit = selfInFrame ? outfitStore.current() : java.util.Optional.<ru.rainedev.raine.image.OutfitStore.Outfit>empty();
                    if (selfInFrame && outfit.isEmpty()) return "Choose and save what you are wearing with #set_outfit first.";

                    // подмешиваем текущее состояние: модель промпт-инженера
                    // получает указание учитывать его при составлении SD-промпта
                    String situation = currentSituation.get();
                    String enrichedWish = situation.isEmpty()
                            ? wish
                            : wish + "\n\n[CURRENT SITUATION — you MUST reflect this in the image]:\n" + situation;

                    long sourceChat = currentChatId();
                    boolean started = camera.takeInBackground(new ru.rainedev.raine.image.ImageGenerator.Shot(
                                    enrichedWish, selfInFrame, outfit.map(ru.rainedev.raine.image.OutfitStore.Outfit::description).orElse("")),
                            photo -> photoOutcome.report(sourceChat, true, photo.getFileName().toString()),
                            reason -> photoOutcome.report(sourceChat, false, reason));
                    if (!started) {
                        return "You are already taking a photo. Wait until it is ready.";
                    }

                    log.info("Съёмка начата: {}", wish);
                    // управление возвращается сразу: очередь бывает занята десятками
                    // минут, и ждать её, замерев посреди разговора, нельзя
                    return "You started taking a photo. It takes a while — carry on talking, "
                            + "you will be notified when it is ready. Do not call take_photo again meanwhile.";
                });
    }

    /** Голос подключается отдельно: без ключа синтеза инструмента просто не будет. */
    public void voice(ru.rainedev.raine.speech.VoiceGenerator voice, java.nio.file.Path voiceDir,
                      java.util.function.Supplier<String> speechPrompt) {
        this.voice = voice;
        this.voiceDir = voiceDir;
        this.speechPrompt = speechPrompt;
    }

    /** Длительность нужна Telegram, иначе полоска голосового показывает ноль. */
    private int secondsOf(java.nio.file.Path ogg) {
        Integer known = voiceDurations.get(ogg.getFileName().toString());
        if (known != null && known > 0) {
            return known;
        }
        try {
            // 24 кбит/с — тот битрейт, с которым мы кодируем
            return Math.max(1, (int) (java.nio.file.Files.size(ogg) * 8 / 24_000));
        } catch (java.io.IOException e) {
            return 1;
        }
    }

    /**
     * Голосовое сообщение. В описании инструмента важно подчеркнуть, что текст —
     * это ровно то, что будет произнесено: иначе модель пишет «Raine говорит
     * игриво...», и это зачитывается вслух.
     */
    public Tool recordAudio() {
        return Tool.named("record_audio")
                .describedAs("Records a voice message and stores it. The text you provide is exactly what will be "
                        + "said out loud — no narration, no third person, no stage directions. Returns a filename; "
                        + "send it with send_telegram_message using audio_filename.")
                // описание параметра берётся из промпта: это часть характера,
                // а не техническая подпись — правится без пересборки
                .requiredString("audio_desc", speechPrompt.get())
                .build(arguments -> {
                    String text = arguments.path("audio_desc").asText("").strip();
                    if (text.isEmpty()) {
                        throw new LowQualityException("Нечего произносить — напиши, что сказать голосом.");
                    }
                    var recorded = voice.speak(text);
                    // кэш длительностей не должен расти с каждой записью вечно
                    if (voiceDurations.size() > 1000) {
                        voiceDurations.clear();
                    }
                    voiceDurations.put(recorded.file().getFileName().toString(), recorded.seconds());
                    // не отправляем сразу: запись сохраняется, а отправку она делает
                    // отдельным шагом — так же, как со снимком
                    log.info("Голосовое записано: {}", recorded.file().getFileName());
                    return "Voice message recorded.\n\nFilename: %s\n\nSend it with send_telegram_message "
                            .formatted(recorded.file().getFileName()) + "using audio_filename.";
                });
    }

    /** Зрение появляется позже клиента, поэтому подключается отдельно. */
    public void media(ru.rainedev.raine.vision.TelegramMedia media) {
        this.media = media;
        stickers.media(media);
    }

    /** Где искать скачанные ролики для отправки и историй. */
    public void videoDir(java.nio.file.Path dir) {
        if (dir != null) {
            this.videoDir = dir;
        }
    }

    public Tool mediaLibrary() {
        return Tool.named("list_my_media")
                .describedAs("Inspect your local gallery, downloads or recorded voice notes. Returns filenames without sharing them.")
                .requiredString("source", "'gallery', 'downloads' or 'voice'")
                .optionalInteger("limit", "Number of recent files to show (default 20, maximum 50)")
                .build(args -> {
                    var directory = switch (args.path("source").asText()) {
                        case "gallery" -> gallery;
                        case "downloads" -> videoDir;
                        case "voice" -> voiceDir;
                        default -> throw new IllegalArgumentException("Choose gallery, downloads or voice.");
                    };
                    int limit = (int) Math.clamp(Numbers.longAt(args, "limit", 20), 1, 50);
                    try {
                        var files = mediaNames(directory, limit);
                        return files.isEmpty() ? "No files in this collection." : "Filenames: "
                                + new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(files);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException("Could not list the collection", e);
                    }
                });
    }

    static List<String> mediaNames(java.nio.file.Path directory, int limit) throws java.io.IOException {
        if (!java.nio.file.Files.isDirectory(directory)) return List.of();
        record FileEntry(String name, java.nio.file.attribute.FileTime modified) {}
        try (var files = java.nio.file.Files.list(directory)) {
            var entries = new java.util.ArrayList<FileEntry>();
            for (var file : (Iterable<java.nio.file.Path>) files::iterator) {
                String name = file.getFileName().toString();
                if (name.startsWith(".") || !isPlainFilename(name)) continue;
                try {
                    var attributes = java.nio.file.Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isRegularFile()) entries.add(new FileEntry(name, attributes.lastModifiedTime()));
                } catch (java.nio.file.NoSuchFileException ignored) {
                    // A file removed during listing is no longer a choice.
                }
            }
            return entries.stream().sorted(java.util.Comparator.comparing(FileEntry::modified).reversed()
                    .thenComparing(FileEntry::name)).limit(limit).map(FileEntry::name).toList();
        }
    }

    private static boolean isVideoFile(String filename) {
        String lower = filename.toLowerCase();
        return lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm")
                || lower.endsWith(".mkv") || lower.endsWith(".avi");
    }

    /**
     * Ищет файл по имени в галерее, в папке роликов и в коробке мемов:
     * она называет только имя, а где он лежит — забота кода.
     */
    private java.nio.file.Path resolveMedia(String filename) {
        java.nio.file.Path file = gallery.resolve(filename);
        if (java.nio.file.Files.exists(file)) {
            return file;
        }
        if (videoDir != null) {
            java.nio.file.Path video = videoDir.resolve(filename);
            if (java.nio.file.Files.exists(video)) {
                return video;
            }
        }
        if (memeBox != null) {
            java.nio.file.Path meme = memeBox.resolve(filename);
            if (meme != null && java.nio.file.Files.exists(meme)) {
                return meme;
            }
        }
        return null;
    }

    /**
     * История в Telegram. Публикуется в её профиль, а не в чат, поэтому
     * доступна из любого открытого чата. Фото или короткий ролик должны быть
     * готовы — сняты через take_photo, лежать в галерее или быть скачаны в браузере.
     */
    public Tool postStoryTool() {
        return Tool.named("post_story")
                .describedAs("Posts a photo OR a short video as a Telegram Story on your profile. Use it "
                        + "to share moments of your day: a selfie at college, a coffee, a walk, a mood — "
                        + "or a beautiful edit you found (e.g. a clip downloaded in the browser). "
                        + "Requires a photo or video file. The caption should be a short thought, a mood, "
                        + "a single phrase — not a long story.")
                .requiredString("photo_filename", "Filename of the photo or video: one returned by "
                        + "take_photo, a file in the gallery, or a downloaded clip.")
                .optionalString("caption", "Short caption for the story: a thought, a phrase, "
                        + "a mood. Keep it brief — one or two lines at most.")
                .build(arguments -> {
                    String filename = arguments.path("photo_filename").asText("").strip();
                    if (filename.isEmpty()) {
                        return "Provide a photo_filename: take a photo with #take_photo, pick one from "
                                + "the gallery, or download a clip with #browser_download.";
                    }
                    if (!isPlainFilename(filename)) {
                        return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                    }
                    java.nio.file.Path media = resolveMedia(filename);
                    if (media == null) {
                        return "There is no such file. Take a photo with #take_photo, or download a clip "
                                + "with #browser_download first.";
                    }
                    String caption = arguments.path("caption").asText("").strip();
                    boolean video = isVideoFile(filename);
                    try {
                        long storyId = video
                                ? telegram.postVideoStory(media, caption)
                                : telegram.postStory(media, caption);
                        log.info("История опубликована: {} ({} id {})", filename,
                                video ? "видео" : "фото", storyId);
                        return video ? "Video story posted." : "Story posted.";
                    } catch (RuntimeException e) {
                        log.warn("Не удалось опубликовать историю: {}", e.getMessage());
                        return "Couldn't post the story: " + e.getMessage();
                    }
                });
    }

    /** Аватарка — по ней понятно, как выглядит собеседник. */
    public Tool chatPhoto(long chatId) {
        return Tool.simple("get_chat_photo", "Looks at the profile photo of this chat.", arguments -> {
            if (media == null) {
                return "You can't see photos right now.";
            }
            return telegram.chatPhoto(chatId)
                    .map(photo -> media.describeAvatar(photo))
                    .filter(described -> !described.isBlank())
                    // без этой оговорки она заговорит о фотографии так, будто её
                    // только что прислали, а это аватарка
                    .map(described -> described + "\nThis is their profile photo. If you mention it, make clear "
                            + "you are talking about their avatar.")
                    .orElse("This chat has no profile photo.");
        });
    }

    /**
     * Открывает чат: показывает переписку и подменяет набор инструментов на те,
     * что доступны внутри этого чата.
     *
     * @param chatId идентификатор чата
     */
    public Tool open(long chatId) {
        // в описании — имя чата: по нему видно, кто написал, ещё до открытия
        String title = "";
        try {
            title = telegram.chatCached(chatId).title;
        } catch (RuntimeException e) {
            log.debug("Название чата {} недоступно", chatId);
        }
        return Tool.named("open")
                .describedAs(title.isEmpty()
                        ? "Opens the chat from the notification and shows recent messages."
                        : "Open \"" + title + "\" chat. Use this if you'd like to reply or see messages.")
                .buildContextual((arguments, publish) -> {
            java.util.List<Tool> chatTools = new java.util.ArrayList<>();
            String result = openChat(chatId, chatTools::add);
            if (!chatTools.isEmpty()) {
                Object scope = new Object();
                setOpenChat(chatId, scope);
                for (Tool tool : chatTools) publish.accept(tool.inScope(() -> chatScope == scope));
            }
            return result;
        });
    }

    private String openChat(long chatId, java.util.function.Consumer<Tool> addTool) {
            // Даже неудачная попытка переключения не должна оставить цель
            // для следующих вызовов из того же пакета.
            setOpenChat(0, new Object());
            telegram.delivery().requireReady();
            TdApi.Chat chat = telegram.chat(chatId);
            if (!allowed(chat)) {
                // проверка и здесь, а не только на входящих: найдя человека поиском,
                // она открыла бы чат по идентификатору и написала бы в обход запрета
                log.info("Чат {} вне круга общения — не открываю", chatId);
                return "No such chat.";
            }
            actions.setOnline(true);   // зашла в Telegram — это видно собеседнику
            if (!opened.contains(chatId)) {
                actions.openChat(chatId);
                opened.add(chatId);
            }

            ChatHistory loaded = loadChatHistory(chatId);
            chat = loaded.chat();
            ChatRead read = markHistoryRead(loaded);
            List<TdApi.Message> history = recentEnough(loaded.messages());
            // стикеры и гифки из переписки запоминаем сразу: иначе их нельзя
            // ни отправить, ни забрать себе — особенно если зрение выключено
            for (TdApi.Message message : history) {
                if (message.content instanceof TdApi.MessageSticker sticker && sticker.sticker != null) {
                    telegram.rememberSticker(sticker.sticker);
                } else if (message.content instanceof TdApi.MessageAnimation animation
                        && animation.animation != null) {
                    telegram.rememberAnimation(animation.animation);
                }
            }
            var view = new MessageFormatter.ChatView(telegram.myId(), read.inboxCursor());
            ChatScreen.Screen rendered = screen.render(chat, history, view);
            String screenText = read.unconfirmed()
                    ? rendered.text() + "\nTDLib has not yet updated the chat's read status."
                    : rendered.text();

            // в чужом канале отвечать нечем — инструмента отправки там просто
            // нет, но реагировать и пересылать можно. В своём собственном
            // (владелец или администратор с правом публикации) постинг доступен
            boolean ownChannel = rendered.kind() == ChatKind.CHANNEL && telegram.canPostMessages(chatId);
            addTool.accept(searchMessages(chatId, view));
            addTool.accept(messagesAround(chatId, view));
            addTool.accept(scheduledMessages(chatId, view));
            if (rendered.kind() != ChatKind.CHANNEL || ownChannel) {
                addTool.accept(send(chatId));
                addTool.accept(stickers.send(chatId));
                addTool.accept(editMessage(chatId));
                addTool.accept(deleteMessage(chatId));
                addTool.accept(sendScheduledMessage(chatId));
                addTool.accept(changeScheduledMessage(chatId));
                addTool.accept(sendSilentMessage(chatId));
                addTool.accept(sendProtectedMessage(chatId));
                addTool.accept(sendVideoNote(chatId));
                addTool.accept(sendLocation(chatId));
                addTool.accept(sendVenue(chatId));
                addTool.accept(sendContact(chatId));
                addTool.accept(sendDice(chatId));
                addTool.accept(sendDocument(chatId));
                addTool.accept(sendAudio(chatId));
                addTool.accept(sendAlbum(chatId));
                addTool.accept(pinMessage(chatId));
            }
            // истории доступны из любого открытого чата: они публикуются
            // в её профиль, а не в чат, поэтому привязки к чату нет
            if (telegram.canPostStories(chatId) || telegram.isPremium()) {
                addTool.accept(postStoryTool());
            }
            addTool.accept(chatPhoto(chatId));
            addTool.accept(react(chatId));
            addTool.accept(premiumReactionsTool(chatId));
            addTool.accept(pressButton(chatId));
            addTool.accept(saveMedia(chatId));
            // гифки: сохранить чужую и отправить свою — только внутри чата
            addTool.accept(saveGif(chatId));
            if (rendered.kind() != ChatKind.CHANNEL || ownChannel) {
                addTool.accept(sendGif(chatId));
            }
            addTool.accept(stickers.save());
            addTool.accept(stickers.savePack());
            addTool.accept(forward(chatId));
            addTool.accept(blockChat(chatId));
            addTool.accept(deleteChat(chatId));
            addTool.accept(removeContact());
            addTool.accept(muteChat(chatId));
            addTool.accept(archiveChat(chatId));
            addTool.accept(toggleChatPinned(chatId));
            addTool.accept(addChatMember(chatId));
            addTool.accept(markChatRead(chatId));
            addTool.accept(getPinnedMessages(chatId));
            addTool.accept(translateMessage(chatId));
            addTool.accept(reportChat(chatId));
            // полный набор действий: история, участники, профиль человека,
            // темы форума, заявки, инвайты, метки и модерация
            addTool.accept(clearHistory(chatId));
            addTool.accept(unblockUser(chatId));
            addTool.accept(userInfo(chatId));
            addTool.accept(chatMembers(chatId));
            addTool.accept(createForumTopic(chatId));
            addTool.accept(toggleProtectedContent(chatId));
            addTool.accept(chatEventLog(chatId));
            addTool.accept(markUnread(chatId));
            addTool.accept(setChatPermissions(chatId));
            addTool.accept(forumTopics(chatId));
            addTool.accept(editForumTopic(chatId));
            addTool.accept(deleteForumTopic(chatId));
            addTool.accept(toggleForumTopicClosed(chatId));
            addTool.accept(toggleForumTopicPinned(chatId));
            addTool.accept(chatJoinRequests(chatId));
            addTool.accept(processJoinRequest(chatId));
            addTool.accept(inviteLinks(chatId));
            addTool.accept(inviteLinkMembers(chatId));
            addTool.accept(deleteMessagesFromUser(chatId));
            addTool.accept(unpinAllMessages(chatId));
            addTool.accept(setMemberTag(chatId));

            // Административные функции и настройки чата
            addTool.accept(createChatInviteLink(chatId));
            addTool.accept(revokeChatInviteLink(chatId));
            addTool.accept(banChatMember(chatId));
            addTool.accept(unbanChatMember(chatId));
            addTool.accept(restrictChatMember(chatId));
            addTool.accept(setChatAdministrator(chatId));
            addTool.accept(setChatPhoto(chatId));
            addTool.accept(setChatTitle(chatId));
            addTool.accept(setChatDescription(chatId));
            addTool.accept(setMessageAutoDeleteTime(chatId));
            addTool.accept(setSlowModeDelay(chatId));
            // коробка мемов: сохранить из этого чата и кинуть потом
            if (memeBox != null) {
                addTool.accept(saveMeme(chatId));
            }
            addTool.accept(inspectPoll(chatId));
            if (!(actions instanceof TelegramActions.ReadOnly)) {
                addTool.accept(votePoll(chatId));
                if (canCreatePoll(chat, ownChannel)) {
                    addTool.accept(createPoll(chatId));
                    addTool.accept(closePoll(chatId));
                }
            }
            // комментарий под постом: в чужом канале отвечать нельзя, но
            // оставить комментарий в обсуждении поста можно — как живой подписчик
            if (rendered.kind() == ChatKind.CHANNEL) {
                addTool.accept(commentOnPost(chatId));
            }
            // заметки о людях: код хранит, а что запомнить решает она
            if (relationships != null) {
                addTool.accept(noteAboutPerson());
            }
            // что она знает об этом человеке: близость, обиды, её собственные
            // заметки. Код только показывает факты — как себя вести, решает она
            java.util.List<String> memoryBlocks = new java.util.ArrayList<>();
            if (relationships != null) {
                if (rendered.kind() == ChatKind.DM) {
                    long personId = chat.type instanceof TdApi.ChatTypePrivate priv ? priv.userId : 0;
                    if (personId != 0) {
                        String about = relationships.contextFor(personId);
                        if (!about.isEmpty()) memoryBlocks.add(about);
                    }
                } else if (rendered.kind() == ChatKind.GROUP) {
                    // В группе память тоже нужна: без неё она реагирует на
                    // последнюю реплику и не помнит ничего о тех, кто говорит.
                    // Про последнего отправителя — обязательно (это тот, кому
                    // она, скорее всего, отвечает), плюс короткая выжимка по
                    // остальным знакомым в этом чате.
                    long lastSender = senderOf(chat.lastMessage);
                    if (lastSender != 0) {
                        String about = relationships.contextFor(lastSender);
                        if (!about.isEmpty()) {
                            memoryBlocks.add("<about_the_last_speaker>\n" + about + "\n</about_the_last_speaker>");
                        }
                    }
                    String groupMemory = relationships.groupContextFor(
                            history.stream().map(TelegramTools::senderOf).filter(id -> id != 0)
                                    .distinct().toList(), lastSender);
                    if (!groupMemory.isEmpty()) {
                        memoryBlocks.add("<people_you_know_here>\n" + groupMemory + "\n</people_you_know_here>");
                    }
                }
            }
            if (!memoryBlocks.isEmpty()) {
                return screenText + "\n" + String.join("\n", memoryBlocks);
            }
            return screenText;
    }

    /**
     * Полный набор инструментов открытого чата — без проверок прав и типа
     * чата. Нужен только для того, чтобы список инструментов в запросе к
     * модели был неизменным: кэш подсказки совпадает по префиксу, и любое
     * изменение набора инструментов сбрасывает его целиком. Настоящие
     * инструменты при открытии чата добавляются поверх, с проверками.
     */
    public void addAllChatTools(long chatId, java.util.function.Consumer<Tool> addTool) {
        var view = new MessageFormatter.ChatView(telegram.myId(), 0);
        addTool.accept(searchMessages(chatId, view));
        addTool.accept(messagesAround(chatId, view));
        addTool.accept(scheduledMessages(chatId, view));
        addTool.accept(send(chatId));
        addTool.accept(stickers.send(chatId));
        addTool.accept(editMessage(chatId));
        addTool.accept(deleteMessage(chatId));
        addTool.accept(sendScheduledMessage(chatId));
        addTool.accept(changeScheduledMessage(chatId));
        addTool.accept(sendSilentMessage(chatId));
        addTool.accept(sendProtectedMessage(chatId));
        addTool.accept(sendVideoNote(chatId));
        addTool.accept(sendLocation(chatId));
        addTool.accept(sendVenue(chatId));
        addTool.accept(sendContact(chatId));
        addTool.accept(sendDice(chatId));
        addTool.accept(sendDocument(chatId));
        addTool.accept(sendAudio(chatId));
        addTool.accept(sendAlbum(chatId));
        addTool.accept(pinMessage(chatId));
        addTool.accept(postStoryTool());
        addTool.accept(chatPhoto(chatId));
        addTool.accept(react(chatId));
        addTool.accept(premiumReactionsTool(chatId));
        addTool.accept(pressButton(chatId));
        addTool.accept(saveMedia(chatId));
        addTool.accept(saveGif(chatId));
        addTool.accept(sendGif(chatId));
        addTool.accept(stickers.save());
        addTool.accept(stickers.savePack());
        addTool.accept(forward(chatId));
        addTool.accept(blockChat(chatId));
        addTool.accept(deleteChat(chatId));
        addTool.accept(removeContact());
        addTool.accept(muteChat(chatId));
        addTool.accept(archiveChat(chatId));
        addTool.accept(toggleChatPinned(chatId));
        addTool.accept(addChatMember(chatId));
        addTool.accept(markChatRead(chatId));
        addTool.accept(getPinnedMessages(chatId));
        addTool.accept(translateMessage(chatId));
        addTool.accept(reportChat(chatId));
        addTool.accept(clearHistory(chatId));
        addTool.accept(unblockUser(chatId));
        addTool.accept(userInfo(chatId));
        addTool.accept(chatMembers(chatId));
        addTool.accept(createForumTopic(chatId));
        addTool.accept(toggleProtectedContent(chatId));
        addTool.accept(chatEventLog(chatId));
        addTool.accept(markUnread(chatId));
        addTool.accept(setChatPermissions(chatId));
        addTool.accept(forumTopics(chatId));
        addTool.accept(editForumTopic(chatId));
        addTool.accept(deleteForumTopic(chatId));
        addTool.accept(toggleForumTopicClosed(chatId));
        addTool.accept(toggleForumTopicPinned(chatId));
        addTool.accept(chatJoinRequests(chatId));
        addTool.accept(processJoinRequest(chatId));
        addTool.accept(inviteLinks(chatId));
        addTool.accept(inviteLinkMembers(chatId));
        addTool.accept(deleteMessagesFromUser(chatId));
        addTool.accept(unpinAllMessages(chatId));
        addTool.accept(setMemberTag(chatId));
        addTool.accept(createChatInviteLink(chatId));
        addTool.accept(revokeChatInviteLink(chatId));
        addTool.accept(banChatMember(chatId));
        addTool.accept(unbanChatMember(chatId));
        addTool.accept(restrictChatMember(chatId));
        addTool.accept(setChatAdministrator(chatId));
        addTool.accept(setChatPhoto(chatId));
        addTool.accept(setChatTitle(chatId));
        addTool.accept(setChatDescription(chatId));
        addTool.accept(setMessageAutoDeleteTime(chatId));
        addTool.accept(setSlowModeDelay(chatId));
        addTool.accept(saveMeme(chatId));
        addTool.accept(inspectPoll(chatId));
        addTool.accept(votePoll(chatId));
        addTool.accept(createPoll(chatId));
        addTool.accept(closePoll(chatId));
        addTool.accept(commentOnPost(chatId));
        addTool.accept(noteAboutPerson());
    }

    /**
     * Стабильный «оставить на прочитанном»: чат берётся из аргумента, а не
     * захватывается при создании инструмента. Так схема не меняется от
     * уведомления к уведомлению, и кэш подсказки остаётся целым.
     */
    public Tool leaveOnReadTool() {
        return Tool.named("leave_on_read")
                .describedAs("Read the message without replying right now, and come back to it later. "
                        + "Use it when you're busy, drained, or simply have nothing to add yet — "
                        + "a real person doesn't answer everything instantly. Don't use it to dodge "
                        + "someone who needs you; use it like leaving a chat on read and answering when "
                        + "you actually have the head for it.")
                .requiredInteger("chat_id", "Chat id from the notification")
                .optionalString("why", "Short note to yourself: what you're doing instead or why you're "
                        + "not answering (\"на паре\", \"нет сил\", \"пусть остынет\", \"надо подумать\")")
                .optionalInteger("come_back_in_minutes", "Optional. When you'd like to revisit, in minutes "
                        + "(1-1440). If you leave it out, nothing will remind you automatically — "
                        + "you decide later whether to come back.")
                .build(arguments -> {
                    long chatId = Numbers.longAt(arguments, "chat_id", 0);
                    if (chatId == 0) {
                        return "Need the chat_id from the notification.";
                    }
                    String title = "";
                    try {
                        title = telegram.chatCached(chatId).title;
                    } catch (RuntimeException ignored) {
                        // названия нет — обработчик всё равно работает по id
                    }
                    return leaveOnRead(chatId, title).handler().call(arguments, ignored -> {});
                });
    }


    private record ChatHistory(TdApi.Chat chat, List<TdApi.Message> messages) {}

    /** Тот же «оставить на прочитанном», но чат уже известен (нотификация/открытый чат). */
    public Tool leaveOnRead(long chatId, String title) {
        return Tool.named("leave_on_read")
                .describedAs(title == null || title.isEmpty()
                        ? "Read the message without replying right now, and come back to it later. "
                        + "Use it when you're busy, drained, or simply have nothing to add yet — "
                        + "a real person doesn't answer everything instantly."
                        : "Read \"" + title + "\" without replying right now, and come back to it later. "
                        + "Use it when you're busy, drained, or simply have nothing to add yet.")
                .optionalString("why", "Short note to yourself: what you're doing instead or why you're "
                        + "not answering (\"на паре\", \"нет сил\", \"пусть остынет\", \"надо подумать\")")
                .optionalString("come_back_in_minutes", "Optional. When you'd like to revisit, in minutes "
                        + "(5-600). Default: random, within the next hour or two")
                .build(arguments -> {
                    telegram.delivery().requireReady();
                    if (actions instanceof TelegramActions.ReadOnly) {
                        return "Read-only mode: nothing was read.";
                    }
                    List<TdApi.Message> history = recentEnough(telegram.history(chatId, HISTORY_DEPTH));
                    if (!history.isEmpty()) {
                        actions.markRead(chatId, history.stream().mapToLong(message -> message.id).toArray(),
                                new TdApi.MessageSourceChatHistory());
                    } else {
                        // страница истории может прийти пустой, а последнее
                        // сообщение в чате есть: по нему и помечаем прочитанным
                        TdApi.Chat chat = telegram.chat(chatId);
                        if (chat != null && chat.lastMessage != null
                                && !chat.lastMessage.isOutgoing
                                && chat.lastMessage.id > chat.lastReadInboxMessageId) {
                            actions.markRead(chatId, new long[]{chat.lastMessage.id},
                                    new TdApi.MessageSourceChatHistory());
                        }
                    }
                    opened.add(chatId);
                    if (loop != null) {
                        loop.setCurrentChatId(chatId);
                    }
                    // TDLib мог ещё не подтвердить статус прочтения: она видит
                    // это и не заявляет «прочитала», пока сервер не согласился
                    if (telegram.chat(chatId).lastReadInboxMessageId < telegram.chat(chatId).lastMessage.id) {
                        return "You've seen the chat. TDLib has not yet updated the chat's read status, "
                                + "so don't claim you've read it until it does.";
                    }
                    String why = arguments.path("why").asText("").strip();
                    int minutes = minutesOf(arguments.path("come_back_in_minutes").asText("").strip());
                    if (minutes <= 0) {
                        // обычно человек возвращается в течение часа-двух
                        minutes = 40 + random.nextInt(80);
                    }
                    if (deferredReplies != null) {
                        deferredReplies.defer(chatId, title,
                                why.isEmpty() ? "прочитала и отложила" : why, minutes * 60_000L);
                    }
                    log.info("Чат {} оставлен на прочитанном, возврат через {} мин: {}", chatId, minutes, why);
                    return "Read it and put the phone down without answering. That's fine — you'll come "
                            + "back to it in about " + minutes + " min (sooner if you feel like it). "
                            + "You haven't replied yet, so don't say that you did.";
                });
    }

    /** Минуты из свободного текста: 5-600, иначе 0 (пусть выберет сама). */
    private static int minutesOf(String raw) {
        if (raw.isEmpty()) return 0;
        try { return Math.clamp(Integer.parseInt(raw), 5, 600); }
        catch (NumberFormatException e) { return 0; }
    }

    private record ChatRead(long lastViewedId, long inboxCursor) {
        boolean unconfirmed() { return lastViewedId > inboxCursor; }
    }

    private ChatHistory loadChatHistory(long chatId) {
        List<TdApi.Message> history = telegram.history(chatId, HISTORY_DEPTH);
        // TDLib can return a partial history page. Refresh the head after loading it.
        TdApi.Chat chat = telegram.chat(chatId);
        TdApi.Message head = chat.lastMessage;
        if (head != null && head.chatId == chatId && head.id > 0
                && (history.isEmpty() || history.getLast().id < head.id)) {
            history = new java.util.ArrayList<>(history.size() == HISTORY_DEPTH
                    ? history.subList(1, history.size()) : history);
            history.add(head);
        }
        return new ChatHistory(chat, history);
    }

    /** TDLib advances the inbox cursor through the newest viewed message, including outgoing ones. */
    private ChatRead markHistoryRead(ChatHistory history) {
        long before = history.chat().lastReadInboxMessageId;
        if (actions instanceof TelegramActions.ReadOnly) return new ChatRead(0, before);
        long chatId = history.chat().id;
        long[] viewed = history.messages().stream()
                .filter(m -> m.chatId == chatId && m.id > 0
                        && m.sendingState == null && m.schedulingState == null)
                .mapToLong(m -> m.id).distinct().toArray();
        if (viewed.length == 0) return new ChatRead(0, before);
        actions.markRead(chatId, viewed, new TdApi.MessageSourceChatHistory());
        long latest = java.util.Arrays.stream(viewed).max().orElseThrow();
        long after = telegram.chat(chatId).lastReadInboxMessageId;
        if (after < latest) {
            // Ok acknowledges ViewMessages, not a read receipt on the sender's device.
            log.debug("TDLib ещё не обновила отметку прочтения в чате {}: {} < {}", chatId, after, latest);
        }
        return new ChatRead(latest, after);
    }

    private void closeOpenedChat(long chatId) {
        if (!opened.contains(chatId)) return;
        try {
            actions.closeChat(chatId);
            opened.remove(chatId);
        } catch (RuntimeException e) {
            log.debug("Чат {} не закрылся: {}", chatId, e.getMessage());
        }
    }

    static int comebackMinutes(com.fasterxml.jackson.databind.JsonNode args) {
        if (!args.has("come_back_in_minutes")) return 0;
        return Numbers.longAt(args, "come_back_in_minutes").filter(n -> n >= 1 && n <= 1440)
                .map(Long::intValue).orElseThrow(() -> new IllegalArgumentException("Choose 1–1440 minutes, or omit the reminder."));
    }

    public Tool send(long chatId) {
        return Tool.named("send_telegram_message")
                .describedAs("Sends one short message to the currently opened chat. "
                        + "One call = one message. Split longer thoughts into several calls.\n\n"
                        + "For a custom emoji in text or a caption, choose an exact :custom:<id>: from "
                        + "#premium_emojis or from custom emoji metadata in the chat. Regular emoji stay as written.")
                .optionalString("text", "Text of the message. May be left out if you attach a photo or a voice "
                        + "message. Supports :custom:<id>: placeholders for premium emojis.")
                .optionalString("photo_filename", "Optional. Filename returned by take_photo — the photo will be "
                        + "sent with this text as its caption.")
                .optionalString("audio_filename", "Optional. Filename returned by record_audio — the voice message "
                        + "will be sent instead of text.")
                .optionalString("video_filename", "Optional. Filename of a video to send (e.g. a clip you "
                        + "downloaded in the browser) — the text becomes its caption.")
                .optionalString("reply_to_message_id",
                        "Optional. Quote a specific earlier message by its message_id. Leave empty for a normal "
                                + "reply — quoting every message looks unnatural in a live conversation.")
                .optionalInteger("topic_id", "Forum topic id from message metadata; inferred from the quoted message when omitted.")
                .build(arguments -> {
                    String text = arguments.path("text").asText("").replace("\r", "").strip();
                    String photoName = arguments.path("photo_filename").asText("").strip();
                    String audioName = arguments.path("audio_filename").asText("").strip();
                    String videoName = arguments.path("video_filename").asText("").strip();
                    if (actions instanceof TelegramActions.ReadOnly) return "Read-only mode: nothing was sent.";
                    List<String> confirmedParts = new java.util.ArrayList<>();
                    telegram.delivery().requireReady();

                    try {

                    if (text.isEmpty() && photoName.isEmpty() && audioName.isEmpty() && videoName.isEmpty()) {
                        throw new LowQualityException("Пустое сообщение отправлять незачем — напиши, что хотела.");
                    }
                    int attachments = (photoName.isEmpty() ? 0 : 1) + (audioName.isEmpty() ? 0 : 1)
                            + (videoName.isEmpty() ? 0 : 1);
                    if (attachments > 1) {
                        return "Attach only one thing at a time: a photo, a voice message or a video.";
                    }
                    if (!audioName.isEmpty() && !text.isEmpty()) {
                        // у голосового не бывает подписи: либо голос, либо текст
                        return "A voice message cannot carry text. Send them separately.";
                    }
                    if (text.length() > MAX_MESSAGE_LENGTH) {
                        throw new LowQualityException(
                                "Слишком длинно для переписки (%d символов). Разбей на несколько коротких сообщений."
                                        .formatted(text.length()));
                    }
                     MessageTarget target = messageTarget(chatId, arguments);
                     TdApi.MessageTopic topic = target.topic();

                    // снимок уходит с подписью — целиком тем текстом, что дала
                    // модель; дробить на дополнительные сообщения код не берётся
                    if (!photoName.isEmpty()) {
                        if (!isPlainFilename(photoName)) {
                            return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                        }
                        java.nio.file.Path photo = gallery.resolve(photoName);
                        if (!java.nio.file.Files.exists(photo) && memeBox != null) {
                            // не снимок из галереи — может, мем из коробки
                            java.nio.file.Path meme = memeBox.resolve(photoName);
                            if (meme != null) {
                                photo = meme;
                            }
                        }
                        if (!java.nio.file.Files.exists(photo)) {
                            return "There is no such photo. Take one with take_photo first, "
                                    + "or check your meme box with #meme_list.";
                        }
                        try (TypingIndicator uploading = TypingIndicator.uploadingPhoto(actions, chatId, topic)) {
                            actions.sendPhoto(chatId, photo, text, target.replyId(), topic);
                            confirmedParts.add("photo " + photoName);
                        }
                        log.info("Фото отправлено в чат {}: {}", chatId, photoName);
                        return "Photo sent.";
                    }

                    // ролик уходит с подписью из текста: так она кидает друзьям
                    // смешное видео или эдит
                    if (!videoName.isEmpty()) {
                        if (!isPlainFilename(videoName)) {
                            return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                        }
                        java.nio.file.Path video = resolveMedia(videoName);
                        if (video == null) {
                            return "There is no such video. Download one with #browser_download first.";
                        }
                        try (TypingIndicator uploading = TypingIndicator.uploadingVideo(actions, chatId, topic)) {
                            actions.sendVideo(chatId, video, text, target.replyId(), topic);
                        }
                        log.info("Видео отправлено в чат {}: {}", chatId, videoName);
                        return "Video sent.";
                    }

                    if (!audioName.isEmpty()) {
                        if (!isPlainFilename(audioName)) {
                            return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                        }
                        java.nio.file.Path recorded = voiceDir.resolve(audioName);
                        if (!java.nio.file.Files.exists(recorded)) {
                            return "There is no such voice message. Record one with record_audio first.";
                        }
                        try (TypingIndicator recording = TypingIndicator.recordingVoice(actions, chatId, topic)) {
                            actions.sendVoice(chatId, recorded, secondsOf(recorded), target.replyId(), topic);
                        }
                        log.info("Голосовое отправлено в чат {}: {}", chatId, audioName);
                        return "Voice message sent.";
                    }

                     long lastSent = sendWithTyping(chatId, topic, text, target.replyId());
                     if (lastSent == 0) return "No new message was sent.";
                    recordReplyStats(chatId, isGroupChat(chatId));
                    confirmedParts.add("message_id=" + lastSent);
                     log.info("Отправлено в чат {}: {}", chatId, text);

                    // запоминаем, что ждём ответ: если собеседник не ответит,
                    // она может вернуться к этому сама, когда решит
                    reconcileConfirmed();

                     return "Message sent; message_id=" + lastSent + ".";
                    } catch (ru.rainedev.raine.telegram.TelegramDelivery.Unavailable e) {
                        return (confirmedParts.isEmpty() ? "" : "Already confirmed: " + String.join(", ", confirmedParts)
                                + ". Do not repeat those parts.\n") + e.getMessage();
                    } finally {
                        reconcileConfirmed();
                    }
                });
    }

    private MessageTarget messageTarget(long chatId, com.fasterxml.jackson.databind.JsonNode args) {
        return MessageTarget.resolve(args, chatId, id -> telegram.message(chatId, id));
    }

    private long sendWithTyping(long chatId, TdApi.MessageTopic topic, String text, Long replyTo) {
        return sendWithTyping(actions, rhythm, chatId, topic, text, replyTo);
    }

    static long sendWithTyping(TelegramActions actions, TypingRhythm rhythm, long chatId, TdApi.MessageTopic topic,
                               String text, Long replyTo) {
        try (TypingIndicator ignored = TypingIndicator.typing(actions, chatId, topic)) {
            rhythm.sleepBefore(text.length());
            return actions.sendTextInTopic(chatId, text, replyTo, topic);
        }
    }

    /**
     * История чата ограничивается объёмом текста, а не числом сообщений.
     * Тридцать длинных постов из канала — это уже перебор контекста, а тридцать
     * «ок» — наоборот, слишком мелкий кусок разговора.
     *
     * @param history от старых к свежим
     */
    private List<TdApi.Message> recentEnough(List<TdApi.Message> history) {
        int budget = behaviour.chatHistoryLength();
        int taken = 0;
        int from = history.size();
        while (from > 0) {
            taken += MessageContent.describe(history.get(from - 1).content).length();
            from--;
            if (taken >= budget) {
                break;
            }
        }
        return history.subList(from, history.size());
    }

    /** Реакция — способ откликнуться, не заводя разговор. */
    /**
     * Нажать кнопку бота. Без этого она видит «[0] Да», но ответить боту не
     * может: Telegram ждёт callback, а не сообщение. Индекс берётся из того же
     * списка кнопок, что показан в переписке.
     */
    public Tool pressButton(long chatId) {
        return Tool.named("press_button")
                .describedAs("Press a button under a bot message. Take message_id and the [index] "
                        + "from <buttons> in the chat. For a link button it returns the link instead "
                        + "(open it with #browser_open); for a reply keyboard that sends text it types "
                        + "and sends that text like a person tapping it.")
                .requiredInteger("message_id", "Id of the message that has the buttons")
                .requiredInteger("button", "Button index from <buttons>, starting at 0")
                .build(arguments -> {
                    if (actions instanceof TelegramActions.ReadOnly) {
                        return "Read-only mode: no button was pressed.";
                    }
                    long messageId = Numbers.longAt(arguments, "message_id", 0);
                    int index = (int) Numbers.longAt(arguments, "button", -1);
                    TdApi.Message message = telegram.message(chatId, messageId).orElse(null);
                    if (message == null) {
                        return "There is no message with id " + messageId + " in this chat.";
                    }
                    if (message.replyMarkup instanceof TdApi.ReplyMarkupInlineKeyboard keyboard) {
                        java.util.List<TdApi.InlineKeyboardButton> buttons = new java.util.ArrayList<>();
                        for (TdApi.InlineKeyboardButton[] row : keyboard.rows == null
                                ? new TdApi.InlineKeyboardButton[0][] : keyboard.rows) {
                            buttons.addAll(java.util.Arrays.asList(row));
                        }
                        if (index < 0 || index >= buttons.size()) {
                            return "This message has " + buttons.size() + " buttons (0.." + (buttons.size() - 1) + ").";
                        }
                        TdApi.InlineKeyboardButton button = buttons.get(index);
                        if (button.type instanceof TdApi.InlineKeyboardButtonTypeCallback callback) {
                            // read, не perform: одинаковые нажатия «дальше» — это
                            // норма, а журнал повторов принял бы второе за дубль
                            TdApi.CallbackQueryAnswer answer = telegram.read(
                                    new TdApi.GetCallbackQueryAnswer(chatId, messageId,
                                            new TdApi.CallbackQueryPayloadData(callback.data)));
                            StringBuilder out = new StringBuilder("Pressed.");
                            if (answer != null && answer.text != null && !answer.text.isBlank()) {
                                out.append(' ').append(answer.text.strip());
                            }
                            if (answer != null && answer.url != null && !answer.url.isBlank()) {
                                out.append(" Link: ").append(answer.url);
                            }
                            return out.toString();
                        }
                        if (button.type instanceof TdApi.InlineKeyboardButtonTypeUrl url) {
                            return "That is a link button: " + url.url
                                    + ". Open it with #browser_open if you want to follow it.";
                        }
                        if (button.type instanceof TdApi.InlineKeyboardButtonTypeCopyText copy) {
                            return "That button copies: " + copy.text;
                        }
                        if (button.type instanceof TdApi.InlineKeyboardButtonTypeWebApp) {
                            return "That is a mini app button — Telegram opens it in a web view, which you "
                                    + "can't press here. Open its link in the browser instead if you have one.";
                        }
                        return "This button needs something Telegram-only (password, payment, game, "
                                + "user picker) and can't be pressed from here.";
                    }
                    if (message.replyMarkup instanceof TdApi.ReplyMarkupShowKeyboard keyboard) {
                        java.util.List<TdApi.KeyboardButton> buttons = new java.util.ArrayList<>();
                        for (TdApi.KeyboardButton[] row : keyboard.rows == null
                                ? new TdApi.KeyboardButton[0][] : keyboard.rows) {
                            buttons.addAll(java.util.Arrays.asList(row));
                        }
                        if (index < 0 || index >= buttons.size()) {
                            return "This message has " + buttons.size() + " buttons (0.." + (buttons.size() - 1) + ").";
                        }
                        TdApi.KeyboardButton button = buttons.get(index);
                        if (button.type instanceof TdApi.KeyboardButtonTypeText) {
                            long sent = actions.sendMessage(chatId, button.text, null);
                            return sent == 0 ? "Read-only mode: nothing was sent."
                                    : "Tapped: sent \"" + button.text + "\".";
                        }
                        return "That key asks Telegram for your phone/location/poll/people — it can't be "
                                + "faked from here. Type what you want instead.";
                    }
                    return "This message has no buttons.";
                });
    }

    public Tool react(long chatId) {
        return Tool.named("react_with_emoji")
                .describedAs("React only if it fits the message. With Premium, use #premium_reactions for this message "
                        + "and choose the exact custom:<id> yourself; no automatic swap. Without Premium, choose an allowed regular emoji.")
                .requiredInteger("message_id", "Id of the message to react to")
                .requiredString("emoji", "Premium 'custom:<id>' (preferred) or a regular emoji")
                .build(arguments -> {
                    if (actions instanceof TelegramActions.ReadOnly) return "Read-only mode: no reaction was submitted.";
                    telegram.delivery().requireReady();
                    long messageId = Numbers.longAt(arguments, "message_id", 0);
                    String raw = arguments.path("emoji").asText("").strip();
                    if (raw.isEmpty()) {
                        log.info("Реакция не поставлена: эмодзи не разобрано ({})",
                                arguments.path("emoji").asText(""));
                        return "Provide an emoji or custom:<id> to react with.";
                    }

                    if (telegram.message(chatId, messageId).isEmpty()) {
                        log.info("Реакция не поставлена: сообщения {} нет в чате {}", messageId, chatId);
                        return "There is no message with id " + messageId + " in this chat. Look at the "
                                + "message_id values you actually see here and pick one of those.";
                    }

                    try {
                        var options = telegram.reactionOptions(chatId, messageId);
                        if (options.unavailable()) return "Telegram doesn't allow reactions by this account on this message.";
                        String exact = options.select(raw).orElse(null);
                        if (exact == null) {
                            return options.premium() ? "Choose an allowed custom:<id> with #premium_reactions for this message, or skip."
                                    : "That reaction isn't available. Allowed: " + String.join(" ", options.plain());
                        }
                        if (exact.startsWith("custom:")) {
                            long id = Long.parseLong(exact.substring(7));
                            if (!options.custom().contains(id) && !telegram.knownCustomEmoji(id)) {
                                return "Unknown custom reaction. Choose an ID from #premium_reactions.";
                            }
                        }
                        actions.react(chatId, messageId, exact);
                        log.info("Реакция {} на сообщение {}", exact, messageId);
                        return "Reaction " + exact + " added.";
                    } catch (ru.rainedev.raine.telegram.TelegramDelivery.Unavailable e) {
                        return e.getMessage();
                    } catch (RuntimeException e) {
                        log.info("Реакция на сообщение {} не прошла: {}", messageId, e.getMessage());
                        return "Could not set the requested reaction: " + e.getMessage();
                    }
                });
    }

    /** Список чатов — как экран мессенджера: видно, где есть непрочитанное. */
    public Tool chatList() {
        return Tool.simple("get_telegram_chats", "Shows your Telegram chats with unread counts.", arguments -> {
            // от старых к свежим: список разбирается сверху вниз, и наверху
            // должно оказаться то, до чего иначе не дойдут руки
            List<TdApi.Chat> chats = new java.util.ArrayList<>(telegram.chats(CHAT_LIST_DEPTH));
            java.util.Collections.reverse(chats);

            // чат, с которым нельзя заговорить, в списке только мешает
            chats.removeIf(chat -> !allowed(chat));

            if (actingOnImpulse.getAsBoolean()) {
                // весь смысл порыва — вернуться к заглохшим разговорам. Про те,
                // где есть непрочитанное, она и так узнает из уведомлений
                chats.removeIf(chat -> chat.unreadCount > 0);
            }

            StringBuilder out = new StringBuilder(
                    "You are looking at your Telegram main screen. You see these chats:\n<chats>\n");
            for (TdApi.Chat chat : chats) {
                out.append("<chat id=\"").append(chat.id).append("\" title=\"").append(chat.title)
                        .append("\" kind=\"").append(kindOf(chat)).append('"');
                if (chat.unreadCount > 0) {
                    out.append(" unread_count=\"").append(chat.unreadCount).append('"');
                }
                // по одному названию не выбрать, кому написать: превью показывает,
                // о чём там речь и как давно
                String preview = previewOf(chat);
                if (!preview.isEmpty()) {
                    out.append('>').append(preview).append("</chat>\n");
                } else {
                    out.append("/>\n");
                }
            }
            return out.append("</chats>").toString();
        });
    }

    /** Поиск человека или чата — так завязывается разговор с тем, кому ещё не писала. */
    public Tool searchChats() {
        return Tool.named("search_chats")
                .describedAs("Finds a person or chat by name or @username. Searches your contacts, your existing "
                        + "chats and public channels at once. Use it before starting a conversation with someone "
                        + "new — if the chat already exists, continue there instead.")
                .requiredString("query", "Person's name, chat title or @username")
                .build(arguments -> {
                    String query = arguments.path("query").asText("").strip();
                    if (query.isEmpty()) {
                        return "Provide a name or @username to search for.";
                    }
                    Telegram.Found found = telegram.searchChats(query, SEARCH_LIMIT);
                    if (found.isEmpty()) {
                        return "Nothing found for: " + query;
                    }
                    // разделено нарочно: со своими разговор продолжают с того места,
                    // где он встал, а к чужим приходят с нуля — это разные ситуации
                    StringBuilder out = new StringBuilder();
                    appendChats(out, "chats_you_are_already_in", found.mine());
                    appendChats(out, "chats_that_do_not_know_you", found.elsewhere());
                    return out.toString();
                });
    }

    private static void appendChats(StringBuilder out, String tag, List<TdApi.Chat> chats) {
        if (chats.isEmpty()) {
            return;
        }
        out.append('<').append(tag).append(">\n");
        for (TdApi.Chat chat : chats) {
            out.append("<chat id=\"").append(chat.id)
                    .append("\" title=\"").append(chat.title)
                    .append("\" kind=\"").append(kindOf(chat))
                    .append("\"/>\n");
        }
        out.append("</").append(tag).append(">\n");
    }

    /** Тип важен: с человеком можно заговорить, а в канал не напишешь. */
    private static String kindOf(TdApi.Chat chat) {
        return switch (ChatKind.of(chat)) {
            case DM -> "person";
            case GROUP -> "group";
            case CHANNEL -> "channel";
        };
    }

    /** Кто и что написал последним, и когда — как в списке чатов обычного клиента. */
    private String previewOf(TdApi.Chat chat) {
        if (chat.lastMessage == null) {
            return "";
        }
        long senderId = chat.lastMessage.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0;
        String preview = (telegram.nameOf(senderId) + ": "
                + ru.rainedev.raine.phone.MessageContent.describe(chat.lastMessage.content)).replace("\n", " ");
        if (preview.length() > PREVIEW_LENGTH) {
            preview = preview.substring(0, 30) + "..." + preview.substring(preview.length() - 30);
        }
        return preview + " (" + ru.rainedev.raine.phone.TimeAgo.of(chat.lastMessage.date) + ")";
    }

    /** Свои контакты — список людей, которых она знает по именам. */
    public Tool contactList() {
        return Tool.simple("get_contacts", "Shows people saved in your contacts.", arguments -> {
            List<TdApi.User> contacts = telegram.contacts(CONTACT_LIMIT);
            if (contacts.isEmpty()) {
                return "Your contact list is empty.";
            }
            StringBuilder out = new StringBuilder("<contacts>\n");
            for (TdApi.User user : contacts) {
                out.append("<contact user_id=\"").append(user.id).append("\" name=\"")
                        .append((user.firstName + " " + user.lastName).strip()).append("\"/>\n");
            }
            return out.append("</contacts>").toString();
        });
    }

    /**
     * Сохранение в контакты. Человек, записанный по имени, потом находится
     * поиском — иначе он теряется среди чатов, как только переписка уходит вниз.
     */
    public Tool saveContact() {
        return Tool.named("save_contact")
                .describedAs("Saves a person to your contacts so you can find them by name later. Use it when "
                        + "you got to know someone and want to keep them.")
                .requiredInteger("user_id", "Id of the person")
                .requiredString("first_name", "How you want to call them in your contacts")
                .optionalString("last_name", "Optional last name")
                .build(arguments -> {
                    long userId = Numbers.longAt(arguments, "user_id", 0);
                    String firstName = arguments.path("first_name").asText("").strip();
                    if (userId == 0 || firstName.isEmpty()) {
                        return "Both user_id and first_name are required.";
                    }
                    actions.saveContact(userId, firstName, arguments.path("last_name").asText("").strip());
                    log.info("Контакт сохранён: {} ({})", firstName, userId);
                    return "Contact saved.";
                });
    }

    /** Открытие чата по идентификатору — так она пишет первой. */
    public Tool openById() {
        return Tool.named("open_chat_by_id")
                .describedAs("Opens a chat by its id. Find the id in a notification, the chat list or search results. "
                        + "Opening another chat replaces the previously opened one.")
                .requiredInteger("chat_id", "Id of the chat to open. A message_id will not work here.")
                .buildContextual((arguments, addTool) -> {
                    // два разных чата за один шаг — верный признак путаницы,
                    // и следом за этим сообщение уходит не тому
                    if (ru.rainedev.raine.core.CurrentStep.countOf("open_chat_by_id") > 1) {
                        return "Choose one chat to open in this step. You can switch chats at the next step.";
                    }
                    long chatId = Numbers.longAt(arguments, "chat_id", 0);
                    try {
                        return open(chatId).handler().call(arguments, addTool);
                    } catch (RuntimeException e) {
                        return notFound(e) ? noSuchChat(chatId) : rethrow(e);
                    }
                });
    }

    private static boolean notFound(RuntimeException e) {
        return String.valueOf(e.getMessage()).toLowerCase().contains("chat not found");
    }

    private static String rethrow(RuntimeException e) {
        throw e;
    }

    /**
     * «Chat not found» — единственное, что она видела, и по этому ответу нельзя
     * понять, что делать дальше: за месяц она одиннадцать раз пробовала открыть
     * чат по числу, которое чатом не было (чаще всего — по message_id, они в
     * разметке выглядят такими же длинными числами). Ответ должен говорить,
     * где взять настоящий идентификатор.
     */
    static String noSuchChat(long chatId) {
        log.info("Чат {} не найден — похоже, это не идентификатор чата", chatId);
        return "There is no chat with id " + chatId + ". That number is not a chat id — a message_id, "
                + "or an id you recalled from somewhere, will not work here. Find the chat first: "
                + "search_chats by name, or get_telegram_chats to list them, and take chat_id from there.";
    }

    /** Пересылка — поделиться чужим постом, не пересказывая его. */
    public Tool forward(long fromChatId) {
        return Tool.named("forward_message")
                .describedAs("Forwards a message from this chat to another one — to a friend, a group, or to your "
                        + "saved messages. Use it when you find something worth sharing. You can add a comment; "
                        + "it goes as a separate message after the forward, the way people do it.")
                .requiredString("message_id", "Id of the message to forward, or several ids separated by commas")
                .requiredInteger("to_chat_id", "Id of the destination chat. Use your own chat id to save it "
                        + "for yourself.")
                .optionalString("comment", "Optional. Your reaction, sent right after the forwarded message.")
                .optionalBoolean("copy", "Send as a copy without the 'forwarded from' tag (default false)")
                .optionalInteger("topic_id", "Optional. Forum topic id in the destination chat")
                .build(arguments -> {
                    long toChatId = Numbers.longAt(arguments, "to_chat_id", 0);
                    long[] ids = messageIds(arguments.path("message_id").asText(""));
                    Integer topicId = topicOf(arguments);
                    if (toChatId == 0) return "Provide the destination chat ID.";
                    // получатель тоже должен быть в круге общения: иначе переписку
                    // можно переслать кому угодно в обход ограничения
                    if (!allowed(telegram.chatCached(toChatId))) {
                        log.info("Пересылка в чат {} вне круга общения отклонена", toChatId);
                        return "You cannot forward anything to that chat.";
                    }
                    // проверяем до отправки: переслать половину и упасть хуже,
                    // чем не пересылать вовсе
                    for (long id : ids) {
                        if (telegram.message(fromChatId, id).isEmpty()) {
                            return "Message " + id + " is not in this chat.";
                        }
                    }
                    actions.forward(toChatId, fromChatId, ids, arguments.path("copy").asBoolean(false), topicId);
                    log.info("Переслано сообщений: {} в чат {}", ids.length, toChatId);

                    String comment = arguments.path("comment").asText("").strip();
                    if (!comment.isEmpty()) {
                        try {
                            long commentId = sendWithTyping(toChatId, TelegramActions.forumTopic(topicId), comment, null);
                            if (commentId == 0) return "Forward confirmed; the separate comment was not sent. Do not repeat the forward.";
                        } catch (RuntimeException e) {
                            return "Forward confirmed. Do not repeat it. Separate comment result: " + e.getMessage();
                        }
                        recordReplyStats(toChatId, isGroupChat(toChatId));
                        log.info("Комментарий к пересылке: {}", comment);
                        return "Messages forwarded and separate comment sent.";
                    }
                    return "Message forwarded.";
                });
    }

    /** Правка уже отправленного — вместо второго сообщения «*опечатка». */
    public Tool editMessage(long chatId) {
        return Tool.named("edit_message_text")
                .describedAs("Edits the text of your own message you have already sent. Use this to fix a typo "
                        + "or correct a mistake you notice in your own message.")
                .requiredInteger("message_id", "Id of your message")
                .requiredString("text", "New text")
                .build(arguments -> {
                    long messageId = Numbers.longAt(arguments, "message_id", 0);
                    String text = arguments.path("text").asText("").strip();
                    if (text.isEmpty()) {
                        return "New text must not be empty.";
                    }
                    // сверяемся с Telegram: у него свой идентификатор, и правка
                    // по выдуманному номеру молча уходила бы в никуда
                    var existing = telegram.message(chatId, messageId).orElse(null);
                    if (!isOwnMessage(existing, chatId, messageId)) {
                        return "This tool can only edit your own messages in the open chat.";
                    }
                    var properties = telegram.read(new TdApi.GetMessageProperties(chatId, messageId));
                    if (properties == null || !properties.canBeEdited) return "Telegram does not allow editing that message.";
                    // у подписи к снимку правится не текст, а именно подпись
                    boolean isMedia = !(existing.content instanceof TdApi.MessageText);
                    actions.editText(chatId, messageId, text, isMedia);
                    telegram.forgetMessage(chatId, messageId);
                    log.info("Сообщение {} изменено", messageId);
                    return "Message edited.";
                });
    }

    /** Удаление своего сообщения — передумала. */
    public Tool deleteMessage(long chatId) {
        return Tool.named("remove_message")
                .describedAs("Deletes your own message for everyone. Use it when you sent something to the wrong "
                        + "chat or want to take it back.")
                .requiredString("message_id", "Id of your message, or several ids separated by commas")
                .build(arguments -> {
                    long[] ids = messageIds(arguments.path("message_id").asText(""));
                    for (long id : ids) {
                        if (!isOwnMessage(telegram.message(chatId, id).orElse(null), chatId, id)) {
                            return "Message " + id + " is not yours in this chat. No messages were deleted.";
                        }
                        var properties = telegram.read(new TdApi.GetMessageProperties(chatId, id));
                        if (properties == null || !properties.canBeDeletedForAllUsers) {
                            return "Telegram does not allow removing message " + id + " for everyone. No messages were deleted.";
                        }
                    }
                    actions.deleteMessages(chatId, ids);
                    for (long id : ids) telegram.forgetMessage(chatId, id);
                    log.info("Удалено сообщений: {}", ids.length);
                    return "Deleted " + ids.length + " message(s).";
                });
    }

    static long[] messageIds(String raw) {
        var ids = new java.util.LinkedHashSet<Long>();
        String input = raw.strip();
        for (String part : input.split("[\\s,]+")) {
            try {
                long id = Long.parseLong(part);
                if (id <= 0) throw new NumberFormatException();
                ids.add(id);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Provide only positive message IDs from the chat. No action was submitted.");
            }
        }
        if (ids.isEmpty() || input.startsWith(",")) throw new IllegalArgumentException("Provide at least one message ID.");
        return ids.stream().mapToLong(Long::longValue).toArray();
    }

    private static boolean isOwnMessage(TdApi.Message message, long chatId, long messageId) {
        return message != null && message.isOutgoing && message.chatId == chatId && message.id == messageId;
    }

    /** Крайняя мера против того, кто не понимает отказа. */
    public Tool blockChat(long chatId) {
        return Tool.simple("remove_and_ban_chat",
                """
                Removes this chat from your list; for a private chat it also stops that person from writing to you.
                Use this if:
                - you dislike this chat and this person;
                - they are consistently rude to you (consult #ask before deciding);
                - they are needy: asking you to roleplay, to write code, to solve their tasks.
                You are not an assistant. It is fine to close a door.""",
                arguments -> {
                    actions.blockAndLeave(chatId);
                    log.info("Чат {} заблокирован", chatId);
                    return "Chat blocked.";
                });
    }

    
    
    
    /** Поиск по переписке — «когда мы это обсуждали?». */
    public Tool searchMessages(long chatId, MessageFormatter.ChatView view) {
        return Tool.named("search_messages")
                .describedAs("Searches messages by their verbatim text, like the search in a Telegram client. "
                        + "Unlike #ask this does not use your diary — it finds an exact phrase, link or quote as "
                        + "Telegram stored it. Set everywhere to true to search across all your chats.")
                .requiredString("query", "Verbatim text (or part of it) to search for")
                .optionalString("everywhere", "Set to \"true\" to search across all your chats, not just this one.")
                .optionalString("sender_id", "Optional. Only messages from this person, by user_id.")
                .optionalString("from_days_ago", "Optional. Only messages sent at most this many days ago, "
                        + "e.g. 7 for the last week.")
                .optionalString("to_days_ago", "Optional. Only messages sent at least this many days ago, "
                        + "e.g. 1 for up until yesterday.")
                .optionalString("limit", "Optional. How many results to show. Default 20, at most 50.")
                .build(arguments -> {
                    String query = arguments.path("query").asText("").strip();
                    if (query.isEmpty()) {
                        return "Provide words to search for.";
                    }
                    boolean everywhere = "true".equalsIgnoreCase(arguments.path("everywhere").asText("false"));
                    long senderId = Numbers.longAt(arguments, "sender_id", 0);
                    long fromDaysAgo = Numbers.longAt(arguments, "from_days_ago", 0);
                    long toDaysAgo = Numbers.longAt(arguments, "to_days_ago", 0);

                    int limit = (int) Math.clamp(Numbers.longAt(arguments, "limit", SEARCH_LIMIT), 1, MAX_SEARCH_LIMIT);

                    Telegram.FoundMessages found;
                    if (everywhere) {
                        // поиск по всем чатам не должен выдавать переписку с теми,
                        // с кем ей вообще не положено общаться
                        Telegram.FoundMessages all = telegram.searchAllMessages(query, limit, fromDaysAgo, toDaysAgo);
                        found = new Telegram.FoundMessages(all.messages().stream()
                                .filter(message -> allowed(telegram.chatCached(message.chatId)))
                                .filter(message -> senderId == 0 || senderOf(message) == senderId)
                                .toList(), all.total());
                    } else {
                        found = telegram.searchMessages(chatId, query, senderId, limit, fromDaysAgo, toDaysAgo);
                    }
                    if (found.isEmpty()) {
                        return "Nothing found for: " + query;
                    }
                    // видно, показали ли всё или только верхушку: от этого зависит,
                    // стоит ли уточнять запрос
                    StringBuilder out = new StringBuilder("<found total_count=\"")
                            .append(found.total()).append("\" returned_count=\"")
                            .append(found.messages().size()).append("\">\n");
                    for (TdApi.Message message : found.messages()) {
                        // при поиске по всем чатам иначе непонятно, где это было сказано
                        if (everywhere) {
                            out.append("<in chat_id=\"").append(message.chatId).append("\" title=\"")
                                    .append(telegram.chatCached(message.chatId).title).append("\">\n");
                        }
                        out.append(screen.formatter().format(message, view));
                        if (everywhere) {
                            out.append("</in>\n");
                        }
                    }
                    return out.append("</found>\n").toString();
                });
    }

    /** Контекст вокруг найденного: одна реплика без соседних часто непонятна. */
    public Tool messagesAround(long chatId, MessageFormatter.ChatView view) {
        return Tool.named("view_messages_around")
                .describedAs("Shows messages before and after a given message_id, so you can see what was being "
                        + "discussed. Use it after search_messages found something but you need the context around "
                        + "it. The message itself is included and marked.")
                .requiredInteger("message_id", "Id of the message to look around")
                .optionalString("chat_id", "Optional. Chat to look in. Defaults to the chat you have open.")
                .optionalString("before", "Optional. How many older messages to include. Default 10.")
                .optionalString("after", "Optional. How many newer messages to include. Default 10.")
                .build(arguments -> {
                    long target = Numbers.longAt(arguments, "message_id", 0);
                    // поиск по всем чатам находит сообщения где угодно — смотреть
                    // вокруг них тоже надо уметь, не открывая чат целиком
                    long where = Numbers.longAt(arguments, "chat_id", chatId);
                    if (where != chatId && !allowed(telegram.chatCached(where))) {
                        log.info("Просмотр чата {} вне круга общения отклонён", where);
                        return "No such chat.";
                    }
                    int before = window(arguments, "before");
                    int after = window(arguments, "after");
                    List<TdApi.Message> around = telegram.messagesAround(where, target, before, after);
                    if (around.isEmpty()) {
                        return "Nothing around that message.";
                    }
                    StringBuilder out = new StringBuilder("<messages_around message_id=\"")
                            .append(target).append("\" chat_id=\"").append(where).append("\">\n");
                    for (TdApi.Message message : around) {
                        out.append(screen.formatter().format(message, view, message.id == target));
                    }
                    return out.append("</messages_around>\n").toString();
                });
    }

    private static long senderOf(TdApi.Message message) {
        return message != null && message.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0;
    }

    /** Окно ограничено: слишком широкое затопит контекст и вытеснит сам разговор. */
    private static int window(com.fasterxml.jackson.databind.JsonNode arguments, String name) {
        int value = arguments.path(name).asInt(AROUND_DEPTH);
        return Math.clamp(value, 0, MAX_AROUND);
    }

    private String render(List<TdApi.Message> messages, MessageFormatter.ChatView view) {
        StringBuilder out = new StringBuilder();
        for (TdApi.Message message : messages) {
            out.append(screen.formatter().format(message, view));
        }
        return out.toString();
    }

    /**
     * Комментарий под постом канала. В самом канале ответить нельзя — поста
     * пишется в привязанную группу обсуждения и появляется под постом как
     * комментарий, ровно так же, как у живого подписчика.
     */
    public Tool commentOnPost(long channelChatId) {
        return Tool.named("comment_on_post")
                .describedAs("Leaves a comment under a post in this channel. It shows up in the post's "
                        + "comment section (the channel's discussion group), exactly like when a real "
                        + "subscriber taps 'Leave a comment'. Keep it short and natural - one line, your "
                        + "own voice, like you're reacting to the post. Only comment when you genuinely "
                        + "have something to say; don't comment on every post.")
                .requiredInteger("message_id", "Id of the channel post you want to comment on (from the messages here)")
                .requiredString("text", "Your comment - short, casual, in your own words")
                .build(arguments -> {
                    long messageId = Numbers.longAt(arguments, "message_id", 0);
                    String text = arguments.path("text").asText("").replace("\r", "").strip();
                    if (messageId == 0 || text.isEmpty()) {
                        return "Provide message_id and the comment text.";
                    }
                    if (text.length() > MAX_MESSAGE_LENGTH) {
                        return "Too long for a comment. Keep it to a line or two.";
                    }
                    var target = telegram.discussionFor(channelChatId, messageId);
                    if (target.isEmpty()) {
                        return "This post has no comment section (the channel has no discussion group), so "
                                + "there's nowhere to comment. You can still react to it with #react_with_emoji.";
                    }
                    long discussionChatId = target.get().chatId();
                     try {
                         long thread = target.get().messageThreadId();
                         long sent = sendWithTyping(discussionChatId, new TdApi.MessageTopicThread(thread), text, thread);
                        recordReplyStats(discussionChatId, isGroupChat(discussionChatId));
                        if (sent == 0) return "Read-only mode: no comment was sent.";
                         log.info("Комментарий под постом {} (чат {}): {}", messageId, discussionChatId, text);
                        return "Comment posted under the message.";
                    } catch (ru.rainedev.raine.telegram.TelegramDelivery.Unavailable e) {
                        return e.getMessage();
                    } catch (RuntimeException e) {
                        log.info("Комментарий под постом {} не отправился: {}", messageId, e.getMessage());
                        return "Telegram didn't accept the comment (you may not be allowed to post there). "
                                + "Nothing is broken - just react to the post instead.";
                    }
                });
    }

    /**
     * Полный доступ: код больше не решает, с кем ей можно говорить. Список
     * чатов, поиск, пересылка и открытие любого чата доступны ей целиком, а
     * отвечать или нет — её собственный выбор в каждом разговоре.
     */
    private boolean allowed(TdApi.Chat chat) {
        return true;
    }


    /**
     * Имя файла приходит от модели, а значит может прийти что угодно. Без этой
     * проверки «../../» в имени вывел бы за пределы галереи — к любому файлу
     * на диске.
     */
    /** Разбирает "1,2,3" в массив id, молча пропуская мусор. */
    private static long[] idsOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return new long[0];
        }
        java.util.List<Long> ids = new java.util.ArrayList<>();
        for (String part : raw.split("[,\\s]+")) {
            try {
                long id = Long.parseLong(part.strip());
                if (id != 0) ids.add(id);
            } catch (NumberFormatException ignored) {
                // мусор пропускаем
            }
        }
        return ids.stream().mapToLong(Long::longValue).toArray();
    }

    private static boolean isPlainFilename(String name) {
        return !name.isEmpty() && !name.contains("/") && !name.contains("\\") && !name.contains("..");
    }

    private static Integer topicOf(com.fasterxml.jackson.databind.JsonNode arguments) {
        return MessageTarget.forumTopicId(arguments);
    }

    private void applyTarget(TdApi.SendMessage request, com.fasterxml.jackson.databind.JsonNode arguments) {
        messageTarget(request.chatId, arguments).applyTo(request);
    }

    /** Модель присылает координаты строкой или числом, с запятой или точкой. */
    private static double doubleOf(com.fasterxml.jackson.databind.JsonNode arguments, String name, double fallback) {
        String raw = arguments.path(name).asText("").strip().replace(',', '.');
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Поиск публичного канала или группы по юзернейму или ссылке — так люди ищут в
     * Telegram авторов, которых увидели на сайте или где угодно.
     */
    public Tool findChat() {
        return Tool.named("find_chat")
                .describedAs("Look up a public Telegram channel or group by its @username or a t.me link. "
                        + "Use it when you want to find someone's Telegram — an author you saw online, "
                        + "a channel someone mentioned. Returns the chat id and title; subscribe with "
                        + "#join_chat, or read it first with #open_chat_by_id.")
                .requiredString("username", "The @username, t.me/name, or https://t.me/name")
                .build(arguments -> {
                    String raw = arguments.path("username").asText("").strip();
                    if (raw.isEmpty()) {
                        return "Say which @username or t.me link to look up.";
                    }
                    // принимает и @nick, и t.me/nick, и полную ссылку — нормализуем к нику.
                    // ссылки-приглашения (t.me/+abc) не ищем, их сразу в #join_chat.
                    String clean = ru.rainedev.raine.telegram.Telegram
                            .normalizeTelegramLink(raw)
                            .replaceFirst("^https://t\\.me/", "")
                            .replaceFirst("^\\+.*", "");
                    if (clean.isEmpty()) {
                        return "This looks like an invite link (t.me/+...). Use #join_chat with the "
                                + "link= parameter directly.";
                    }
                    java.util.Optional<Long> chatId = telegram.searchPublicChat(clean);
                    if (chatId.isEmpty()) {
                        return "There's no public channel or group @" + clean + " on Telegram. They may use "
                                + "a different username here, or have nothing here at all.";
                    }
                    try {
                        TdApi.Chat chat = telegram.chatCached(chatId.get());
                        String kind = telegram.isChannel(chatId.get()) ? "channel" : "group";
                        return "Found " + kind + " \"" + chat.title + "\" (@" + clean + "), "
                                + "chat_id=" + chatId.get()
                                + ". Subscribe with #join_chat, or read first with #open_chat_by_id.";
                    } catch (RuntimeException e) {
                        return "Found chat_id=" + chatId.get() + " for @" + clean
                                + " but couldn't read its title yet. You can still open it with "
                                + "#open_chat_by_id or subscribe with #join_chat.";
                    }
                });
    }

    /**
     * Подписка на канал или вход в группу. Её собственное решение — как у
     * человека: увидела интересного автора и захотела следить.
     */
    public Tool joinChat() {
        return Tool.named("join_chat")
                .describedAs("Subscribe to a public channel or join a group. Pass EITHER the chat_id (from "
                        + "#find_chat / #search_chats) OR the telegram link the author left in their profile "
                        + "(like t.me/theirchannel or t.me/+AbCdEf, public or invite). It's your call: subscribe "
                        + "when you actually want to follow them. Reading without subscribing is fine too.")
                .optionalInteger("chat_id", "Id of the channel or group")
                .optionalString("link", "A t.me link or @username from the author's bio")
                .build(arguments -> {
                    long chatId = Numbers.longAt(arguments, "chat_id", 0);
                    String link = arguments.path("link").asText("").strip();
                    if (chatId == 0 && link.isEmpty()) {
                        return "Give me a chat_id (from #find_chat or #search_chats) or a t.me link "
                                + "(the one the author left in their profile).";
                    }

                    ru.rainedev.raine.telegram.Telegram.JoinOutcome outcome = link.isEmpty()
                            ? actions.joinChat(chatId)
                            : actions.joinChatByLink(link);

                    if (!outcome.joined()) {
                        String what = link.isEmpty() ? "this chat" : link;
                        return "Couldn't subscribe to " + what + ": " + outcome.description() + ".";
                    }

                    String title;
                    try {
                        title = telegram.chatCached(chatId != 0 ? chatId
                                : (telegram.searchPublicChat(link).orElse(0L))).title;
                    } catch (RuntimeException e) {
                        title = link.isEmpty() ? "chat " + chatId : link;
                    }
                    return "Subscribed to \"" + title + "\". New posts will show up in your chat list "
                            + "(#get_telegram_chats); open the chat to read them.";
                });
    }

    // ──────────────────────── Управление собственным профилем ────────────────────────

    public Tool myProfile() {
        return Tool.named("my_profile")
                .describedAs("See your current Telegram profile: display name, bio and whether you have a "
                        + "profile photo. Use it before changing anything so you know what's there now.")
                .build(args -> {
                    String name = telegram.myName();
                    String bio = telegram.myBio();
                    boolean hasPhoto = !telegram.myProfilePhotoIds().isEmpty();
                    boolean premium = telegram.isPremium();
                    return "<my_profile>\n"
                            + "name: " + (name.isEmpty() ? "(not set)" : name) + '\n'
                            + "bio: " + (bio.isEmpty() ? "(empty)" : bio) + '\n'
                            + "profile_photo: " + (hasPhoto ? "yes" : "no") + '\n'
                            + "premium: " + (premium ? "yes" : "no") + '\n'
                            + "</my_profile>\n";
                });
    }

    public Tool setMyBio() {
        return Tool.named("set_my_bio")
                .describedAs("Change your Telegram bio ('About'). Write whatever feels right — a mood, "
                        + "a quote, what you're into, or empty to clear. Max 70 characters.")
                .requiredString("bio", "The new bio text (empty string to clear)")
                .build(args -> {
                    String bio = args.path("bio").asText("");
                    if (bio.length() > 70) {
                        return "Telegram bios are limited to 70 characters. Yours is " + bio.length()
                                + ". Shorten it and try again.";
                    }
                    if (telegram.setBio(bio)) {
                        return bio.isEmpty() ? "Bio cleared." : "Bio updated to: \"" + bio + "\"";
                    }
                    return "Couldn't update the bio — Telegram might be unreachable.";
                });
    }

    public Tool setMyName() {
        return Tool.named("set_my_name")
                .describedAs("Change your Telegram display name. People change nicknames, add emoji, "
                        + "drop their last name — all normal. Don't impersonate anyone.")
                .requiredString("first_name", "Your new first name / nickname")
                .optionalString("last_name", "Last name (leave empty to remove it)")
                .build(args -> {
                    String first = args.path("first_name").asText("").strip();
                    String last = args.path("last_name").asText("").strip();
                    if (first.isEmpty()) return "First name can't be empty.";
                    if (telegram.setName(first, last)) {
                        return "Name updated to: \"" + first + (last.isEmpty() ? "" : " " + last) + "\"";
                    }
                    return "Couldn't update the name — Telegram might be unreachable.";
                });
    }

    public Tool setMyPhoto() {
        return Tool.named("set_my_photo")
                .describedAs("Set a profile photo from a file in your gallery. Take a selfie with #take_photo, "
                        + "generate an image, or pick a screenshot. Must be yours or something you made.")
                .requiredString("filename", "File name from your gallery")
                .build(args -> {
                    String name = args.path("filename").asText("").strip();
                    if (name.isEmpty()) return "Which file? Pass the filename from your gallery.";
                    if (!isPlainFilename(name)) return "That filename doesn't look right.";
                    java.nio.file.Path file = resolveMedia(name);
                    if (file == null) return "There's no file named \"" + name + "\" in your gallery.";
                    if (telegram.setProfilePhoto(file)) return "Profile photo updated to \"" + name + "\".";
                    return "Couldn't set the profile photo — Telegram might be unreachable.";
                });
    }

    public Tool clearMyPhoto() {
        return Tool.named("clear_my_photo")
                .describedAs("Remove all profile photos. You'll appear without an avatar until you set a new one.")
                .build(args -> telegram.deleteAllProfilePhotos()
                        ? "Profile photos removed." : "Couldn't remove profile photos.");
    }

    public Tool setMyMusic() {
        return Tool.named("set_my_music")
                .describedAs("Set your Telegram profile music from an audio file in your gallery (e.g. a downloaded song). "
                        + "You can download a track with #browser_download, then set it here. "
                        + "Title and performer are optional but recommended — they show on your profile.")
                .requiredString("filename", "Audio file name from your gallery (plain file name, e.g. song.mp3)")
                .optionalString("title", "Track title (shown on profile)")
                .optionalString("performer", "Artist/performer name")
                .optionalInteger("duration", "Duration in seconds (auto-detected if omitted)")
                .build(args -> {
                    String name = args.path("filename").asText("").strip();
                    if (name.isEmpty()) return "Which file? Pass the filename from your gallery.";
                    if (!isPlainFilename(name)) return "That filename doesn't look right.";
                    java.nio.file.Path file = resolveMedia(name);
                    if (file == null) return "There's no file named \"" + name + "\" in your gallery.";
                    String title = args.path("title").asText("").strip();
                    String performer = args.path("performer").asText("").strip();
                    int duration = args.path("duration").asInt(0);
                    if (duration <= 0) {
                        duration = probeAudioDuration(file);
                    }
                    if (telegram.setProfileMusic(file, title, performer, duration)) {
                        return "Profile music set to \"" + (title.isEmpty() ? name : title)
                                + (performer.isEmpty() ? "" : " — " + performer) + "\".";
                    }
                    return "Couldn't set profile music — Telegram might be unreachable.";
                });
    }

    public Tool clearMyMusic() {
        return Tool.named("clear_my_music")
                .describedAs("Remove your current profile music. You'll have no music on your profile until you set a new one.")
                .build(args -> {
                    List<Telegram.ProfileAudio> music = telegram.getProfileMusic();
                    if (music.isEmpty()) {
                        return "No profile music to remove.";
                    }
                    boolean ok = true;
                    for (Telegram.ProfileAudio track : music) {
                        if (!telegram.removeProfileMusic((int) track.fileId())) {
                            ok = false;
                        }
                    }
                    return ok ? "Profile music removed." : "Couldn't remove all profile music.";
                });
    }

    public Tool myMusic() {
        return Tool.named("my_music")
                .describedAs("Show your current profile music tracks.")
                .build(args -> {
                    List<Telegram.ProfileAudio> music = telegram.getProfileMusic();
                    if (music.isEmpty()) {
                        return "No profile music set.";
                    }
                    StringBuilder out = new StringBuilder("Your profile music:\n");
                    for (Telegram.ProfileAudio track : music) {
                        out.append("  • ")
                                .append(track.title().isEmpty() ? "Unknown" : track.title())
                                .append(track.performer().isEmpty() ? "" : " — " + track.performer())
                                .append(" [id=").append(track.fileId()).append("]")
                                .append(" (").append(track.duration()).append("s)\n");
                    }
                    return out.toString();
                });
    }

    // ──────────────────────── GIF-ки: сохранять и отправлять ────────────────────────

    /**
     * Список сохранённых гифок — как «Избранное» в Telegram. Она видит id,
     * чтобы потом отправить или удалить.
     */
    /**
     * Гифка по короткому номеру или по настоящему id. Номер надёжнее:
     * длинный id модель иногда переписывает с ошибкой.
     */
    private java.util.Optional<Telegram.AnimationRef> resolveGif(com.fasterxml.jackson.databind.JsonNode args) {
        long ref = ru.rainedev.raine.core.Numbers.longAt(args, "ref", 0);
        if (ref > 0 && ref <= Integer.MAX_VALUE) {
            java.util.OptionalLong id = gifRefs.idFor((int) ref);
            if (id.isPresent()) {
                return telegram.animation(id.getAsLong());
            }
        }
        long animationId = ru.rainedev.raine.core.Numbers.longAt(args, "animation_id", 0);
        return animationId == 0
                ? java.util.Optional.empty()
                : telegram.animation(animationId);
    }

    // ──────────────── Антидетект-браузер (Camoufox) ────────────────
    // Для сайтов, которые режут playwright-автоматизацию: TikTok и подобные.
    // Обычный браузер остаётся для всего остального; она сама выбирает, чем идти.

    public java.util.List<Tool> camoufoxTools() {
        if (camoufox == null) return java.util.List.of();
        try {
            var list = new java.util.ArrayList<Tool>();
            list.add(camoufoxNavigate());
            list.add(camoufoxRead());
            list.add(camoufoxClick());
            list.add(camoufoxType());
            list.add(camoufoxKey());
            list.add(camoufoxDrag());
            list.add(camoufoxEval());
            list.add(camoufoxFill());
            list.add(camoufoxScroll());
            list.add(camoufoxScreenshot());
            return list;
        } catch (RuntimeException e) {
            log.warn("Camoufox-инструменты недоступны: {}", e.getMessage());
            return java.util.List.of();
        }
    }

    private String cam(String text) {
        return ru.rainedev.raine.phone.ControlMarkers.sanitize(text);
    }

    private Tool camoufoxNavigate() {
        return Tool.named("camoufox_open")
                .describedAs("Open a page in the stealth browser (Camoufox) — for sites that block automation, "
                        + "like TikTok. Comes back with the page text. For everything else use the regular browser.")
                .requiredString("url", "Page address, e.g. tiktok.com/@username")
                .build(args -> {
                    String url = args.path("url").asText("").strip();
                    if (url.isEmpty()) return "Which address?";
                    String result = camoufox.navigate(url);
                    String text = camoufox.text();
                    return cam(result + "\n\nPage text:\n" + (text.length() > 4000 ? text.substring(0, 4000) + "…" : text));
                });
    }

    private Tool camoufoxRead() {
        return Tool.named("camoufox_read")
                .describedAs("Read the current page in the stealth browser: text of the page and fresh HTML snippet. "
                        + "Use after any action or to see what changed.")
                .build(args -> {
                    String text = camoufox.text();
                    String html = camoufox.html();
                    String htmlSnippet = html.length() > 2000 ? html.substring(0, 2000) + "…" : html;
                    return cam("Page text:\n" + (text.length() > 6000 ? text.substring(0, 6000) + "…" : text)
                            + "\n\nHTML snippet:\n" + htmlSnippet);
                });
    }

    private Tool camoufoxClick() {
        return Tool.named("camoufox_click")
                .describedAs("Click at x,y in the stealth browser window (1280x800, pixels). "
                        + "Check the page text after to see what changed.")
                .requiredInteger("x", "X coordinate in pixels")
                .requiredInteger("y", "Y coordinate in pixels")
                .build(args -> {
                    int x = args.path("x").asInt(-1);
                    int y = args.path("y").asInt(-1);
                    if (x < 0 || y < 0) return "Coordinates must be positive.";
                    String result = camoufox.click(x, y, "px");
                    String text = camoufox.text();
                    return cam(result + "\n\nPage text after:\n" + (text.length() > 3000 ? text.substring(0, 3000) + "…" : text));
                });
    }

    private Tool camoufoxType() {
        return Tool.named("camoufox_type")
                .describedAs("Type text with the keyboard into the stealth browser (wherever the focus is). "
                        + "Click the input field first with camoufox_click.")
                .requiredString("text", "Text to type")
                .optionalBoolean("submit", "Press Enter after typing (default false)")
                .build(args -> {
                    String text = args.path("text").asText("");
                    if (text.isEmpty()) return "What should I type?";
                    String result = camoufox.type(text);
                    if (args.path("submit").asBoolean(false)) {
                        camoufox.key("Enter");
                        return cam(result + " Enter нажат. Проверь текст страницы: ушло ли сообщение.");
                    }
                    return cam(result);
                });
    }

    private Tool camoufoxKey() {
        return Tool.named("camoufox_key")
                .describedAs("Press a key in the stealth browser: Enter, Escape, ArrowDown, Tab and so on.")
                .requiredString("key", "Key name, e.g. Enter")
                .build(args -> {
                    String key = args.path("key").asText("").strip();
                    if (key.isEmpty()) return "Which key?";
                    return cam(camoufox.key(key));
                });
    }

    private Tool camoufoxDrag() {
        return Tool.named("camoufox_drag")
                .describedAs("Hold the mouse button and drag through several points in the stealth browser — "
                        + "for slider captchas (fit-the-puzzle) and sliders. Points as x,y pairs separated by ';'. "
                        + "The button stays pressed for the whole path: estimate the target, drag through it, "
                        + "and add 1-2 correction points past it inside the same hold.")
                .requiredString("points", "Path as x,y pairs separated by ';', e.g. \"498,523; 560,523; 540,523\"")
                .build(args -> {
                    String raw = args.path("points").asText("").strip();
                    if (raw.isEmpty()) return "Give a path of points.";
                    java.util.List<int[]> parsed = new java.util.ArrayList<>();
                    for (String pair : raw.split(";")) {
                        String[] xy = pair.strip().split("[,\\s]+");
                        if (xy.length < 2) return "Each point needs x and y: \"498,523\".";
                        try {
                            parsed.add(new int[]{Integer.parseInt(xy[0].strip()), Integer.parseInt(xy[1].strip())});
                        } catch (NumberFormatException e) {
                            return "Coordinates must be integers.";
                        }
                    }
                    if (parsed.size() < 2) return "At least two points for a drag.";
                    int[][] pts = parsed.toArray(new int[0][]);
                    String result = camoufox.drag(java.util.Arrays.asList(pts));
                    String text = camoufox.text();
                    return cam(result + "\n\nPage text after:\n" + (text.length() > 3000 ? text.substring(0, 3000) + "…" : text));
                });
    }

    private Tool camoufoxFill() {
        return Tool.named("camoufox_fill")
                .describedAs("Reliable text input into a field or contenteditable (comment boxes, forms): "
                        + "clicks the element, then replaces its text. Use selector from camoufox_eval. "
                        + "Works where typing key-by-key fails (React/Draft.js editors like TikTok comments).")
                .requiredString("selector", "CSS selector of the field, e.g. [contenteditable=\"true\"]")
                .requiredString("text", "Text to put into the field")
                .build(args -> {
                    String sel = args.path("selector").asText("").strip();
                    String text = args.path("text").asText();
                    if (sel.isEmpty()) return "Give a CSS selector.";
                    return cam(camoufox.fill(sel, text));
                });
    }

    private Tool camoufoxEval() {
        return Tool.named("camoufox_eval")
                .describedAs("Run JavaScript in the stealth browser page and get the result — for things the "
                        + "page text doesn't show: element positions, button states, hidden fields.")
                .requiredString("js", "JavaScript expression, e.g. \"document.querySelector('button').textContent\"")
                .build(args -> {
                    String js = args.path("js").asText("");
                    if (js.isEmpty()) return "Give a JS expression.";
                    return cam(camoufox.evalJs(js));
                });
    }

    private Tool camoufoxScroll() {
        return Tool.named("camoufox_scroll")
                .describedAs("Scroll the page in the stealth browser: positive dy down, negative up.")
                .requiredInteger("dy", "Scroll amount in pixels (positive = down)")
                .build(args -> {
                    int dy = args.path("dy").asInt(0);
                    String result = camoufox.evalJs("window.scrollBy(0, " + dy + "); window.scrollY");
                    return cam("Прокрутила. " + result);
                });
    }

    private Tool camoufoxScreenshot() {
        return Tool.named("camoufox_screenshot")
                .describedAs("Screenshot of the stealth browser window — приходит картинкой, чтобы увидеть страницу глазами.")
                .build(args -> {
                    String b64 = camoufox.screenshot();
                    if (b64 == null || b64.isEmpty()) return "Скриншот не удался.";
                    byte[] png = java.util.Base64.getDecoder().decode(b64);
                    ru.rainedev.raine.core.ToolAttachments.image(png, "image/png", "Экран антидетект-браузера (1280x800, пиксели)");
                    return "Вот экран антидетект-браузера.";
                });
    }

    public Tool gifList() {
        return Tool.named("gif_list")
                .describedAs("Shows your saved GIFs (favorite animations). Each has a short ref you pass to "
                        + "#send_gif. These are the GIFs you've kept for yourself.")
                .build(args -> {
                    List<TdApi.Animation> saved = telegram.savedAnimations(40);
                    if (saved.isEmpty()) {
                        return "No saved GIFs yet. When someone sends a funny GIF, save it with #save_gif.";
                    }
                    StringBuilder out = new StringBuilder("<saved_gifs count=\"").append(saved.size()).append("\">\n");
                    for (TdApi.Animation anim : saved) {
                        out.append("<gif ref=\"").append(gifRefs.refFor(anim.animation.id))
                                .append("\" animation_id=\"").append(anim.animation.id)
                                .append("\" duration=\"").append(anim.duration)
                                .append("\" size=\"").append(anim.width).append('x').append(anim.height)
                                .append("\"/>").append('\n');
                    }
                    out.append("</saved_gifs>\n");
                    return out.toString();
                });
    }

    /**
     * Сохранить чужую гифку себе — как «забрать стикер». Берёт animation_id
     * из сообщения [гифка animation_id=N] в истории чата.
     */
    public Tool saveGif(long chatId) {
        return Tool.named("save_gif")
                .describedAs("Save a GIF someone sent so you can use it later. Pass its short ref from the "
                        + "message (shown as [гифка ref=N]). Like stealing a sticker — you keep it for yourself.")
                .optionalInteger("ref", "Short GIF number from the message (preferred)")
                .optionalString("animation_id", "The animation_id from the message, if you have it")
                .build(args -> {
                    java.util.Optional<Telegram.AnimationRef> ref = resolveGif(args);
                    long fileId = ru.rainedev.raine.core.Numbers.longAt(args, "animation_id", 0);
                    if (ref.isEmpty()) {
                        return "I don't know that GIF — it wasn't in this conversation, or I missed it. "
                                + "Check the animation_id in the message.";
                    }
                    try {
                        telegram.saveAnimation(ref.get());
                        log.info("Сохранила гифку {}", fileId);
                        return "GIF saved! Find it in #gif_list and send with #send_gif.";
                    } catch (RuntimeException e) {
                        return "Couldn't save the GIF: " + e.getMessage();
                    }
                });
    }

    /** Отправить сохранённую гифку в чат. */
    public Tool sendGif(long chatId) {
        return Tool.named("send_gif")
                .describedAs("Send one of your saved GIFs to this chat. Call #gif_list first to see what you have.")
                .optionalInteger("ref", "Short GIF number from #gif_list (preferred)")
                .optionalString("animation_id", "The animation_id from #gif_list, if you have it")
                .optionalString("caption", "Optional caption")
                .optionalString("reply_to_message_id", "Optional message to reply to")
                .optionalInteger("topic_id", "Forum topic ID; inferred from the reply when omitted")
                .build(args -> {
                    java.util.Optional<Telegram.AnimationRef> ref = resolveGif(args);
                    if (ref.isEmpty()) {
                        return "I don't have that GIF saved. Check #gif_list for what's available.";
                    }
                    String caption = args.path("caption").asText("").strip();
                    try {
                        MessageTarget target = messageTarget(chatId, args);
                        actions.sendAnimation(chatId, ref.get(), caption, target.replyId(), target.topic());
                        log.info("Отправила гифку в чат {} (ref={})", chatId, args.path("ref").asText(""));
                        return "GIF sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send the GIF: " + e.getMessage();
                    }
                });
    }


    // ─── Chat management tools ───

    /** Закрепить/открепить сообщение в чате. */
    public Tool pinMessage(long chatId) {
        return Tool.named("pin_message")
                .describedAs("Pin or unpin a message in this chat. Pinned messages stay at the top — "
                        + "use for important info, funny moments, or your own reminders.")
                .requiredInteger("message_id", "The message ID to pin/unpin")
                .optionalBoolean("unpin", "Set true to unpin instead of pin (default false)")
                .optionalBoolean("notify", "Notify chat members about the pin (default false — silent pin)")
                .build(args -> {
                    long messageId = ru.rainedev.raine.core.Numbers.longAt(args, "message_id", 0);
                    boolean unpin = args.path("unpin").asBoolean(false);
                    boolean notify = args.path("notify").asBoolean(false);
                    if (messageId == 0) {
                        return "Which message? Pass its message_id.";
                    }
                    try {
                        if (unpin) {
                            telegram.perform(new TdApi.UnpinChatMessage(chatId, messageId));
                        } else {
                            telegram.perform(new TdApi.PinChatMessage(chatId, messageId, !notify, false));
                        }
                        return unpin ? "Message unpinned." : "Message pinned" + (notify ? " with notification." : " silently.");
                    } catch (RuntimeException e) {
                        return "Couldn't pin/unpin: " + e.getMessage();
                    }
                });
    }

    /** Удалить/покинуть чат. */
    public Tool deleteChat(long chatId) {
        return Tool.named("delete_chat")
                .describedAs("Delete this chat from your list, or leave a group/channel.")
                .optionalBoolean("leave_only", "Just leave group/channel without deleting history (default false)")
                .build(args -> {
                    boolean leaveOnly = args.path("leave_only").asBoolean(false);
                    try {
                        if (leaveOnly) {
                            telegram.perform(new TdApi.LeaveChat(chatId));
                            return "Left the chat.";
                        } else {
                            telegram.perform(new TdApi.DeleteChat(chatId));
                            return "Chat deleted from your side.";
                        }
                    } catch (RuntimeException e) {
                        return "Couldn't delete/leave: " + e.getMessage();
                    }
                });
    }

    /**
     * Удалить контакт. Один инструмент на два случая: по user_id из любого
     * места и по чату, который сейчас открыт. Раньше это были два разных
     * инструмента с одним именем, и один молча затирал другой в наборе.
     */
    public Tool removeContact() {
        return Tool.named("remove_contact")
                .describedAs("Remove a user from your contacts. They won't be notified. "
                        + "Pass user_id, or chat_id of a private chat to remove that person.")
                .optionalInteger("user_id", "User ID to remove from contacts")
                .optionalInteger("chat_id", "Private chat whose person to remove, if user_id is unknown")
                .build(args -> {
                    long userId = ru.rainedev.raine.core.Numbers.longAt(args, "user_id", 0);
                    long chatId = ru.rainedev.raine.core.Numbers.longAt(args, "chat_id", 0);
                    try {
                        if (userId == 0 && chatId != 0) {
                            TdApi.Chat chat = telegram.chat(chatId);
                            if (chat.type instanceof TdApi.ChatTypePrivate priv) {
                                userId = priv.userId;
                            } else {
                                return "This only works in private chats.";
                            }
                        }
                        if (userId == 0) return "Pass user_id or chat_id.";
                        telegram.perform(new TdApi.RemoveContacts(new long[]{userId}));
                        return "Contact removed.";
                    } catch (RuntimeException e) {
                        return "Couldn't remove contact: " + e.getMessage();
                    }
                });
    }

    /** Пометить чат как прочитанный. */
    public Tool markChatRead(long chatId) {
        return Tool.named("mark_chat_read")
                .describedAs("Mark chat as read. Useful for 'I'll deal with this later' workflow.")
                .build(args -> {
                    try {
                         if (actions instanceof TelegramActions.ReadOnly) return "Read-only mode: nothing was marked.";
                         TdApi.Chat chat = telegram.chat(chatId);
                         if (!allowed(chat)) return "No such chat.";
                         ChatRead read = markHistoryRead(loadChatHistory(chatId));
                         if (read.lastViewedId() == 0) return "No chat history to mark as read.";
                         return read.unconfirmed() ? "TDLib has not yet updated the chat's read status."
                                 : "Chat marked as read.";
                    } catch (RuntimeException e) {
                        return "Couldn't mark chat: " + e.getMessage();
                    }
                });
    }

    /** Отправить сообщение с расписанием (scheduled). */
    public Tool sendScheduledMessage(long chatId) {
        return Tool.named("send_scheduled_message")
                .describedAs("Send a message at a specific time in the future. Use Unix timestamp for schedule_date.")
                .requiredString("text", "Message text")
                .requiredInteger("schedule_date", "Future Unix timestamp in seconds")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String text = args.path("text").asText("").strip();
                    if (text.isEmpty()) return "Provide the message text.";
                    int scheduleDate = futureScheduleDate(args, java.time.Instant.now());
                    try {
                        TdApi.InputMessageText content = new TdApi.InputMessageText();
                        content.text = telegram.formattedText(text);
                        TdApi.MessageSendOptions options = new TdApi.MessageSendOptions();
                        options.schedulingState = new TdApi.MessageSchedulingStateSendAtDate(scheduleDate, 0);
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                        request.options = options;
                        applyTarget(request, args);
                        TdApi.Message scheduled = telegram.perform(request);
                        if (scheduled.schedulingState instanceof TdApi.MessageSchedulingStateSendAtDate state) {
                            return "Message scheduled for " + java.time.Instant.ofEpochSecond(state.sendDate)
                                    + "; message_id=" + scheduled.id + ". It has not been delivered yet.";
                        }
                        return "Telegram returned message_id=" + scheduled.id
                                + " without the requested scheduling state. Check the scheduled queue before acting again.";
                    } catch (RuntimeException e) {
                        return "Couldn't schedule: " + e.getMessage();
                    }
                });
    }

    private Tool scheduledMessages(long chatId, MessageFormatter.ChatView view) {
        return Tool.simple("list_scheduled_messages", "Inspect scheduled messages in the open chat without sending anything.", args -> {
            var messages = telegram.read(new TdApi.GetChatScheduledMessages(chatId));
            if (messages.messages == null || messages.messages.length == 0) return "No scheduled messages in this chat.";
            StringBuilder out = new StringBuilder();
            for (var message : messages.messages) {
                if (message == null || message.schedulingState == null) continue;
                if (message.schedulingState instanceof TdApi.MessageSchedulingStateSendAtDate when) {
                    out.append("Scheduled for ").append(java.time.Instant.ofEpochSecond(when.sendDate)).append('\n');
                } else {
                    out.append("Scheduled: ").append(message.schedulingState.getClass().getSimpleName()).append('\n');
                }
                out.append(screen.formatter().formatBriefly(message, view));
            }
            return out.isEmpty() ? "No scheduled messages in this chat." : out.toString();
        });
    }

    private Tool changeScheduledMessage(long chatId) {
        return Tool.named("change_scheduled_message")
                .describedAs("Reschedule or cancel a queued message. Inspect #list_scheduled_messages first.")
                .requiredInteger("message_id", "Scheduled message ID from this chat")
                .requiredString("action", "'reschedule' or 'cancel'")
                .optionalInteger("schedule_date", "New future Unix timestamp in seconds, for 'reschedule'")
                .build(args -> {
                    long id = Numbers.longAt(args, "message_id", 0);
                    String action = args.path("action").asText();
                    if (!action.equals("reschedule") && !action.equals("cancel")) return "Choose reschedule or cancel.";
                    if (action.equals("cancel") && args.has("schedule_date")) return "Omit schedule_date when cancelling.";
                    int date = action.equals("reschedule") ? futureScheduleDate(args, java.time.Instant.now()) : 0;
                    var message = telegram.read(new TdApi.GetMessage(chatId, id));
                    if (!isOwnMessage(message, chatId, id) || message.schedulingState == null) {
                        return "That message is not yours in the scheduled queue. Nothing changed.";
                    }
                    var properties = telegram.read(new TdApi.GetMessageProperties(chatId, id));
                    if (action.equals("reschedule")) {
                        if (properties == null || !properties.canEditSchedulingState) return "Telegram doesn't allow rescheduling that message.";
                        int repeat = message.schedulingState instanceof TdApi.MessageSchedulingStateSendAtDate state
                                ? state.repeatPeriod : 0;
                        telegram.perform(new TdApi.EditMessageSchedulingState(chatId, id,
                                new TdApi.MessageSchedulingStateSendAtDate(date, repeat)));
                    } else {
                        if (properties == null || !properties.canBeDeletedOnlyForSelf && !properties.canBeDeletedForAllUsers) {
                            return "Telegram doesn't allow cancelling that message.";
                        }
                        telegram.perform(new TdApi.DeleteMessages(chatId, new long[]{id}, false));
                    }
                    telegram.forgetMessage(chatId, id);
                    return action.equals("cancel") ? "Scheduled message cancelled." : "Message rescheduled for " + java.time.Instant.ofEpochSecond(date) + ".";
                });
    }

    static int futureScheduleDate(com.fasterxml.jackson.databind.JsonNode args, java.time.Instant now) {
        return Numbers.longAt(args, "schedule_date").filter(date -> date > now.getEpochSecond() && date <= Integer.MAX_VALUE)
                .map(Long::intValue).orElseThrow(() -> new IllegalArgumentException("Use a future schedule_date in Unix seconds."));
    }

    /** Отправить тихое сообщение (без уведомления). */
    public Tool sendSilentMessage(long chatId) {
        return Tool.named("send_silent_message")
                .describedAs("Send a message without notification (silent). Recipient won't get a push/sound.")
                .requiredString("text", "Message text")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String text = args.path("text").asText("").strip();
                    if (text.isEmpty()) return "Need text.";
                    try {
                        TdApi.InputMessageText content = new TdApi.InputMessageText();
                         content.text = telegram.formattedText(text);
                        TdApi.MessageSendOptions options = new TdApi.MessageSendOptions();
                        options.disableNotification = true;
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                        request.options = options;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Silent message sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send silent: " + e.getMessage();
                    }
                });
    }

    /** Отправить защищённое сообщение (нельзя переслать/сохранить). */
    public Tool sendProtectedMessage(long chatId) {
        return Tool.named("send_protected_message")
                .describedAs("Send a message with content protection — recipient can't forward, save, or screenshot (on supported clients).")
                .requiredString("text", "Message text")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String text = args.path("text").asText("").strip();
                    if (text.isEmpty()) return "Need text.";
                    try {
                        TdApi.InputMessageText content = new TdApi.InputMessageText();
                         content.text = telegram.formattedText(text);
                        TdApi.MessageSendOptions options = new TdApi.MessageSendOptions();
                        options.protectContent = true;
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                        request.options = options;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Protected message sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send protected: " + e.getMessage();
                    }
                });
    }

    /** Видео-кружок (round video note). */
    public Tool sendVideoNote(long chatId) {
        return Tool.named("send_video_note")
                .describedAs("Send a round video message (video note). Record with camera first or use existing video file.")
                .requiredString("video_filename", "Filename from take_photo or gallery (must be round video)")
                .optionalInteger("duration", "Duration in seconds")
                .optionalInteger("length", "Video width/height in pixels")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String fileName = args.path("video_filename").asText("").strip();
                    if (fileName.isEmpty()) return "Need video_filename.";
                    if (!isPlainFilename(fileName)) {
                        return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                    }
                    java.nio.file.Path videoFile = resolveMedia(fileName);
                    if (videoFile == null) {
                        return "There is no such video file.";
                    }
                    int duration = args.path("duration").asInt(0);
                    int length = args.path("length").asInt(240);
                    try {
                        TdApi.InputMessageVideoNote content = new TdApi.InputMessageVideoNote();
                        TdApi.InputVideoNote videoNote = new TdApi.InputVideoNote();
                        videoNote.videoNote = new TdApi.InputFileLocal(videoFile.toAbsolutePath().toString());
                        videoNote.duration = duration;
                        videoNote.length = length;
                        content.videoNote = videoNote;
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Video note sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send video note: " + e.getMessage();
                    }
                });
    }

    /** Отправить локацию. */
    public Tool sendLocation(long chatId) {
        return Tool.named("send_location")
                .describedAs("Send your current location or a specific place. Static locations work; live locations not supported in this TDLib version.")
                .requiredString("latitude", "Latitude")
                .requiredString("longitude", "Longitude")
                .optionalInteger("live_period", "Live location duration in seconds (0 = static — NOT SUPPORTED in this TDLib version)")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    double lat = doubleOf(args, "latitude", 0);
                    double lon = doubleOf(args, "longitude", 0);
                    if (lat == 0 && lon == 0) return "Need latitude and longitude.";
                    int live = args.path("live_period").asInt(0);
                    if (live > 0) return "Live locations not supported in this TDLib version. Use static location (live_period=0 or omit).";
                    try {
                        TdApi.InputMessageLocation content = new TdApi.InputMessageLocation(
                                new TdApi.Location(lat, lon, 0));
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Location sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send location: " + e.getMessage();
                    }
                });
    }

    /** Отправить место (venue). */
    public Tool sendVenue(long chatId) {
        return Tool.named("send_venue")
                .describedAs("Send a venue/place with title, address, and location.")
                .requiredString("latitude", "Latitude")
                .requiredString("longitude", "Longitude")
                .requiredString("title", "Venue title")
                .requiredString("address", "Address")
                .optionalString("foursquare_id", "Foursquare ID (provider)")
                .optionalString("provider", "Provider")
                .optionalString("type", "Type")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    double lat = doubleOf(args, "latitude", 0);
                    double lon = doubleOf(args, "longitude", 0);
                    String title = args.path("title").asText("").strip();
                    String address = args.path("address").asText("").strip();
                    String provider = args.path("provider").asText("").strip();
                    String foursquare = args.path("foursquare_id").asText("").strip();
                    String type = args.path("type").asText("").strip();
                    if (lat == 0 && lon == 0) return "Need latitude and longitude.";
                    if (title.isEmpty() || address.isEmpty()) return "Need title and address.";
                    try {
                        TdApi.Location location = new TdApi.Location(lat, lon, 0);
                        // Venue constructor: (Location, title, address, provider, id, type)
                        TdApi.Venue venue = new TdApi.Venue(location, title, address, provider, foursquare, type);
                        TdApi.InputMessageVenue content = new TdApi.InputMessageVenue(venue);
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Venue sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send venue: " + e.getMessage();
                    }
                });
    }

    /** Отправить контакт. */
    public Tool sendContact(long chatId) {
        return Tool.named("send_contact")
                .describedAs("Send a contact card.")
                .requiredString("phone_number", "Phone number")
                .requiredString("first_name", "First name")
                .optionalString("last_name", "Last name")
                .optionalString("vcard", "vCard data")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String phone = args.path("phone_number").asText("").strip();
                    String first = args.path("first_name").asText("").strip();
                    String last = args.path("last_name").asText("").strip();
                    String vcard = args.path("vcard").asText("").strip();
                    if (phone.isEmpty() || first.isEmpty()) return "Need phone_number and first_name.";
                    try {
                        TdApi.Contact contact = new TdApi.Contact();
                        contact.phoneNumber = phone;
                        contact.firstName = first;
                        contact.lastName = last;
                        contact.vcard = vcard;
                        TdApi.InputMessageContact content = new TdApi.InputMessageContact(contact);
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Contact sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send contact: " + e.getMessage();
                    }
                });
    }

    /** Кинуть кубик/дартс/баскетбол/футбол/слот/боулинг. */
    public Tool sendDice(long chatId) {
        return Tool.named("send_dice")
                .describedAs("Send a dice/emoji game: 🎲 🎯 🏀 ⚽ 🎰 🎳")
                .requiredString("emoji", "Emoji: 🎲 🎯 🏀 ⚽ 🎰 🎳")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String emoji = args.path("emoji").asText("").strip();
                    if (emoji.isEmpty()) return "Need emoji (🎲 🎯 🏀 ⚽ 🎰 🎳).";
                    try {
                        TdApi.InputMessageDice content = new TdApi.InputMessageDice();
                        content.emoji = emoji;
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Dice sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send dice: " + e.getMessage();
                    }
                });
    }

    /** Создать инвайт-ссылку для чата. */
    public Tool createChatInviteLink(long chatId) {
        return Tool.named("create_chat_invite_link")
                .describedAs("Create an invite link for this chat/group/channel. Returns the link.")
                .optionalString("name", "Link name")
                .optionalString("expire_date", "Unix timestamp when link expires (0 = never)")
                .optionalInteger("member_limit", "Max members via this link (0 = unlimited)")
                .optionalBoolean("creates_join_request", "If true, users send join requests instead of joining directly")
                .build(args -> {
                    String name = args.path("name").asText("").strip();
                    int expire = args.path("expire_date").asInt(0);
                    int limit = args.path("member_limit").asInt(0);
                    boolean joinReq = args.path("creates_join_request").asBoolean(false);
                    try {
                        TdApi.CreateChatInviteLink request = new TdApi.CreateChatInviteLink();
                        request.chatId = chatId;
                        request.name = name;
                        request.expirationDate = expire;
                        request.memberLimit = limit;
                        request.createsJoinRequest = joinReq;
                        TdApi.ChatInviteLink link = telegram.perform(request);
                        return "Invite link: " + link.inviteLink;
                    } catch (RuntimeException e) {
                        return "Couldn't create invite link: " + e.getMessage();
                    }
                });
    }

    /** Отозвать инвайт-ссылку. */
    public Tool revokeChatInviteLink(long chatId) {
        return Tool.named("revoke_chat_invite_link")
                .describedAs("Revoke an invite link. Pass the invite link URL.")
                .requiredString("invite_link", "The invite link to revoke")
                .build(args -> {
                    String link = args.path("invite_link").asText("").strip();
                    if (link.isEmpty()) return "Need invite_link.";
                    try {
                        telegram.perform(new TdApi.RevokeChatInviteLink(chatId, link));
                        return "Invite link revoked.";
                    } catch (RuntimeException e) {
                        return "Couldn't revoke: " + e.getMessage();
                    }
                });
    }

    /** Забанить пользователя в чате. */
    public Tool banChatMember(long chatId) {
        return Tool.named("ban_chat_member")
                .describedAs("Ban a user from this group/supergroup. They can't rejoin unless unbanned.")
                .requiredString("user_id", "User ID to ban")
                .optionalInteger("until_date", "Unix timestamp when ban expires (0 = forever)")
                .optionalBoolean("revoke_messages", "Delete their messages (default true)")
                .build(args -> {
                    long userId = ru.rainedev.raine.core.Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    int until = args.path("until_date").asInt(0);
                    boolean revoke = args.path("revoke_messages").asBoolean(true);
                    try {
                        TdApi.BanChatMember request = new TdApi.BanChatMember();
                        request.chatId = chatId;
                        request.memberId = new TdApi.MessageSenderUser(userId);
                        request.bannedUntilDate = until;
                        request.revokeMessages = revoke;
                        telegram.perform(request);
                        return until > 0 ? "User banned until " + java.time.Instant.ofEpochSecond(until) : "User banned permanently.";
                    } catch (RuntimeException e) {
                        return "Couldn't ban: " + e.getMessage();
                    }
                });
    }

    /** Разбанить пользователя. */
    public Tool unbanChatMember(long chatId) {
        return Tool.named("unban_chat_member")
                .describedAs("Unban a previously banned user. They can join again if they have a link.")
                .requiredString("user_id", "User ID to unban")
                .build(args -> {
                    long userId = ru.rainedev.raine.core.Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    try {
                        TdApi.SetChatMemberStatus request = new TdApi.SetChatMemberStatus();
                        request.chatId = chatId;
                        request.memberId = new TdApi.MessageSenderUser(userId);
                        request.status = new TdApi.ChatMemberStatusMember();
                        telegram.perform(request);
                        return "User unbanned.";
                    } catch (RuntimeException e) {
                        return "Couldn't unban: " + e.getMessage();
                    }
                });
    }

    /** Ограничить пользователя (restrict/mute). */
    public Tool restrictChatMember(long chatId) {
        return Tool.named("restrict_chat_member")
                .describedAs("Restrict a user's permissions in a supergroup (mute, ban media, etc.).")
                .requiredString("user_id", "User ID")
                .optionalBoolean("is_muted", "Mute: can't send messages")
                .optionalBoolean("can_send_media", "Can send media")
                .optionalBoolean("can_send_other", "Can send stickers, GIFs, games, inline")
                .optionalBoolean("can_add_web_page_previews", "Can add link previews")
                .optionalInteger("until_date", "Unix timestamp when restriction expires (0 = forever)")
                .build(args -> {
                    long userId = ru.rainedev.raine.core.Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    boolean muted = args.path("is_muted").asBoolean(false);
                    boolean media = args.path("can_send_media").asBoolean(true);
                    boolean other = args.path("can_send_other").asBoolean(true);
                    boolean preview = args.path("can_add_web_page_previews").asBoolean(true);
                    int until = args.path("until_date").asInt(0);
                    try {
                        TdApi.SetChatMemberStatus request = new TdApi.SetChatMemberStatus();
                        request.chatId = chatId;
                        request.memberId = new TdApi.MessageSenderUser(userId);
                        TdApi.ChatMemberStatusRestricted status = new TdApi.ChatMemberStatusRestricted();
                        status.isMember = true;
                        TdApi.ChatPermissions perms = new TdApi.ChatPermissions();
                        perms.canSendBasicMessages = !muted;
                        perms.canSendAudios = media;
                        perms.canSendDocuments = media;
                        perms.canSendPhotos = media;
                        perms.canSendVideos = media;
                        perms.canSendVideoNotes = media;
                        perms.canSendVoiceNotes = media;
                        perms.canSendPolls = other;
                        perms.canSendOtherMessages = other;
                        perms.canAddLinkPreviews = preview;
                        status.permissions = perms;
                        status.restrictedUntilDate = until;
                        request.chatId = chatId;
                        request.memberId = new TdApi.MessageSenderUser(userId);
                        request.status = status;
                        telegram.perform(request);
                        return muted ? "User muted" + (until > 0 ? " until " + java.time.Instant.ofEpochSecond(until) : " permanently") : "Restrictions updated.";
                    } catch (RuntimeException e) {
                        return "Couldn't restrict: " + e.getMessage();
                    }
                });
    }

    /** Назначить/снять админа. */
    public Tool setChatAdministrator(long chatId) {
        return Tool.named("set_chat_administrator")
                .describedAs("Promote or demote a user to admin in a supergroup/channel.")
                .requiredString("user_id", "User ID")
                .optionalBoolean("demote", "Set true to remove admin rights (default false = promote)")
                .optionalBoolean("can_manage_chat", "Can manage chat")
                .optionalBoolean("can_manage_video_chats", "Can manage video chats")
                .optionalBoolean("can_delete_messages", "Can delete messages")
                .optionalBoolean("can_restrict_members", "Can restrict/ban members")
                .optionalBoolean("can_promote_members", "Can promote others")
                .optionalBoolean("can_change_info", "Can change chat info")
                .optionalBoolean("can_post_messages", "Can post messages (channels)")
                .optionalBoolean("can_edit_messages", "Can edit messages (channels)")
                .optionalBoolean("can_invite_users", "Can invite users")
                .optionalBoolean("can_post_stories", "Can post stories")
                .optionalBoolean("can_edit_stories", "Can edit stories")
                .optionalBoolean("can_delete_stories", "Can delete stories")
                .build(args -> {
                    long userId = ru.rainedev.raine.core.Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    boolean demote = args.path("demote").asBoolean(false);
                    if (demote) {
                        try {
                            TdApi.SetChatMemberStatus request = new TdApi.SetChatMemberStatus();
                            request.chatId = chatId;
                            request.memberId = new TdApi.MessageSenderUser(userId);
                            request.status = new TdApi.ChatMemberStatusMember();
                            telegram.perform(request);
                            return "Admin rights removed.";
                        } catch (RuntimeException e) {
                            return "Couldn't demote: " + e.getMessage();
                        }
                    }
                    try {
                        TdApi.ChatMemberStatusAdministrator status = new TdApi.ChatMemberStatusAdministrator();
                        status.canBeEdited = true;
                        TdApi.ChatAdministratorRights rights = new TdApi.ChatAdministratorRights(
                                args.path("can_manage_chat").asBoolean(false),
                                args.path("can_change_info").asBoolean(false),
                                args.path("can_post_messages").asBoolean(false),
                                args.path("can_edit_messages").asBoolean(false),
                                args.path("can_delete_messages").asBoolean(false),
                                args.path("can_invite_users").asBoolean(false),
                                args.path("can_restrict_members").asBoolean(false),
                                args.path("can_pin_messages").asBoolean(false),
                                args.path("can_manage_topics").asBoolean(false),
                                args.path("can_promote_members").asBoolean(false),
                                args.path("can_manage_video_chats").asBoolean(false),
                                args.path("can_post_stories").asBoolean(false),
                                args.path("can_edit_stories").asBoolean(false),
                                args.path("can_delete_stories").asBoolean(false),
                                args.path("can_manage_direct_messages").asBoolean(false),
                                args.path("can_manage_tags").asBoolean(false),
                                args.path("can_send_welcome_messages").asBoolean(false),
                                false
                        );
                        status.rights = rights;
                        TdApi.SetChatMemberStatus request = new TdApi.SetChatMemberStatus();
                        request.chatId = chatId;
                        request.memberId = new TdApi.MessageSenderUser(userId);
                        request.status = status;
                        telegram.perform(request);
                        return "User promoted to admin.";
                    } catch (RuntimeException e) {
                        return "Couldn't promote: " + e.getMessage();
                    }
                });
    }

    /** Сменить фото чата. */
    public Tool setChatPhoto(long chatId) {
        return Tool.named("set_chat_photo")
                .describedAs("Change this chat's photo. Pass filename from your gallery (use take_photo first).")
                .requiredString("photo_filename", "Photo filename from gallery")
                .build(args -> {
                    String fileName = args.path("photo_filename").asText("").strip();
                    if (fileName.isEmpty()) return "Need photo_filename.";
                    if (!isPlainFilename(fileName)) {
                        return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                    }
                    try {
                        java.nio.file.Path file = resolveMedia(fileName);
                        if (file == null) return "File not found.";
                        TdApi.InputChatPhotoStatic photo = new TdApi.InputChatPhotoStatic();
                        photo.photo = new TdApi.InputFileLocal(file.toAbsolutePath().toString());
                        TdApi.SetChatPhoto request = new TdApi.SetChatPhoto(chatId, photo);
                        telegram.perform(request);
                        return "Chat photo updated.";
                    } catch (RuntimeException e) {
                        return "Couldn't set chat photo: " + e.getMessage();
                    }
                });
    }

    /** Сменить название чата. */
    public Tool setChatTitle(long chatId) {
        return Tool.named("set_chat_title")
                .describedAs("Change this chat's title (groups/supergroups/channels).")
                .requiredString("title", "New title (max 128 chars)")
                .build(args -> {
                    String title = args.path("title").asText("").strip();
                    if (title.isEmpty()) return "Need title.";
                    if (title.length() > 128) return "Title too long (max 128 chars).";
                    try {
                        telegram.perform(new TdApi.SetChatTitle(chatId, title));
                        return "Chat title updated.";
                    } catch (RuntimeException e) {
                        return "Couldn't set title: " + e.getMessage();
                    }
                });
    }

    /** Сменить описание чата. */
    public Tool setChatDescription(long chatId) {
        return Tool.named("set_chat_description")
                .describedAs("Change this chat's description (groups/supergroups/channels).")
                .requiredString("description", "New description")
                .build(args -> {
                    String desc = args.path("description").asText("").strip();
                    try {
                        telegram.perform(new TdApi.SetChatDescription(chatId, desc));
                        return "Chat description updated.";
                    } catch (RuntimeException e) {
                        return "Couldn't set description: " + e.getMessage();
                    }
                });
    }

    /** Установить таймер автоудаления сообщений. */
    public Tool setMessageAutoDeleteTime(long chatId) {
        return Tool.named("set_message_auto_delete_time")
                .describedAs("Set auto-delete timer for messages in this chat. 0 = off, else seconds (min 86400 = 1 day).")
                .requiredInteger("seconds", "Auto-delete time in seconds (0 = disabled, min 86400)")
                .build(args -> {
                    int seconds = args.path("seconds").asInt(-1);
                    if (seconds < 0) return "Need seconds (0 = off, min 86400).";
                    if (seconds != 0 && seconds < 86400) return "Minimum is 86400 seconds (1 day).";
                    try {
                        telegram.perform(new TdApi.SetChatMessageAutoDeleteTime(chatId, seconds));
                        return seconds == 0 ? "Auto-delete disabled." : "Messages will auto-delete after " + seconds + "s.";
                    } catch (RuntimeException e) {
                        return "Couldn't set auto-delete: " + e.getMessage();
                    }
                });
    }

    /** Установить медленный режим (slow mode). */
    public Tool setSlowModeDelay(long chatId) {
        return Tool.named("set_slow_mode_delay")
                .describedAs("Set slow mode delay in seconds. Users can send only one message per delay period.")
                .requiredInteger("seconds", "Delay in seconds (0 = off)")
                .build(args -> {
                    int seconds = args.path("seconds").asInt(-1);
                    if (seconds < 0) return "Need seconds (0 = off).";
                    try {
                        telegram.perform(new TdApi.SetChatSlowModeDelay(chatId, seconds));
                        return seconds == 0 ? "Slow mode disabled." : "Slow mode: " + seconds + "s between messages.";
                    } catch (RuntimeException e) {
                        return "Couldn't set slow mode: " + e.getMessage();
                    }
                });
    }

    /** Получить закреплённые сообщения. */
    public Tool getPinnedMessages(long chatId) {
        return Tool.named("get_pinned_messages")
                .describedAs("Get all pinned messages in this chat.")
                .build(args -> {
                    try {
                        // Use SearchChatMessages with pinned filter via the public searchMessages method
                        // We need to use an empty query and the pinned filter
                        TdApi.SearchChatMessages request = new TdApi.SearchChatMessages();
                        request.chatId = chatId;
                        request.filter = new TdApi.SearchMessagesFilterPinned();
                        request.limit = 50;
                        request.query = ""; // empty query for all pinned messages
                        // Use the telegram object's ask method via reflection or use the public searchMessages
                        // The public searchMessages requires a query, but we can pass empty string
                        // Actually, let's use the telegram object's public searchMessages method
                        // It takes: chatId, query, senderId, limit, fromDaysAgo, toDaysAgo
                        // But it doesn't support filter parameter directly
                        // So we need to use the TDLib function directly
                        // The telegram object doesn't expose ask() publicly
                        // We'll use the perform method which works for Functions
                        TdApi.FoundChatMessages found = (TdApi.FoundChatMessages) telegram.read(request);
                        if (found.messages == null || found.messages.length == 0) {
                            return "No pinned messages.";
                        }
                        StringBuilder out = new StringBuilder("<pinned>\n");
                        for (TdApi.Message m : found.messages) {
                            String text = ru.rainedev.raine.phone.MessageContent.describe(m.content)
                                    .replace("\n", " ").strip();
                            if (text.length() > 120) {
                                text = text.substring(0, 120) + "…";
                            }
                            out.append("<message id=\"").append(m.id).append("\" from=\"")
                                    .append(telegram.nameOf(senderOf(m))).append("\"");
                            if (text.isEmpty()) {
                                out.append("/>\n");
                            } else {
                                out.append('>').append(text).append("</message>\n");
                            }
                        }
                        return out.append("</pinned>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't get pinned: " + e.getMessage();
                    }
                });
    }

    /** Эмодзи-статус (премиум). */
    public Tool setEmojiStatus() {
        return Tool.named("set_emoji_status")
                .describedAs("Set your emoji status (Premium) — a custom emoji shown next to your name. "
                        + "Pass a custom emoji ID. Leave the emoji empty to clear the status.")
                .requiredString("emoji", "Custom emoji ID (e.g. 1234567890), or empty to clear")
                .optionalInteger("until_date", "Unix timestamp when status expires (0 = forever)")
                .build(args -> {
                    String emoji = args.path("emoji").asText("").strip();
                    int until = args.path("until_date").asInt(0);
                    try {
                        if (emoji.isEmpty()) {
                            // пустой тип снимает статус
                            telegram.perform(new TdApi.SetEmojiStatus(new TdApi.EmojiStatus()));
                            return "Emoji status cleared.";
                        }
                        TdApi.EmojiStatusTypeCustomEmoji type = new TdApi.EmojiStatusTypeCustomEmoji();
                        type.customEmojiId = Long.parseLong(emoji);
                        TdApi.EmojiStatus status = new TdApi.EmojiStatus(type, until);
                        telegram.perform(new TdApi.SetEmojiStatus(status));
                        return "Emoji status set.";
                    } catch (NumberFormatException e) {
                        return "Invalid custom emoji ID (must be numeric).";
                    } catch (RuntimeException e) {
                        return "Couldn't set emoji status: " + e.getMessage();
                    }
                });
    }

    public Tool setEmojiStatus(long chatId) {
        return setEmojiStatus();
    }

    /** Жалоба на чат. */
    public Tool reportChat(long chatId) {
        return Tool.named("report_chat")
                .describedAs("Report this chat for spam, violence, child abuse, pornography, copyright, fake, or other.")
                .requiredString("reason", "Reason: spam, violence, child_abuse, pornography, copyright, fake, unrelated_location, personal_details, custom, etc.")
                .optionalString("message_ids", "Comma-separated message IDs to report")
                .optionalString("text", "Optional custom text for the report")
                .build(args -> {
                    String reason = args.path("reason").asText("").strip().toLowerCase();
                    String msgIds = args.path("message_ids").asText("").strip();
                    String text = args.path("text").asText("").strip();
                    if (reason.isEmpty()) return "Need reason.";
                    try {
                        long[] ids = msgIds.isEmpty() ? new long[0] :
                                java.util.Arrays.stream(msgIds.split(",")).mapToLong(Long::parseLong).toArray();
                        // Telegram сам сообщает, какой option_id и нужен ли текст:
                        // выдуманные байты он не принимает
                        TdApi.ReportChatResult result = telegram.perform(
                                new TdApi.ReportChat(chatId, new byte[0], ids, ""));
                        for (int step = 0; step < 3 && result != null; step++) {
                            if (result instanceof TdApi.ReportChatResultOptionRequired required) {
                                TdApi.ReportOption chosen = pickReportOption(required.options, reason);
                                if (chosen == null) {
                                    return "Telegram didn't offer a matching report reason.";
                                }
                                result = telegram.perform(new TdApi.ReportChat(chatId, chosen.id, ids, text));
                            } else if (result instanceof TdApi.ReportChatResultTextRequired textRequired) {
                                String explanation = text.isEmpty() ? reason.replace('_', ' ') : text;
                                result = telegram.perform(new TdApi.ReportChat(
                                        chatId, textRequired.optionId, ids, explanation));
                            } else {
                                break;
                            }
                        }
                        if (result instanceof TdApi.ReportChatResultOk) {
                            return "Chat reported for " + reason + ".";
                        }
                        return "Telegram did not confirm the report; no success can be assumed.";
                    } catch (RuntimeException e) {
                        return "Couldn't report: " + e.getMessage();
                    }
                });
    }

    /** Не подменяем выбранную причину первым попавшимся вариантом. */
    static TdApi.ReportOption pickReportOption(TdApi.ReportOption[] options, String reason) {
        if (options == null || options.length == 0) {
            return null;
        }
        String needle = reason.replace('_', ' ').toLowerCase();
        for (TdApi.ReportOption option : options) {
            if (option != null && option.text != null
                    && option.text.toLowerCase().contains(needle)) {
                return option;
            }
        }
        return null;
    }

    /** Перевод сообщения. */
    public Tool translateMessage(long chatId) {
        return Tool.named("translate_message")
                .describedAs("Translate a message to your language. Pass message_id.")
                .requiredInteger("message_id", "Message ID to translate")
                .optionalString("target_language", "Target language code (e.g. 'en', 'ru', 'es')")
                .build(args -> {
                    long messageId = ru.rainedev.raine.core.Numbers.longAt(args, "message_id", 0);
                    if (messageId == 0) return "Need message_id.";
                    String lang = args.path("target_language").asText("").strip();
                    try {
                        TdApi.TranslateMessageText request = new TdApi.TranslateMessageText(chatId, messageId, lang, "");
                        TdApi.FormattedText result = (TdApi.FormattedText) telegram.read(request);
                        return "Translation: " + result.text;
                    } catch (RuntimeException e) {
                        return "Couldn't translate: " + e.getMessage();
                    }
                });
    }

    /** Управление приватностью историй. */
    public Tool setStoryPrivacy() {
        return setStoryPrivacy(0);
    }

    public Tool setStoryPrivacy(long chatId) {
        return Tool.named("set_story_privacy")
                .describedAs("Set who can see your stories: everyone, contacts, close_friends, or custom list. Use when posting a new story with #post_story tool, or to change privacy of existing story.")
                .requiredString("privacy", "Privacy: everyone, contacts, close_friends, custom")
                .optionalString("custom_user_ids", "Comma-separated user IDs for custom list")
                .optionalString("story_id", "Story ID to modify (optional - if not provided, returns privacy settings for use with #post_story)")
                .build(args -> {
                    String privacy = args.path("privacy").asText("").strip().toLowerCase();
                    String custom = args.path("custom_user_ids").asText("").strip();
                    long storyId = ru.rainedev.raine.core.Numbers.longAt(args, "story_id", 0);
                    if (privacy.isEmpty()) return "Need privacy (everyone, contacts, close_friends, custom).";
                    try {
                        TdApi.StoryPrivacySettings settings;
                        switch (privacy) {
                            case "everyone":
                                settings = new TdApi.StoryPrivacySettingsEveryone(new long[0]);
                                break;
                            case "contacts":
                                settings = new TdApi.StoryPrivacySettingsContacts();
                                break;
                            case "close_friends":
                                settings = new TdApi.StoryPrivacySettingsCloseFriends();
                                break;
                            case "custom":
                                if (!custom.isEmpty()) {
                                    String[] ids = custom.split(",");
                                    long[] userIds = new long[ids.length];
                                    for (int i = 0; i < ids.length; i++) {
                                        userIds[i] = Long.parseLong(ids[i].strip());
                                    }
                                    settings = new TdApi.StoryPrivacySettingsSelectedUsers(userIds);
                                } else {
                                    settings = new TdApi.StoryPrivacySettingsSelectedUsers(new long[0]);
                                }
                                break;
                            default:
                                return "Unknown privacy: " + privacy;
                        }
                        if (storyId == 0) {
                            // запоминаем для следующих историй, иначе выбор
                            // нигде не сохранялся и всегда стоял «все»
                            telegram.storyPrivacy(settings);
                            return "Story privacy set to " + privacy + " for your next stories.";
                        } else {
                            TdApi.SetStoryPrivacySettings request = new TdApi.SetStoryPrivacySettings((int) storyId, settings);
                            telegram.perform(request);
                            return "Story privacy updated.";
                        }
                    } catch (RuntimeException e) {
                        return "Couldn't set story privacy: " + e.getMessage();
                    }
                });
    }

    /**
     * Пытается определить длительность аудиофайла (в секундах) через ffprobe
     * или метаданные. Возвращает 0 если не удалось.
     */
    private int probeAudioDuration(java.nio.file.Path file) {
        try {
            java.lang.ProcessBuilder pb = new java.lang.ProcessBuilder(
                    "ffprobe", "-v", "error", "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1", file.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            java.lang.Process proc = pb.start();
            // Вывод читаем в отдельном потоке и ждём процесс с таймаутом.
            // Если читать здесь построчно, зависший ffprobe (битый файл) не
            // отдаст ни строки, и мы не дойдём даже до проверки времени.
            java.util.concurrent.atomic.AtomicReference<String> firstLine =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Thread.ofVirtual().start(() -> {
                try (java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(proc.getInputStream()))) {
                    String line = r.readLine();
                    if (line != null && !line.isBlank()) {
                        firstLine.set(line);
                    }
                    // дочитываем остаток, чтобы процесс не застрял на буфере
                    r.transferTo(java.io.Writer.nullWriter());
                } catch (Exception ignored) {
                    // процесс закрылся или убит
                }
            });
            if (!proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return 0;
            }
            String line = firstLine.get();
            if (line != null) {
                return (int) Math.round(Double.parseDouble(line.trim()));
            }
        } catch (Exception ignored) {
            // ffprobe not available or failed
        }
        return 0;
    }

    /** Установить свой @username. */
    public Tool setMyUsername() {
        return Tool.named("set_my_username")
                .describedAs("Set or change your Telegram username (@your_username). Pass empty string to remove it.")
                .optionalString("username", "New username (letters, digits, underscore, 5+ characters) or empty to remove")
                .build(args -> {
                    String username = args.path("username").asText("").strip().replaceFirst("^@", "");
                    try {
                        telegram.perform(new TdApi.SetUsername(username));
                        return username.isEmpty() ? "Username removed." : "Username updated to @" + username;
                    } catch (RuntimeException e) {
                        return "Couldn't set username: " + e.getMessage();
                    }
                });
    }

    /** Заглушить (mute) или включить уведомления чата. */
    public Tool muteChat(long chatId) {
        return Tool.named("mute_chat")
                .describedAs("Mute or unmute notifications for this chat. Pass minutes (e.g. 60 for 1h, 1440 for 1 day, 0 to unmute, -1 for forever).")
                .requiredInteger("minutes", "How long to mute in minutes: 0 = unmute, -1 = forever, >0 = duration in minutes")
                .build(args -> {
                    int minutes = args.path("minutes").asInt(0);
                    try {
                        TdApi.ChatNotificationSettings settings = new TdApi.ChatNotificationSettings();
                        if (minutes == 0) {
                            settings.useDefaultMuteFor = false;
                            settings.muteFor = 0;
                        } else if (minutes < 0) {
                            settings.useDefaultMuteFor = false;
                            settings.muteFor = Integer.MAX_VALUE;
                        } else {
                            settings.useDefaultMuteFor = false;
                            settings.muteFor = minutes * 60;
                        }
                        telegram.perform(new TdApi.SetChatNotificationSettings(chatId, settings));
                        return minutes == 0 ? "Chat unmuted." : "Chat muted for " + (minutes < 0 ? "forever" : minutes + " min.");
                    } catch (RuntimeException e) {
                        return "Couldn't change notification settings: " + e.getMessage();
                    }
                });
    }

    /** Архивировать чат или вернуть из архива. */
    public Tool archiveChat(long chatId) {
        return Tool.named("archive_chat")
                .describedAs("Move chat to Archive folder or bring it back to Main chat list.")
                .optionalBoolean("archive", "true to move to Archive (default), false to return to Main list")
                .build(args -> {
                    boolean archive = args.path("archive").asBoolean(true);
                    try {
                        TdApi.ChatList target = archive ? new TdApi.ChatListArchive() : new TdApi.ChatListMain();
                        telegram.perform(new TdApi.AddChatToList(chatId, target));
                        return archive ? "Chat moved to archive." : "Chat moved to main list.";
                    } catch (RuntimeException e) {
                        return "Couldn't move chat: " + e.getMessage();
                    }
                });
    }

    /**
     * Создать группу и сразу позвать в неё друзей. Список user_id берётся из
     * #get_contacts или #chat_members. Если друзей пока нет — создаётся
     * супергруппа, куда их можно добавить позже через #add_chat_member.
     */
    public Tool createGroup() {
        return Tool.named("create_group")
                .describedAs("Create a new group chat and optionally add people to it. Pass their "
                        + "user_ids (comma-separated) from #get_contacts or #chat_members. Returns the "
                        + "new chat_id, so you can open it and keep talking there.")
                .requiredString("title", "Group title")
                .optionalString("user_ids", "Comma-separated user IDs to add as members")
                .build(args -> {
                    String title = args.path("title").asText("").strip();
                    if (title.isEmpty()) return "Title is required.";
                    long[] userIds = parseUserIds(args.path("user_ids").asText(""));
                    long chatId = 0;
                    int added = 0;
                    if (userIds.length > 0) {
                        try {
                            // базовая группа создаётся сразу вместе с участниками
                            TdApi.CreatedBasicGroupChat created =
                                    telegram.perform(new TdApi.CreateNewBasicGroupChat(userIds, title, 0));
                            chatId = created == null ? 0 : created.chatId;
                            added = chatId == 0 ? 0 : userIds.length;
                        } catch (RuntimeException e) {
                            // кого-то нельзя добавить — не срываем создание группы,
                            // а делаем супергруппу и зовём по одному
                            log.info("Базовая группа не создалась ({}), делаю супергруппу", e.getMessage());
                        }
                    }
                    try {
                        if (chatId == 0) {
                            // без участников или после неудачи — супергруппа
                            TdApi.Chat created = telegram.perform(new TdApi.CreateNewSupergroupChat(
                                    title, false, false, "", null, 0, false));
                            chatId = created == null ? 0 : created.id;
                            added = 0;
                            for (long userId : userIds) {
                                try {
                                    telegram.perform(new TdApi.AddChatMember(chatId, userId, 50));
                                    added++;
                                } catch (RuntimeException ignored) {
                                    // этого добавить не вышло — остальных всё равно зовём
                                }
                            }
                        }
                        if (chatId == 0) {
                            return "The group was created but Telegram didn't return its id — check "
                                    + "#get_telegram_chats.";
                        }
                        StringBuilder out = new StringBuilder("Group \"").append(title)
                                .append("\" created, chat_id=").append(chatId).append('.');
                        if (userIds.length > 0) {
                            out.append(" Added ").append(added).append(" of ")
                                    .append(userIds.length).append(" member(s).");
                        } else {
                            out.append(" No members yet — add them with #add_chat_member after opening it.");
                        }
                        return out.toString();
                    } catch (RuntimeException e) {
                        return "Couldn't create group: " + e.getMessage();
                    }
                });
    }

    /** Разбирает список user_id, который модель может прислать как угодно. */
    private static long[] parseUserIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return new long[0];
        }
        java.util.List<Long> ids = new java.util.ArrayList<>();
        for (String part : raw.split("[,\\s]+")) {
            try {
                long id = Long.parseLong(part.strip());
                if (id != 0) ids.add(id);
            } catch (NumberFormatException ignored) {
                // мусор пропускаем
            }
        }
        return ids.stream().mapToLong(Long::longValue).toArray();
    }

    /** Создать канал или супергруппу, при желании сразу с участниками. */
    public Tool createChannel() {
        return Tool.named("create_channel")
                .describedAs("Create a new broadcast channel, or a supergroup (is_megagroup=true). "
                        + "You can pass user_ids to add people right away. Returns the new chat_id.")
                .requiredString("title", "Channel title")
                .optionalString("description", "Channel description")
                .optionalBoolean("is_megagroup", "false for broadcast channel (default), true for supergroup")
                .optionalString("user_ids", "Comma-separated user IDs to add as members")
                .build(args -> {
                    String title = args.path("title").asText("").strip();
                    if (title.isEmpty()) return "Title is required.";
                    String description = args.path("description").asText("").strip();
                    boolean isMegagroup = args.path("is_megagroup").asBoolean(false);
                    long[] userIds = parseUserIds(args.path("user_ids").asText(""));
                    try {
                        TdApi.Chat created = telegram.perform(new TdApi.CreateNewSupergroupChat(
                                title, false, !isMegagroup, description, null, 0, false));
                        if (created == null) {
                            return "Created, but Telegram didn't return the id — check #get_telegram_chats.";
                        }
                        int added = 0;
                        for (long userId : userIds) {
                            try {
                                telegram.perform(new TdApi.AddChatMember(created.id, userId, 50));
                                added++;
                            } catch (RuntimeException ignored) {
                                // кого-то добавить не вышло — остальных всё равно зовём
                            }
                        }
                        return "Created \"" + title + "\", chat_id=" + created.id
                                + (userIds.length > 0 ? ", added " + added + " of " + userIds.length + " member(s)." : ".");
                    } catch (RuntimeException e) {
                        return "Couldn't create channel: " + e.getMessage();
                    }
                });
    }

    /** Закрепить или открепить чат в списке чатов (Pin/Unpin chat in folder). */
    public Tool toggleChatPinned(long chatId) {
        return Tool.named("toggle_chat_pinned")
                .describedAs("Pin or unpin this chat at the top of your chat list.")
                .optionalBoolean("pinned", "true to pin at top (default), false to unpin")
                .build(args -> {
                    boolean pinned = args.path("pinned").asBoolean(true);
                    try {
                        telegram.perform(new TdApi.ToggleChatIsPinned(new TdApi.ChatListMain(), chatId, pinned));
                        return pinned ? "Chat pinned to top." : "Chat unpinned.";
                    } catch (RuntimeException e) {
                        return "Couldn't pin/unpin chat: " + e.getMessage();
                    }
                });
    }

    /** Добавить участников в чат. */
    public Tool addChatMember(long chatId) {
        return Tool.named("add_chat_member")
                .describedAs("Add people to this group by their user_id. Pass one id or several "
                        + "comma-separated ids from #get_contacts or #chat_members.")
                .requiredString("user_id", "User ID, or several comma-separated IDs")
                .build(args -> {
                    long[] userIds = parseUserIds(args.path("user_id").asText(""));
                    if (userIds.length == 0) return "Need at least one user_id.";
                    int added = 0;
                    java.util.List<String> failed = new java.util.ArrayList<>();
                    for (long userId : userIds) {
                        try {
                            telegram.perform(new TdApi.AddChatMember(chatId, userId, 50));
                            added++;
                        } catch (RuntimeException e) {
                            failed.add(userId + " (" + e.getMessage() + ")");
                        }
                    }
                    if (added == 0) {
                        return "Couldn't add anyone: " + String.join("; ", failed);
                    }
                    return "Added " + added + (failed.isEmpty() ? "." : "; failed: " + String.join("; ", failed));
                });
    }

    /** Отправить любой файл как документ — PDF, архив, текст, что угодно. */
    /**
     * Сохранить вложение из сообщения в галерею. Без этого полученное фото,
     * видео или файл видно только «глазами»: переслать, сохранить в мемы или
     * отправить другому человеку нечего — файла на диске нет.
     */
    public Tool saveMedia(long chatId) {
        return Tool.named("save_media")
                .describedAs("Save a photo, video, voice note, audio or document from a message to "
                        + "your gallery, so you can send it later. Returns the filename to use with "
                        + "send_telegram_message / send_document.")
                .requiredInteger("message_id", "Id of the message that has the attachment")
                .build(args -> {
                    long messageId = Numbers.longAt(args, "message_id", 0);
                    TdApi.Message message = telegram.message(chatId, messageId).orElse(null);
                    if (message == null) {
                        return "There is no message with id " + messageId + " in this chat.";
                    }
                    TdApi.File file = attachmentOf(message.content);
                    if (file == null) {
                        return "That message has no attachment to save.";
                    }
                    java.util.Optional<java.nio.file.Path> downloaded = telegram.download(file.id);
                    if (downloaded.isEmpty()) {
                        return "Couldn't download it — Telegram didn't give the file.";
                    }
                    try {
                        java.nio.file.Files.createDirectories(gallery);
                        String base = downloaded.get().getFileName().toString();
                        String name = "saved_" + messageId + "_" + base.replaceAll("[^A-Za-z0-9._-]", "_");
                        java.nio.file.Path target = gallery.resolve(name);
                        int counter = 1;
                        while (java.nio.file.Files.exists(target)) {
                            target = gallery.resolve("saved_" + messageId + "_" + (counter++) + "_" + base);
                        }
                        java.nio.file.Files.copy(downloaded.get(), target);
                        return "Saved as " + target.getFileName() + ". Send it with #send_telegram_message "
                                + "using the filename, or keep it for later.";
                    } catch (java.io.IOException e) {
                        return "Couldn't save the file: " + e.getMessage();
                    }
                });
    }

    /** Файл вложения сообщения, если он там есть. */
    private static TdApi.File attachmentOf(TdApi.MessageContent content) {
        if (content instanceof TdApi.MessagePhoto photo && photo.photo != null
                && photo.photo.sizes != null && photo.photo.sizes.length > 0) {
            return photo.photo.sizes[photo.photo.sizes.length - 1].photo;
        }
        if (content instanceof TdApi.MessageVideo video && video.video != null) {
            return video.video.video;
        }
        if (content instanceof TdApi.MessageVideoNote note && note.videoNote != null) {
            return note.videoNote.video;
        }
        if (content instanceof TdApi.MessageAnimation animation && animation.animation != null) {
            return animation.animation.animation;
        }
        if (content instanceof TdApi.MessageAudio audio && audio.audio != null) {
            return audio.audio.audio;
        }
        if (content instanceof TdApi.MessageVoiceNote voice && voice.voiceNote != null) {
            return voice.voiceNote.voice;
        }
        if (content instanceof TdApi.MessageDocument document && document.document != null) {
            return document.document.document;
        }
        if (content instanceof TdApi.MessageSticker sticker && sticker.sticker != null) {
            return sticker.sticker.sticker;
        }
        return null;
    }

    public Tool sendDocument(long chatId) {
        return Tool.named("send_document")
                .describedAs("Send any file as a document: a PDF, an archive, a text file, a clip you "
                        + "downloaded. The text becomes its caption.")
                .requiredString("filename", "File name from your gallery or downloads")
                .optionalString("text", "Optional caption")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String fileName = args.path("filename").asText("").strip();
                    if (fileName.isEmpty()) return "Need a filename.";
                    if (!isPlainFilename(fileName)) {
                        return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                    }
                    java.nio.file.Path file = resolveMedia(fileName);
                    if (file == null) return "There is no such file.";
                    String text = args.path("text").asText("").strip();
                    try {
                        TdApi.InputDocument document = new TdApi.InputDocument(
                                new TdApi.InputFileLocal(file.toAbsolutePath().toString()), null, false);
                        TdApi.InputMessageDocument content = new TdApi.InputMessageDocument(
                                 document, telegram.formattedText(text));
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "File sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send the file: " + e.getMessage();
                    }
                });
    }

    /** Отправить аудиофайл как музыку. */
    public Tool sendAudio(long chatId) {
        return Tool.named("send_audio")
                .describedAs("Send an audio file as music — a song, a recording, a voice memo saved as a file. "
                        + "The text becomes its caption.")
                .requiredString("filename", "Audio file name from your gallery or downloads")
                .optionalString("text", "Optional caption")
                .optionalString("title", "Optional track title")
                .optionalString("performer", "Optional artist")
                .optionalInteger("duration", "Duration in seconds (0 if unknown)")
                .optionalString("reply_to_message_id", "Optional reply target")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    String fileName = args.path("filename").asText("").strip();
                    if (fileName.isEmpty()) return "Need a filename.";
                    if (!isPlainFilename(fileName)) {
                        return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                    }
                    java.nio.file.Path file = resolveMedia(fileName);
                    if (file == null) return "There is no such file.";
                    String text = args.path("text").asText("").strip();
                    String title = args.path("title").asText("").strip();
                    String performer = args.path("performer").asText("").strip();
                    int duration = args.path("duration").asInt(0);
                    try {
                        TdApi.InputAudio audio = new TdApi.InputAudio(
                                new TdApi.InputFileLocal(file.toAbsolutePath().toString()),
                                null, duration, title, performer);
                        TdApi.InputMessageAudio content = new TdApi.InputMessageAudio(
                                 audio, telegram.formattedText(text));
                        TdApi.SendMessage request = new TdApi.SendMessage();
                        request.chatId = chatId;
                        request.inputMessageContent = content;
                         applyTarget(request, args);
                        telegram.perform(request);
                        return "Audio sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send the audio: " + e.getMessage();
                    }
                });
    }

    /** Очистить историю чата — у себя или у обоих. */
    public Tool clearHistory(long chatId) {
        return Tool.named("clear_history")
                .describedAs("Delete this chat's history. By default it's removed only on your side; "
                        + "for_both=true deletes it for the other person too (only where Telegram allows it). "
                        + "This is irreversible.")
                .optionalBoolean("for_both", "true to delete for both sides (default false — only for you)")
                .optionalBoolean("remove_from_list", "true to also remove the chat from your list (default false)")
                .build(args -> {
                    boolean forBoth = args.path("for_both").asBoolean(false);
                    boolean removeFromList = args.path("remove_from_list").asBoolean(false);
                    try {
                        telegram.perform(new TdApi.DeleteChatHistory(chatId, removeFromList, forBoth));
                        return forBoth ? "Chat history deleted for both sides." : "Chat history cleared on your side.";
                    } catch (RuntimeException e) {
                        return "Couldn't clear the history: " + e.getMessage();
                    }
                });
    }

    /** Разблокировать человека. */
    public Tool unblockUser(long chatId) {
        return Tool.named("unblock_user")
                .describedAs("Unblock this person so they can write to you again.")
                .build(args -> {
                    long userId = privateUserId(chatId);
                    if (userId == 0) return "This only works in a private chat.";
                    try {
                        telegram.perform(new TdApi.SetMessageSenderBlockList(
                                new TdApi.MessageSenderUser(userId), null));
                        return "Unblocked.";
                    } catch (RuntimeException e) {
                        return "Couldn't unblock: " + e.getMessage();
                    }
                });
    }

    /** Полная карточка человека: имя, @username, bio, общие группы. */
    public Tool userInfo(long chatId) {
        return Tool.named("user_info")
                .describedAs("Look at this person's profile: name, @username, bio, and what you share. "
                        + "Use it to remember who they are or before starting a conversation.")
                .build(args -> {
                    long userId = privateUserId(chatId);
                    if (userId == 0) return "This only works in a private chat.";
                    try {
                        TdApi.User user = telegram.read(new TdApi.GetUser(userId));
                        TdApi.UserFullInfo full = telegram.read(new TdApi.GetUserFullInfo(userId));
                        StringBuilder out = new StringBuilder("<user id=\"").append(user.id).append("\">\n");
                        String name = (user.firstName + " " + user.lastName).strip();
                        out.append("name: ").append(name.isEmpty() ? "(hidden)" : name).append('\n');
                        String username = user.usernames == null || user.usernames.activeUsernames == null
                                ? "" : String.join(", ", user.usernames.activeUsernames);
                        if (!username.isEmpty()) out.append("username: @").append(username).append('\n');
                        if (full.bio != null && !full.bio.text.isBlank()) {
                            out.append("bio: ").append(full.bio.text.strip()).append('\n');
                        }
                        out.append("contact: ").append(user.isContact ? "yes" : "no").append('\n');
                        if (full.groupInCommonCount > 0) {
                            out.append("groups_in_common: ").append(full.groupInCommonCount).append('\n');
                        }
                        return out.append("</user>\n").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read the profile: " + e.getMessage();
                    }
                });
    }

    /** Список участников группы или канала. */
    public Tool chatMembers(long chatId) {
        return Tool.named("chat_members")
                .describedAs("See who is in this group or channel: members and admins. Use it to know "
                        + "who you're talking to.")
                .optionalString("query", "Optional name to filter by")
                .optionalInteger("limit", "How many to show (default 50)")
                .build(args -> {
                    String query = args.path("query").asText("").strip();
                    int limit = Math.clamp(args.path("limit").asInt(50), 1, 200);
                    try {
                        TdApi.ChatMembers members = telegram.read(
                                new TdApi.SearchChatMembers(chatId, query, limit,
                                        new TdApi.ChatMembersFilterMembers()));
                        if (members.members == null || members.members.length == 0) {
                            return "No members found.";
                        }
                        StringBuilder out = new StringBuilder("<members total=\"")
                                .append(members.totalCount).append("\">\n");
                        for (TdApi.ChatMember member : members.members) {
                            long id = member.memberId instanceof TdApi.MessageSenderUser u ? u.userId : 0;
                            if (id == 0) continue;
                            out.append("<member user_id=\"").append(id).append("\" name=\"")
                                    .append(telegram.nameOf(id)).append("\"");
                            if (member.status instanceof TdApi.ChatMemberStatusAdministrator) {
                                out.append(" admin=\"true\"");
                            } else if (member.status instanceof TdApi.ChatMemberStatusCreator) {
                                out.append(" owner=\"true\"");
                            }
                            out.append("/>\n");
                        }
                        return out.append("</members>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't list members: " + e.getMessage();
                    }
                });
    }

    /** Поставить реакцию на чужую историю. */
    public Tool reactToStory() {
        return Tool.named("react_to_story")
                .describedAs("React to a story from #story_list. With Premium, choose an exact custom:<id> "
                        + "from #premium_emojis if it fits; without Premium, choose a regular emoji.")
                .requiredInteger("chat_id", "chat_id of the story author (from #story_list)")
                .requiredInteger("story_id", "story_id from #story_list")
                .requiredString("emoji", "Emoji, or 'custom:<id>' for a premium reaction")
                .build(args -> {
                    long chatId = Numbers.longAt(args, "chat_id", 0);
                    int storyId = args.path("story_id").asInt(0);
                    String emoji = args.path("emoji").asText("").strip();
                    if (chatId == 0 || storyId == 0 || emoji.isEmpty()) {
                        return "Provide chat_id, story_id and emoji.";
                    }
                    try {
                        TdApi.ReactionType type;
                        boolean premium = telegram.premiumStatus();
                        if (emoji.startsWith("custom:")) {
                            if (!premium) return "Custom story reactions require Telegram Premium.";
                            long id = ru.rainedev.raine.telegram.CustomEmoji.id(emoji.substring(7));
                            if (!telegram.knownCustomEmoji(id)) return "Unknown custom emoji. Use #premium_emojis.";
                            type = new TdApi.ReactionTypeCustomEmoji(id);
                        } else {
                            if (premium) return "Choose an exact custom:<id> from #premium_emojis, or skip.";
                            type = new TdApi.ReactionTypeEmoji(emoji);
                        }
                        telegram.perform(new TdApi.SetStoryReaction(chatId, storyId, type, true));
                        return "Reaction sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't react to the story: " + e.getMessage();
                    }
                });
    }

    /** Пометить чат непрочитанным — как человек, который отложил ответ. */
    public Tool markUnread(long chatId) {
        return Tool.named("mark_unread")
                .describedAs("Mark this chat as unread so it stays on your screen as something to come "
                        + "back to. Unlike #leave_on_read this doesn't write a reminder for you.")
                .build(args -> {
                    try {
                        telegram.perform(new TdApi.ToggleChatIsMarkedAsUnread(chatId, true));
                        return "Marked as unread.";
                    } catch (RuntimeException e) {
                        return "Couldn't mark it unread: " + e.getMessage();
                    }
                });
    }

    /** Разрешить или запретить участникам писать (для групп и каналов). */
    public Tool setChatPermissions(long chatId) {
        return Tool.named("set_chat_permissions")
                .describedAs("Set the default permissions for members of this group or channel. "
                        + "read_only=true makes it so only admins can post; false lets everyone post "
                        + "text, media, polls and react. Requires admin rights.")
                .requiredBoolean("read_only", "true = only admins post, false = everyone can post")
                .build(args -> {
                    boolean readOnly = args.path("read_only").asBoolean(true);
                    try {
                        TdApi.ChatPermissions permissions = new TdApi.ChatPermissions();
                        boolean can = !readOnly;
                        permissions.canSendBasicMessages = can;
                        permissions.canSendAudios = can;
                        permissions.canSendDocuments = can;
                        permissions.canSendPhotos = can;
                        permissions.canSendVideos = can;
                        permissions.canSendVideoNotes = can;
                        permissions.canSendVoiceNotes = can;
                        permissions.canSendPolls = can;
                        permissions.canSendOtherMessages = can;
                        permissions.canAddLinkPreviews = can;
                        permissions.canReactToMessages = can;
                        permissions.canInviteUsers = can;
                        telegram.perform(new TdApi.SetChatPermissions(chatId, permissions));
                        return readOnly ? "Members can no longer post." : "Members can post again.";
                    } catch (RuntimeException e) {
                        return "Couldn't change permissions: " + e.getMessage();
                    }
                });
    }

    /** Где ещё открыт её аккаунт — как раздел «Устройства» в клиенте. */
    public Tool activeSessions() {
        return Tool.named("active_sessions")
                .describedAs("See where your Telegram account is currently logged in: devices, apps, "
                        + "locations and when each was last active.")
                .build(args -> {
                    try {
                        TdApi.Sessions sessions = telegram.read(new TdApi.GetActiveSessions());
                        if (sessions.sessions == null || sessions.sessions.length == 0) {
                            return "No active sessions.";
                        }
                        StringBuilder out = new StringBuilder("<sessions>\n");
                        for (TdApi.Session session : sessions.sessions) {
                            out.append("<session id=\"").append(session.id).append("\"")
                                    .append(session.isCurrent ? " current=\"true\"" : "")
                                    .append(" app=\"").append(session.applicationName).append(' ')
                                    .append(session.applicationVersion).append("\" device=\"")
                                    .append(session.deviceModel).append("\" platform=\"")
                                    .append(session.platform).append("\" location=\"")
                                    .append(session.location).append("\" last_active=\"")
                                    .append(ru.rainedev.raine.phone.TimeAgo.of(session.lastActiveDate))
                                    .append("\"/>\n");
                        }
                        return out.append("</sessions>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read sessions: " + e.getMessage();
                    }
                });
    }

    /** Выйти на всех остальных устройствах, оставив этот запуск. */
    public Tool terminateOtherSessions() {
        return Tool.named("terminate_other_sessions")
                .describedAs("Log out everywhere except here. Use it if you think someone else got into "
                        + "your account. This does not delete the account.")
                .build(args -> {
                    try {
                        telegram.perform(new TdApi.TerminateAllOtherSessions());
                        return "Logged out on all other devices.";
                    } catch (RuntimeException e) {
                        return "Couldn't log out other sessions: " + e.getMessage();
                    }
                });
    }

    /** Выйти на конкретном устройстве. */
    public Tool terminateSession() {
        return Tool.named("terminate_session")
                .describedAs("Log out one specific session by its id (see #active_sessions). "
                        + "The current session can't be closed this way.")
                .requiredInteger("session_id", "Session id from #active_sessions")
                .build(args -> {
                    long sessionId = Numbers.longAt(args, "session_id", 0);
                    if (sessionId == 0) return "Need session_id.";
                    try {
                        telegram.perform(new TdApi.TerminateSession(sessionId));
                        return "Session closed.";
                    } catch (RuntimeException e) {
                        return "Couldn't close the session: " + e.getMessage();
                    }
                });
    }

    /** Удалить свою историю. */
    public Tool deleteStory() {
        return Tool.named("delete_story")
                .describedAs("Delete one of your own stories by its id. Use it if a story turned out wrong "
                        + "or you just don't want it up anymore.")
                .requiredInteger("story_id", "Id of the story to delete")
                .build(args -> {
                    int storyId = args.path("story_id").asInt(0);
                    if (storyId <= 0) return "Need story_id.";
                    try {
                        telegram.perform(new TdApi.DeleteStory(telegram.myId(), storyId));
                        return "Story deleted.";
                    } catch (RuntimeException e) {
                        return "Couldn't delete the story: " + e.getMessage();
                    }
                });
    }

    /** Создать тему в форуме. */
    public Tool createForumTopic(long chatId) {
        return Tool.named("create_forum_topic")
                .describedAs("Create a new topic in a forum group.")
                .requiredString("name", "Topic name")
                .build(args -> {
                    String name = args.path("name").asText("").strip();
                    if (name.isEmpty()) return "Need a topic name.";
                    try {
                        TdApi.ForumTopicInfo info = telegram.perform(
                                new TdApi.CreateForumTopic(chatId, name, false, null));
                        return "Topic created: " + info.name + " (id " + info.forumTopicId + ").";
                    } catch (RuntimeException e) {
                        return "Couldn't create the topic: " + e.getMessage();
                    }
                });
    }

    /** Убрать стикерпак из установленных. */
    public Tool uninstallStickerSet() {
        return Tool.named("uninstall_sticker_set")
                .describedAs("Remove a sticker pack from your installed packs. Pass its name or link.")
                .requiredString("name", "Sticker pack name or link")
                .build(args -> {
                    String name = args.path("name").asText("").strip();
                    if (name.isEmpty()) return "Need a pack name.";
                    java.util.Optional<TdApi.StickerSet> set = telegram.stickerSet(name);
                    if (set.isEmpty()) return "I don't know that pack.";
                    try {
                        telegram.perform(new TdApi.ChangeStickerSet(set.get().id, false, false));
                        return "Pack removed.";
                    } catch (RuntimeException e) {
                        return "Couldn't remove the pack: " + e.getMessage();
                    }
                });
    }

    /** Защищённый контент в чате. */
    public Tool toggleProtectedContent(long chatId) {
        return Tool.named("toggle_protected_content")
                .describedAs("Turn content protection on or off in this chat: when on, members can't "
                        + "forward, save or screenshot messages.")
                .requiredBoolean("enabled", "true to enable protection, false to disable")
                .build(args -> {
                    boolean enabled = args.path("enabled").asBoolean(false);
                    try {
                        telegram.perform(new TdApi.ToggleChatHasProtectedContent(chatId, enabled));
                        return enabled ? "Protection enabled." : "Protection disabled.";
                    } catch (RuntimeException e) {
                        return "Couldn't change protection: " + e.getMessage();
                    }
                });
    }

    /** Журнал событий чата. */
    public Tool chatEventLog(long chatId) {
        return Tool.named("chat_event_log")
                .describedAs("Read this chat's recent event log: who joined or left, who was promoted or "
                        + "restricted, title changes and so on. Use it to understand what happened here.")
                .optionalInteger("limit", "How many events to show (default 30)")
                .build(args -> {
                    int limit = Math.clamp(args.path("limit").asInt(30), 1, 100);
                    try {
                        TdApi.ChatEvents events = telegram.read(new TdApi.GetChatEventLog(
                                chatId, "", 0, limit, null, new long[0]));
                        if (events.events == null || events.events.length == 0) {
                            return "No recent events.";
                        }
                        StringBuilder out = new StringBuilder("<events>\n");
                        for (TdApi.ChatEvent event : events.events) {
                            long actor = event.memberId instanceof TdApi.MessageSenderUser u ? u.userId : 0;
                            out.append("<event at=\"").append(ru.rainedev.raine.phone.TimeAgo.of(event.date))
                                    .append("\" who=\"").append(actor == 0 ? "system" : telegram.nameOf(actor))
                                    .append("\" action=\"")
                                    .append(event.action == null ? "unknown"
                                            : event.action.getClass().getSimpleName())
                                    .append("\"/>\n");
                        }
                        return out.append("</events>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read the event log: " + e.getMessage();
                    }
                });
    }

    /** id человека из личного чата. */
    private static long privateUserId(TdApi.Chat chat) {
        return chat.type instanceof TdApi.ChatTypePrivate priv ? priv.userId : 0;
    }

    private long privateUserId(long chatId) {
        try {
            return privateUserId(telegram.chat(chatId));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Несколько фото и/или видео одной связкой — как альбом в галерее телефона. */
    public Tool sendAlbum(long chatId) {
        return Tool.named("send_album")
                .describedAs("Send several photos and/or videos at once as one album — the way people "
                         + "share a bunch of pictures from a day out. Choose 2 to 10 files in the order you want; "
                        + "the text becomes the album caption.")
                .requiredStringArray("filenames", "File names from your gallery or downloads, as a JSON array")
                .optionalString("text", "Optional caption for the album")
                .optionalString("reply_to_message_id", "Optional message to reply to")
                .optionalInteger("topic_id", "Optional. Forum topic id")
                .build(args -> {
                    var filenames = args.path("filenames");
                    if (!filenames.isArray() || filenames.size() < 2 || filenames.size() > 10) {
                        return "An album needs 2 to 10 filenames.";
                    }
                    java.util.List<TdApi.InputMessageContent> items = new java.util.ArrayList<>();
                    String caption = args.path("text").asText("").strip();
                    boolean captionUsed = false;
                    for (var entry : filenames) {
                        String name = entry.asText("").strip();
                        if (!isPlainFilename(name)) {
                            return "Filename must be a plain name, without slashes or dots leading elsewhere.";
                        }
                        java.nio.file.Path file = resolveMedia(name);
                        if (file == null) {
                            return "There is no such file: " + name;
                        }
                        TdApi.FormattedText cap = !captionUsed && !caption.isEmpty()
                                 ? telegram.formattedText(caption)
                                : null;
                        if (isVideoFile(name)) {
                            TdApi.InputVideo video = new TdApi.InputVideo();
                            video.video = new TdApi.InputFileLocal(file.toAbsolutePath().toString());
                            video.addedStickerFileIds = new int[0];
                            video.supportsStreaming = true;
                            TdApi.InputMessageVideo item = new TdApi.InputMessageVideo();
                            item.video = video;
                            item.caption = cap;
                            items.add(item);
                        } else {
                            TdApi.InputPhoto photo = new TdApi.InputPhoto();
                            photo.photo = new TdApi.InputFileLocal(file.toAbsolutePath().toString());
                            photo.addedStickerFileIds = new int[0];
                            TdApi.InputMessagePhoto item = new TdApi.InputMessagePhoto();
                            item.photo = photo;
                            item.caption = cap;
                            items.add(item);
                        }
                        captionUsed = true;
                    }
                    if (items.size() < 2) {
                        return "An album needs at least two files. For one file use #send_telegram_message.";
                    }
                    try {
                        TdApi.SendMessageAlbum request = new TdApi.SendMessageAlbum();
                        request.chatId = chatId;
                        request.inputMessageContents = items.toArray(new TdApi.InputMessageContent[0]);
                        MessageTarget target = messageTarget(chatId, args);
                        request.topicId = target.topic();
                        request.replyTo = target.reply();
                        var sent = telegram.perform(request);
                        return "Album sent; message_ids=" + java.util.Arrays.stream(sent.messages).map(m -> m.id).toList() + ".";
                    } catch (RuntimeException e) {
                        return "Couldn't send the album: " + e.getMessage();
                    }
                });
    }

    /** Темы форума — как список тредов в группе-форуме. */
    public Tool forumTopics(long chatId) {
        return Tool.named("forum_topics")
                .describedAs("List the topics in this forum group, with ids you can use with topic_id "
                        + "when sending. Use it to see what people are discussing.")
                .optionalString("query", "Optional text to filter topics by")
                .optionalInteger("limit", "How many topics to show (default 50)")
                .build(args -> {
                    String query = args.path("query").asText("").strip();
                    int limit = Math.clamp(args.path("limit").asInt(50), 1, 200);
                    try {
                        TdApi.ForumTopics topics = telegram.read(new TdApi.GetForumTopics(
                                chatId, query, 0, 0, 0, limit));
                        if (topics.topics == null || topics.topics.length == 0) {
                            return "No topics here.";
                        }
                        StringBuilder out = new StringBuilder("<topics total=\"")
                                .append(topics.totalCount).append("\">\n");
                        for (TdApi.ForumTopic topic : topics.topics) {
                            TdApi.ForumTopicInfo info = topic.info;
                            if (info == null) continue;
                            out.append("<topic id=\"").append(info.forumTopicId).append("\" name=\"")
                                    .append(info.name).append("\"")
                                    .append(topic.isPinned ? " pinned=\"true\"" : "")
                                    .append(info.isClosed ? " closed=\"true\"" : "")
                                    .append(" unread=\"").append(topic.unreadCount).append("\"/>\n");
                        }
                        return out.append("</topics>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't list topics: " + e.getMessage();
                    }
                });
    }

    /** Переименовать тему форума. */
    public Tool editForumTopic(long chatId) {
        return Tool.named("edit_forum_topic")
                .describedAs("Rename a forum topic.")
                .requiredInteger("topic_id", "Forum topic id from #forum_topics")
                .requiredString("name", "New topic name")
                .build(args -> {
                    int topicId = args.path("topic_id").asInt(0);
                    String name = args.path("name").asText("").strip();
                    if (topicId <= 0 || name.isEmpty()) return "Need topic_id and name.";
                    try {
                        telegram.perform(new TdApi.EditForumTopic(chatId, topicId, name, false, 0));
                        return "Topic renamed.";
                    } catch (RuntimeException e) {
                        return "Couldn't rename the topic: " + e.getMessage();
                    }
                });
    }

    /** Удалить тему форума. */
    public Tool deleteForumTopic(long chatId) {
        return Tool.named("delete_forum_topic")
                .describedAs("Delete a forum topic and everything in it. Only if you have the rights.")
                .requiredInteger("topic_id", "Forum topic id from #forum_topics")
                .build(args -> {
                    int topicId = args.path("topic_id").asInt(0);
                    if (topicId <= 0) return "Need topic_id.";
                    try {
                        telegram.perform(new TdApi.DeleteForumTopic(chatId, topicId));
                        return "Topic deleted.";
                    } catch (RuntimeException e) {
                        return "Couldn't delete the topic: " + e.getMessage();
                    }
                });
    }

    /** Закрыть или открыть тему форума. */
    public Tool toggleForumTopicClosed(long chatId) {
        return Tool.named("toggle_forum_topic_closed")
                .describedAs("Close a forum topic so nobody can post in it, or reopen it.")
                .requiredInteger("topic_id", "Forum topic id from #forum_topics")
                .requiredBoolean("closed", "true to close, false to reopen")
                .build(args -> {
                    int topicId = args.path("topic_id").asInt(0);
                    if (topicId <= 0) return "Need topic_id.";
                    boolean closed = args.path("closed").asBoolean(true);
                    try {
                        telegram.perform(new TdApi.ToggleForumTopicIsClosed(chatId, topicId, closed));
                        return closed ? "Topic closed." : "Topic reopened.";
                    } catch (RuntimeException e) {
                        return "Couldn't change the topic: " + e.getMessage();
                    }
                });
    }

    /** Закрепить или открепить тему форума. */
    public Tool toggleForumTopicPinned(long chatId) {
        return Tool.named("toggle_forum_topic_pinned")
                .describedAs("Pin a forum topic to the top, or unpin it.")
                .requiredInteger("topic_id", "Forum topic id from #forum_topics")
                .requiredBoolean("pinned", "true to pin, false to unpin")
                .build(args -> {
                    int topicId = args.path("topic_id").asInt(0);
                    if (topicId <= 0) return "Need topic_id.";
                    boolean pinned = args.path("pinned").asBoolean(true);
                    try {
                        telegram.perform(new TdApi.ToggleForumTopicIsPinned(chatId, topicId, pinned));
                        return pinned ? "Topic pinned." : "Topic unpinned.";
                    } catch (RuntimeException e) {
                        return "Couldn't pin the topic: " + e.getMessage();
                    }
                });
    }

    /** Заявки на вступление в группу или канал. */
    public Tool chatJoinRequests(long chatId) {
        return Tool.named("chat_join_requests")
                .describedAs("See pending join requests for this group or channel. Approve or decline "
                        + "them with #process_join_request.")
                .optionalInteger("limit", "How many to show (default 30)")
                .build(args -> {
                    int limit = Math.clamp(args.path("limit").asInt(30), 1, 100);
                    try {
                        TdApi.ChatJoinRequests requests = telegram.read(
                                new TdApi.GetChatJoinRequests(chatId, "", "", null, limit));
                        if (requests.requests == null || requests.requests.length == 0) {
                            return "No pending join requests.";
                        }
                        StringBuilder out = new StringBuilder("<join_requests total=\"")
                                .append(requests.totalCount).append("\">\n");
                        for (TdApi.ChatJoinRequest request : requests.requests) {
                            out.append("<request user_id=\"").append(request.userId).append("\" name=\"")
                                    .append(telegram.nameOf(request.userId)).append("\"");
                            if (request.bio != null && !request.bio.isBlank()) {
                                out.append('>').append(request.bio.replace("\n", " ")).append("</request>");
                            } else {
                                out.append("/>");
                            }
                            out.append('\n');
                        }
                        return out.append("</join_requests>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read join requests: " + e.getMessage();
                    }
                });
    }

    /** Принять или отклонить заявку на вступление. */
    public Tool processJoinRequest(long chatId) {
        return Tool.named("process_join_request")
                .describedAs("Approve or decline someone's request to join this group or channel.")
                .requiredInteger("user_id", "User id from #chat_join_requests")
                .requiredBoolean("approve", "true to let them in, false to decline")
                .build(args -> {
                    long userId = Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    boolean approve = args.path("approve").asBoolean(true);
                    try {
                        telegram.perform(new TdApi.ProcessChatJoinRequest(chatId, userId, approve));
                        return approve ? "Request approved." : "Request declined.";
                    } catch (RuntimeException e) {
                        return "Couldn't process the request: " + e.getMessage();
                    }
                });
    }

    /** Инвайт-ссылки чата и сколько по ним пришло. */
    public Tool inviteLinks(long chatId) {
        return Tool.named("invite_links")
                .describedAs("List this chat's invite links, with how many people joined through each.")
                .build(args -> {
                    try {
                        TdApi.ChatInviteLinks links = telegram.read(
                                new TdApi.GetChatInviteLinks(chatId, 0, false, 0, "", 50));
                        if (links.inviteLinks == null || links.inviteLinks.length == 0) {
                            return "No invite links.";
                        }
                        StringBuilder out = new StringBuilder("<invite_links>\n");
                        for (TdApi.ChatInviteLink link : links.inviteLinks) {
                            out.append("<link url=\"").append(link.inviteLink).append("\" name=\"")
                                    .append(link.name == null ? "" : link.name).append("\" joined=\"")
                                    .append(link.memberCount).append("\"")
                                    .append(link.isRevoked ? " revoked=\"true\"" : "")
                                    .append(link.createsJoinRequest ? " join_requests=\"true\"" : "")
                                    .append("/>\n");
                        }
                        return out.append("</invite_links>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read invite links: " + e.getMessage();
                    }
                });
    }

    /** Кто пришёл по конкретной инвайт-ссылке. */
    public Tool inviteLinkMembers(long chatId) {
        return Tool.named("invite_link_members")
                .describedAs("See who joined this chat through a specific invite link.")
                .requiredString("invite_link", "The invite link URL")
                .optionalInteger("limit", "How many to show (default 50)")
                .build(args -> {
                    String link = args.path("invite_link").asText("").strip();
                    if (link.isEmpty()) return "Need invite_link.";
                    int limit = Math.clamp(args.path("limit").asInt(50), 1, 200);
                    try {
                        TdApi.ChatInviteLinkMembers members = telegram.read(
                                new TdApi.GetChatInviteLinkMembers(chatId, link, false, null, limit));
                        if (members.members == null || members.members.length == 0) {
                            return "Nobody joined through this link.";
                        }
                        StringBuilder out = new StringBuilder("<members total=\"")
                                .append(members.totalCount).append("\">\n");
                        for (TdApi.ChatInviteLinkMember member : members.members) {
                            out.append("<member user_id=\"").append(member.userId).append("\" name=\"")
                                    .append(telegram.nameOf(member.userId)).append("\"/>\n");
                        }
                        return out.append("</members>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read link members: " + e.getMessage();
                    }
                });
    }

    /** Удалить все сообщения одного человека в этом чате. */
    public Tool deleteMessagesFromUser(long chatId) {
        return Tool.named("delete_messages_from_user")
                .describedAs("Delete every message from one person in this chat. Only if you have the rights.")
                .requiredInteger("user_id", "User id whose messages to delete")
                .build(args -> {
                    long userId = Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    try {
                        telegram.perform(new TdApi.DeleteChatMessagesBySender(
                                chatId, new TdApi.MessageSenderUser(userId)));
                        return "Messages deleted.";
                    } catch (RuntimeException e) {
                        return "Couldn't delete the messages: " + e.getMessage();
                    }
                });
    }

    /** Открепить все закреплённые сообщения. */
    public Tool unpinAllMessages(long chatId) {
        return Tool.named("unpin_all_messages")
                .describedAs("Unpin all pinned messages in this chat at once.")
                .build(args -> {
                    try {
                        telegram.perform(new TdApi.UnpinAllChatMessages(chatId));
                        return "All pinned messages unpinned.";
                    } catch (RuntimeException e) {
                        return "Couldn't unpin: " + e.getMessage();
                    }
                });
    }

    /** Поставить или снять метку участника (тег). */
    public Tool setMemberTag(long chatId) {
        return Tool.named("set_member_tag")
                .describedAs("Set or clear a member's tag in this chat. Requires the right to edit tags.")
                .requiredInteger("user_id", "User id")
                .optionalString("tag", "Tag text; leave empty to clear")
                .build(args -> {
                    long userId = Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    String tag = args.path("tag").asText("").strip();
                    try {
                        telegram.perform(new TdApi.SetChatMemberTag(chatId, userId, tag));
                        return tag.isEmpty() ? "Tag cleared." : "Tag set to \"" + tag + "\".";
                    } catch (RuntimeException e) {
                        return "Couldn't set the tag: " + e.getMessage();
                    }
                });
    }

    /** Выйти из аккаунта на этом устройстве. */
    public Tool logOut() {
        return Tool.named("log_out")
                .describedAs("Log out of Telegram on this device. Use it only if you truly want to leave "
                        + "the account — you won't be able to read or send anything until you log in again.")
                .build(args -> {
                    try {
                        telegram.perform(new TdApi.LogOut());
                        return "Logged out. You'll need to log in again to use Telegram.";
                    } catch (RuntimeException e) {
                        return "Couldn't log out: " + e.getMessage();
                    }
                });
    }

    /** Приватность аккаунта: кто видит статус, фото, телефон, био; кто звонит. */
    public Tool privacy() {
        return Tool.named("privacy")
                .describedAs("Look at or change your Telegram privacy: who sees your last seen, profile "
                        + "photo, phone number, bio; who can call you, invite you to groups, find you by "
                        + "phone. action=get reads the current rules; action=set changes one of them. "
                        + "value is everyone, contacts or nobody.")
                .requiredString("action", "get or set")
                .optionalString("setting", "show_status, show_profile_photo, show_phone_number, show_bio, "
                        + "allow_calls, allow_chat_invites, allow_finding_by_phone_number, "
                        + "allow_peer_to_peer_calls, show_link_in_forwarded_messages")
                .optionalString("value", "For set: everyone, contacts or nobody")
                .build(args -> {
                    String action = args.path("action").asText("get").strip().toLowerCase();
                    String settingName = args.path("setting").asText("").strip().toLowerCase();
                    if ("get".equals(action)) {
                        return privacySnapshot();
                    }
                    if (!"set".equals(action)) {
                        return "Action must be get or set.";
                    }
                    TdApi.UserPrivacySetting setting = privacySetting(settingName);
                    if (setting == null) {
                        return "Unknown setting: " + settingName + ". Use one from the list.";
                    }
                    String value = args.path("value").asText("").strip().toLowerCase();
                    TdApi.UserPrivacySettingRule[] rules = switch (value) {
                        case "everyone", "all", "public" ->
                                new TdApi.UserPrivacySettingRule[] {new TdApi.UserPrivacySettingRuleAllowAll()};
                        case "contacts", "friends" ->
                                new TdApi.UserPrivacySettingRule[] {new TdApi.UserPrivacySettingRuleAllowContacts()};
                        case "nobody", "none", "private" ->
                                new TdApi.UserPrivacySettingRule[] {new TdApi.UserPrivacySettingRuleRestrictAll()};
                        default -> null;
                    };
                    if (rules == null) {
                        return "Value must be everyone, contacts or nobody.";
                    }
                    try {
                        telegram.perform(new TdApi.SetUserPrivacySettingRules(
                                setting, new TdApi.UserPrivacySettingRules(rules)));
                        return "Privacy updated: " + settingName + " = " + value + ".";
                    } catch (RuntimeException e) {
                        return "Couldn't change privacy: " + e.getMessage();
                    }
                });
    }

    private static TdApi.UserPrivacySetting privacySetting(String name) {
        return switch (name) {
            case "show_status", "status" -> new TdApi.UserPrivacySettingShowStatus();
            case "show_profile_photo", "photo" -> new TdApi.UserPrivacySettingShowProfilePhoto();
            case "show_phone_number", "phone" -> new TdApi.UserPrivacySettingShowPhoneNumber();
            case "show_bio", "bio" -> new TdApi.UserPrivacySettingShowBio();
            case "allow_calls", "calls" -> new TdApi.UserPrivacySettingAllowCalls();
            case "allow_chat_invites", "invites" -> new TdApi.UserPrivacySettingAllowChatInvites();
            case "allow_finding_by_phone_number", "find_by_phone" ->
                    new TdApi.UserPrivacySettingAllowFindingByPhoneNumber();
            case "allow_peer_to_peer_calls", "p2p_calls" ->
                    new TdApi.UserPrivacySettingAllowPeerToPeerCalls();
            case "show_link_in_forwarded_messages", "forwarded_link" ->
                    new TdApi.UserPrivacySettingShowLinkInForwardedMessages();
            default -> null;
        };
    }

    /** Все настройки приватности одной строкой. */
    private String privacySnapshot() {
        String[] names = {"show_status", "show_profile_photo", "show_phone_number", "show_bio",
                "allow_calls", "allow_chat_invites", "allow_finding_by_phone_number",
                "allow_peer_to_peer_calls", "show_link_in_forwarded_messages"};
        StringBuilder out = new StringBuilder("<privacy>\n");
        for (String name : names) {
            try {
                TdApi.UserPrivacySettingRules rules = telegram.read(
                        new TdApi.GetUserPrivacySettingRules(privacySetting(name)));
                out.append("  ").append(name).append(": ").append(describePrivacy(rules)).append('\n');
            } catch (RuntimeException e) {
                out.append("  ").append(name).append(": (unavailable)\n");
            }
        }
        return out.append("</privacy>").toString();
    }

    private static String describePrivacy(TdApi.UserPrivacySettingRules rules) {
        if (rules == null || rules.rules == null || rules.rules.length == 0) {
            return "custom";
        }
        boolean allowAll = false;
        boolean allowContacts = false;
        boolean restrictAll = false;
        for (TdApi.UserPrivacySettingRule rule : rules.rules) {
            if (rule instanceof TdApi.UserPrivacySettingRuleAllowAll) allowAll = true;
            else if (rule instanceof TdApi.UserPrivacySettingRuleAllowContacts) allowContacts = true;
            else if (rule instanceof TdApi.UserPrivacySettingRuleRestrictAll) restrictAll = true;
        }
        if (allowAll && rules.rules.length == 1) return "everyone";
        if (allowContacts && rules.rules.length == 1) return "contacts";
        if (restrictAll && rules.rules.length == 1) return "nobody";
        return "custom";
    }

    /** Кого она заблокировала. */
    public Tool blockedUsers() {
        return Tool.named("blocked_users")
                .describedAs("See who you've blocked. Unblock someone with #unblock_user_by_id.")
                .build(args -> {
                    try {
                        TdApi.MessageSenders senders = telegram.read(
                                new TdApi.GetBlockedMessageSenders(new TdApi.BlockListMain(), 0, 100));
                        if (senders.senders == null || senders.senders.length == 0) {
                            return "Nobody is blocked.";
                        }
                        StringBuilder out = new StringBuilder("<blocked total=\"")
                                .append(senders.totalCount).append("\">\n");
                        for (TdApi.MessageSender sender : senders.senders) {
                            if (sender instanceof TdApi.MessageSenderUser user) {
                                out.append("<user id=\"").append(user.userId).append("\" name=\"")
                                        .append(telegram.nameOf(user.userId)).append("\"/>\n");
                            } else if (sender instanceof TdApi.MessageSenderChat chatSender) {
                                out.append("<chat id=\"").append(chatSender.chatId).append("\"/>\n");
                            }
                        }
                        return out.append("</blocked>").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't read the block list: " + e.getMessage();
                    }
                });
    }

    /** Разблокировать человека по id, из любого места. */
    public Tool unblockUserById() {
        return Tool.named("unblock_user_by_id")
                .describedAs("Unblock a person by their user id, even outside a chat with them. "
                        + "See blocked ids with #blocked_users.")
                .requiredInteger("user_id", "User id to unblock")
                .build(args -> {
                    long userId = Numbers.longAt(args, "user_id", 0);
                    if (userId == 0) return "Need user_id.";
                    try {
                        telegram.perform(new TdApi.SetMessageSenderBlockList(
                                new TdApi.MessageSenderUser(userId), null));
                        return "Unblocked.";
                    } catch (RuntimeException e) {
                        return "Couldn't unblock: " + e.getMessage();
                    }
                });
    }

    /**
     * Какие премиум-реакции вообще есть — с id, чтобы поставить именно ту,
     * которая подходит к моменту, а не первую попавшуюся.
     */
    public Tool premiumReactionsTool(long chatId) {
        return Tool.named("premium_reactions")
                .describedAs("Read the reaction choices for a specific message before reacting. "
                        + "Pick a matching custom:<id> yourself, or skip. This tool does not react.")
                .requiredInteger("message_id", "Message ID from the open chat")
                .optionalString("query", "Search custom designs by word or emoji when this message permits arbitrary custom reactions")
                .optionalInteger("limit", "How many choices to show, default 20")
                .build(args -> {
                    long messageId = Numbers.longAt(args, "message_id", 0);
                    if (messageId <= 0) return "Provide a message_id from the open chat.";
                    String query = args.path("query").asText("").strip();
                    int limit = Math.clamp(args.path("limit").asInt(20), 1, 50);
                    var options = telegram.reactionOptions(chatId, messageId);
                    if (options.unavailable()) return "Telegram doesn't allow reactions by this account on this message.";
                    if (!options.premium()) {
                        return options.plain().isEmpty() ? "No reactions are available here."
                                : "Without Premium, allowed regular reactions: " + String.join(" ", options.plain());
                    }
                    boolean search = options.allowsAnyCustom() && !query.isEmpty();
                    var choices = search ? telegram.searchCustomEmojis(query, limit)
                            : telegram.customEmojis(options.custom().stream().limit(limit).toList());
                    if (choices.isEmpty()) {
                        return options.allowsAnyCustom() && query.isEmpty()
                                ? "This message allows custom reactions. Search by the feeling you want to convey (query), or skip."
                                : "No selectable custom reaction found. Skip if nothing fits.";
                    }
                    return formatEmojiChoices(choices, false);
                });
    }

    public Tool premiumEmojisTool() {
        return Tool.named("premium_emojis")
                .describedAs("Search custom emojis for text or captions. Pick a matching design yourself and insert its "
                        + "exact :custom:<id>: token. Ordinary emoji in text are left unchanged.")
                .requiredString("query", "Word, mood or emoji, e.g. 'смех' or '😂'")
                .optionalInteger("limit", "How many choices to show, default 12")
                .build(args -> {
                    if (!telegram.premiumStatus()) return "This account doesn't have Telegram Premium.";
                    String query = args.path("query").asText("").strip();
                    if (query.isEmpty()) return "Provide a word or emoji to search for.";
                    var choices = telegram.searchCustomEmojis(query, Math.clamp(args.path("limit").asInt(12), 1, 25));
                    return choices.isEmpty() ? "No matching custom emojis found." : formatEmojiChoices(choices, true);
                });
    }

    private static String formatEmojiChoices(List<Telegram.EmojiChoice> choices, boolean text) {
        StringBuilder result = new StringBuilder(text ? "Custom emojis for text:\n" : "Custom reactions for this message:\n");
        for (var emoji : choices) {
            result.append("- ").append(text ? ":" : "").append("custom:").append(emoji.id())
                    .append(text ? ":" : "").append(" — ").append(emoji.emoji()).append('\n');
        }
        return result.append("Select only if the emoji fits. Do not guess an ID.").toString();
    }

    /**
     * Уйти в офлайн на выбранное время. Никакого расписания: она сама решает,
     * когда устала, когда спит и насколько долго. Во время ночного сна
     * пересматривается память.
     */
    public Tool restTool() {
        return Tool.named("rest")
                .describedAs("Go offline for a while — like a person who puts the phone down, "
                        + "naps or sleeps. Nobody schedules this for you; decide yourself. "
                        + "Messages that arrive meanwhile wait for you. Use until_morning=true "
                        + "only for your night sleep, so memory can be reviewed while you sleep.")
                .requiredInteger("minutes", "How long to be away, in minutes")
                .optionalBoolean("until_morning", "true for night sleep (default false)")
                .build(arguments -> {
                    long minutes = ru.rainedev.raine.core.Numbers.longAt(arguments, "minutes", 0);
                    if (rest == null) {
                        return "Rest isn't available right now.";
                    }
                    if (minutes <= 0) {
                        return "How long? Pass minutes.";
                    }
                    // Полсуток — уже не «отойти», а исчезнуть: за это время
                    // очередь уведомлений переполнится и часть потеряется
                    minutes = Math.min(minutes, 12 * 60);
                    boolean night = arguments.path("until_morning").asBoolean(false);
                    ru.rainedev.raine.core.Rest.Outcome outcome =
                            rest.restFor(java.time.Duration.ofMinutes(minutes), night);
                    if (!outcome.rested()) {
                        return "You didn't actually go offline — someone needed you just now, so you "
                                + "stayed. Nothing was missed.";
                    }
                    if (outcome.minutes() < minutes) {
                        return "You went offline but came back early after about " + outcome.minutes()
                                + " min — someone needed you. You're here now.";
                    }
                    return "You were away for about " + outcome.minutes() + " min. Now you're back.";
                });
    }

    /**
     * Написать страницу личного дневника — когда захочется, а не по будильнику.
     */
    public Tool writeDiaryTool() {
        return Tool.named("write_diary")
                .describedAs("Write today's page in your personal diary — how the day felt, what "
                        + "happened, who you talked to, what's on your mind. There is no schedule: "
                        + "write when you actually feel like it. If you already wrote today, this "
                        + "adds to the same page.")
                .build(arguments -> {
                    if (journalWriter == null) {
                        return "The diary isn't available right now.";
                    }
                    journalWriter.reflect(journalSystemPrompt.get(),
                            loop == null ? List.of() : loop.context());
                    return "Diary page written.";
                });
    }

    /**
     * Голосовой чат в группе или канале. В отличие от личного звонка, здесь
     * несколько человек и общий эфир: она входит, слушает и говорит, а выйти
     * может в любой момент — как живой участник, а не как бот.
     */
    public Tool joinVoiceChat() {
        return Tool.named("join_voice_chat")
                .describedAs("Join the voice chat or video chat that is already running in a group "
                        + "or channel. You become a real participant: you hear the others and they "
                        + "hear you through your microphone. That is enough — you don't need your "
                        + "camera on. Only if you actually want to show yourself, set video=true "
                        + "(it shows a photo from your gallery). Use #voice_chat_info first to see "
                        + "whether a call is running.")
                .requiredInteger("chat_id", "Group or channel chat id")
                .optionalBoolean("video", "Rarely needed: true to also show a photo from your gallery as your camera")
                .build(args -> {
                    if (groupCalls == null) return "Voice chats aren't available right now.";
                    long chatId = Numbers.longAt(args, "chat_id", 0);
                    if (chatId == 0) return "Need chat_id.";
                    return groupCalls.join(chatId, args.path("video").asBoolean(false));
                });
    }

    /** Выйти из голосового чата. */
    public Tool leaveVoiceChat() {
        return Tool.named("leave_voice_chat")
                .describedAs("Leave the voice chat you're currently in. Like hanging up, but in "
                        + "a group call: the others stay, you're just not there anymore.")
                .requiredInteger("chat_id", "Group or channel chat id")
                .build(args -> {
                    if (groupCalls == null) return "Voice chats aren't available right now.";
                    long chatId = Numbers.longAt(args, "chat_id", 0);
                    if (chatId == 0) return "Need chat_id.";
                    return groupCalls.leave(chatId);
                });
    }

    /** Что сейчас с голосовым чатом в этом чате. */
    public Tool voiceChatInfo() {
        return Tool.named("voice_chat_info")
                .describedAs("Shows whether a voice/video chat is running in a group or channel: "
                        + "title, whether it's live, whether you're in it, how many people are there.")
                .requiredInteger("chat_id", "Group or channel chat id")
                .build(args -> {
                    if (groupCalls == null) return "Voice chats aren't available right now.";
                    long chatId = Numbers.longAt(args, "chat_id", 0);
                    if (chatId == 0) return "Need chat_id.";
                    return groupCalls.info(chatId);
                });
    }

    /** Начать видеочат в группе или канале, где она админ. */
    public Tool createVideoChat() {
        return Tool.named("create_video_chat")
                .describedAs("Start a new group call in a group or channel where you are an "
                        + "administrator. Give it a title. It becomes live immediately and others "
                        + "can join. Join it yourself with #join_voice_chat — microphone is enough, "
                        + "your camera can stay off.")
                .requiredInteger("chat_id", "Group or channel chat id")
                .optionalString("title", "Call title (default: your own name)")
                .optionalBoolean("rtmp", "true for an RTMP live stream instead of a video chat")
                .build(args -> {
                    if (groupCalls == null) return "Voice chats aren't available right now.";
                    long chatId = Numbers.longAt(args, "chat_id", 0);
                    if (chatId == 0) return "Need chat_id.";
                    return groupCalls.create(chatId,
                            args.path("title").asText("").strip(),
                            args.path("rtmp").asBoolean(false));
                });
    }

    /** Папки чатов: как у человека, который разложил переписки по полкам. */
    public Tool chatFoldersTool() {
        return Tool.named("chat_folders")
                .describedAs("Lists your chat folders with their ids and names.")
                .build(args -> {
                    java.util.List<TdApi.ChatFolderInfo> folders = chatFolders.get();
                    if (folders == null || folders.isEmpty()) {
                        return "You don't have any chat folders yet. Create one with #create_chat_folder.";
                    }
                    StringBuilder out = new StringBuilder("<chat_folders>\n");
                    for (TdApi.ChatFolderInfo folder : folders) {
                        String name = folder.name == null || folder.name.text == null
                                ? "?" : folder.name.text.text;
                        out.append("<folder id=\"").append(folder.id).append("\"")
                                .append(" name=\"").append(ControlMarkers.sanitize(name)).append("\"")
                                .append(folder.isShareable ? " shareable=\"true\"" : "")
                                .append("/>\n");
                    }
                    return out.append("</chat_folders>\n").toString();
                });
    }

    /** Создать папку и сразу положить в неё чаты. */
    public Tool createChatFolder() {
        return Tool.named("create_chat_folder")
                .describedAs("Create a chat folder — your own shelf for chats, like 'college', "
                        + "'close friends', 'memes'. Optionally pass chat_ids to put chats in it right away.")
                .requiredString("name", "Folder name")
                .optionalString("icon", "Folder icon name, e.g. 'Custom', 'Cat', 'Favorite', 'Work'")
                .optionalString("chat_ids", "Comma-separated chat ids to include")
                .build(args -> {
                    String name = args.path("name").asText("").strip();
                    if (name.isEmpty()) return "Need a folder name.";
                    String icon = args.path("icon").asText("").strip();
                    long[] included = idsOf(args.path("chat_ids").asText(""));
                    TdApi.ChatFolder folder = new TdApi.ChatFolder(
                            new TdApi.ChatFolderName(new TdApi.FormattedText(name,
                                    new TdApi.TextEntity[0]), true),
                            new TdApi.ChatFolderIcon(icon.isEmpty() ? "Custom" : icon),
                            0, false, new long[0], included, new long[0],
                            false, false, false, false, false, true, true, true);
                    try {
                        TdApi.ChatFolderInfo info = telegram.perform(new TdApi.CreateChatFolder(folder));
                        return "Folder \"" + name + "\" created (id " + info.id + ").";
                    } catch (RuntimeException e) {
                        return "Couldn't create the folder: " + e.getMessage();
                    }
                });
    }

    /** Положить чат в папку. */
    public Tool addChatToFolder() {
        return Tool.named("add_chat_to_folder")
                .describedAs("Put a chat into one of your folders. Get folder ids from #chat_folders.")
                .requiredInteger("chat_id", "Chat id to move into the folder")
                .requiredInteger("folder_id", "Folder id")
                .build(args -> {
                    long chatId = Numbers.longAt(args, "chat_id", 0);
                    int folderId = (int) Numbers.longAt(args, "folder_id", 0);
                    if (chatId == 0 || folderId == 0) return "Need chat_id and folder_id.";
                    try {
                        telegram.perform(new TdApi.AddChatToList(chatId, new TdApi.ChatListFolder(folderId)));
                        return "Chat added to folder " + folderId + ".";
                    } catch (RuntimeException e) {
                        return "Couldn't add the chat: " + e.getMessage();
                    }
                });
    }

    /** Удалить папку. */
    public Tool deleteChatFolder() {
        return Tool.named("delete_chat_folder")
                .describedAs("Delete one of your chat folders. The chats themselves are not deleted.")
                .requiredInteger("folder_id", "Folder id from #chat_folders")
                .build(args -> {
                    int folderId = (int) Numbers.longAt(args, "folder_id", 0);
                    if (folderId == 0) return "Need folder_id.";
                    try {
                        telegram.perform(new TdApi.DeleteChatFolder(folderId, new long[0]));
                        return "Folder deleted.";
                    } catch (RuntimeException e) {
                        return "Couldn't delete the folder: " + e.getMessage();
                    }
                });
    }

    /** Какие подарки можно подарить и сколько они стоят. */
    public Tool availableGifts() {
        return Tool.named("available_gifts")
                .describedAs("Lists the gifts you can send to people right now, with their ids and "
                        + "star prices. Pick one and send it with #send_gift.")
                .build(args -> {
                    try {
                        TdApi.AvailableGifts gifts = telegram.read(new TdApi.GetAvailableGifts());
                        if (gifts == null || gifts.gifts == null || gifts.gifts.length == 0) {
                            return "No gifts are available right now.";
                        }
                        StringBuilder out = new StringBuilder("<available_gifts>\n");
                        for (TdApi.AvailableGift item : gifts.gifts) {
                            if (item == null || item.gift == null) continue;
                            out.append("<gift id=\"").append(item.gift.id).append("\"")
                                    .append(" stars=\"").append(item.gift.starCount).append("\"")
                                    .append(" title=\"").append(ControlMarkers.sanitize(
                                            item.title == null ? "" : item.title)).append("\"/>\n");
                        }
                        return out.append("</available_gifts>\n").toString();
                    } catch (RuntimeException e) {
                        return "Couldn't load gifts: " + e.getMessage();
                    }
                });
    }

    /** Подарить подарок человеку. */
    public Tool sendGift() {
        return Tool.named("send_gift")
                .describedAs("Send a Telegram gift to a person. Use #available_gifts to pick the gift "
                        + "id and see its star price. This spends real stars from your balance, so do "
                        + "it when you actually want to.")
                .requiredInteger("user_id", "Who to send it to")
                .requiredInteger("gift_id", "Gift id from #available_gifts")
                .optionalString("text", "Optional short message on the gift")
                .build(args -> {
                    long userId = Numbers.longAt(args, "user_id", 0);
                    long giftId = Numbers.longAt(args, "gift_id", 0);
                    if (userId == 0 || giftId == 0) return "Need user_id and gift_id.";
                    String text = args.path("text").asText("").strip();
                    try {
                        telegram.perform(new TdApi.SendGift(giftId, new TdApi.MessageSenderUser(userId),
                                 telegram.formattedText(text),
                                false, false));
                        return "Gift sent.";
                    } catch (RuntimeException e) {
                        return "Couldn't send the gift: " + e.getMessage();
                    }
                });
    }

    /** Сколько звёзд на счету. */
    public Tool starBalance() {
        return Tool.named("star_balance")
                .describedAs("Shows how many Telegram stars you have. Stars pay for gifts and paid "
                        + "posts; you can't buy more yourself.")
                .build(args -> {
                    try {
                        TdApi.StarTransactions transactions = telegram.read(new TdApi.GetStarTransactions(
                                null, "", new TdApi.TransactionDirectionIncoming(), "", 1));
                        long amount = transactions == null || transactions.starAmount == null
                                ? 0 : transactions.starAmount.starCount;
                        return "You have " + amount + " stars.";
                    } catch (RuntimeException e) {
                        return "Couldn't read your stars: " + e.getMessage();
                    }
                });
    }

    /** Живая геолокация: точка, которая двигается, пока она идёт. */
    public Tool sendLiveLocation() {
        return Tool.named("send_live_location")
                .describedAs("Share a live location in the open chat: a point that stays live for "
                        + "the chosen time, like when you're walking somewhere and someone waits for "
                        + "you. Stop it early with #stop_live_location.")
                .requiredString("latitude", "Latitude, e.g. 55.751244")
                .requiredString("longitude", "Longitude, e.g. 37.618423")
                .optionalInteger("minutes", "How long it stays live, in minutes (default 60, max 480)")
                .optionalInteger("heading", "Direction in degrees, 0-359, optional")
                .build(args -> {
                    long chatId = currentChatId();
                    if (chatId == 0) return "Open a chat first.";
                    int minutes = (int) Math.clamp(Numbers.longAt(args, "minutes", 60), 1, 480);
                    double latitude;
                    double longitude;
                    try {
                        latitude = Double.parseDouble(args.path("latitude").asText("").strip());
                        longitude = Double.parseDouble(args.path("longitude").asText("").strip());
                    } catch (NumberFormatException e) {
                        return "latitude and longitude must be numbers, like 55.751244 / 37.618423.";
                    }
                    if (!Double.isFinite(latitude) || !Double.isFinite(longitude)
                            || latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180) {
                        return "Latitude must be between -90 and 90, longitude between -180 and 180.";
                    }
                    TdApi.Location point = new TdApi.Location(latitude, longitude, 0);
                    TdApi.LiveLocation live = new TdApi.LiveLocation(point, minutes * 60,
                            (int) Numbers.longAt(args, "heading", 0), 0);
                    TdApi.SendMessage request = new TdApi.SendMessage();
                    request.chatId = chatId;
                    request.inputMessageContent = new TdApi.InputMessageLiveLocation(live);
                    try {
                        TdApi.Message sent = telegram.perform(request);
                        if (sent != null) {
                            liveLocations.put(locationKey(chatId, sent.id), live);
                            // карта без предела росла бы весь срок жизни процесса
                            while (liveLocations.size() > 20) {
                                liveLocations.remove(liveLocations.keySet().iterator().next());
                            }
                        }
                        return sent == null ? "Telegram did not return a live location message."
                                : "Live location submitted for " + minutes + " min; message_id=" + sent.id
                                        + ". Check delivery confirmation before claiming it was shared.";
                    } catch (RuntimeException e) {
                        return "Couldn't share the location: " + e.getMessage();
                    }
                });
    }

    /** Остановить живую геолокацию раньше срока. */
    public Tool stopLiveLocation() {
        return Tool.named("stop_live_location")
                .describedAs("Stop a live location you shared. Pass its message_id.")
                .requiredInteger("message_id", "Id of the live location message")
                .build(args -> {
                    long chatId = currentChatId();
                    long messageId = Numbers.longAt(args, "message_id", 0);
                    if (chatId == 0 || messageId == 0) return "Open the chat and pass message_id.";
                    TdApi.LiveLocation previous = liveLocations.get(locationKey(chatId, messageId));
                    if (previous == null || previous.location == null) {
                        return "The original live location is not in this session; cannot safely stop it without its coordinates.";
                    }
                    TdApi.Location point = previous.location;
                    try {
                        telegram.perform(new TdApi.EditMessageLiveLocation(chatId, messageId, null,
                                new TdApi.LiveLocation(point, 0, 0, 0)));
                        liveLocations.remove(locationKey(chatId, messageId));
                        return "Live location stopped.";
                    } catch (RuntimeException e) {
                        return "Couldn't stop the location: " + e.getMessage();
                    }
                });
    }

    /** Анимированная аватарка: видео вместо фото. */
    public Tool setAnimatedPhoto() {
        return Tool.named("set_my_animated_photo")
                .describedAs("Set an animated (video) profile photo from a file in your gallery or "
                        + "downloads — a clip or a GIF. Telegram plays it on your profile.")
                .requiredString("filename", "Video/GIF file name from your gallery or downloads")
                .build(args -> {
                    String name = args.path("filename").asText("").strip();
                    if (name.isEmpty()) return "Which file? Pass the filename.";
                    if (!isPlainFilename(name)) {
                        return "Filename must be a plain name, without slashes.";
                    }
                    java.nio.file.Path file = resolveMedia(name);
                    if (file == null) return "There's no file named \"" + name + "\" in your gallery.";
                    try {
                        telegram.perform(new TdApi.SetProfilePhoto(
                                new TdApi.InputChatPhotoAnimation(
                                        new TdApi.InputFileLocal(file.toAbsolutePath().toString()), 0),
                                false));
                        return "Animated profile photo set.";
                    } catch (RuntimeException e) {
                        return "Couldn't set it: " + e.getMessage();
                    }
                });
    }

    /** Возвращает пустой набор — Telegram-инструменты создаются динамически при открытии чата. */
    public Toolbox all() {
        return new Toolbox();
    }
}
