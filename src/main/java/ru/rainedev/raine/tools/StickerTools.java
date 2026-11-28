package ru.rainedev.raine.tools;

import it.tdlight.jni.TdApi;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.vision.TelegramMedia;

/**
 * Стикеры. Вынесены отдельно, потому что их три и они самостоятельны:
 * посмотреть свои, забрать понравившийся чужой, отправить.
 */
public final class StickerTools {

    private static final Logger log = LoggerFactory.getLogger(StickerTools.class);

    /** Столько стикеров помещается в избранном и недавних. */
    private static final int LIMIT = 40;

    private final Telegram telegram;
    private final TelegramActions actions;
    private TelegramMedia media;

    /**
     * Короткие номера стикеров: 64-битный id модель переписывает с ошибкой,
     * а «12» — нет. Номер показывается в списке и принимается при отправке.
     */
    private final ru.rainedev.raine.core.RefIndex refs = ru.rainedev.raine.core.ShortRefs.STICKERS;

    /** Отправлять стикер можно ровно туда же, куда и обычное сообщение. */
    private java.util.function.LongPredicate allowed = chatId -> true;

    public StickerTools(Telegram telegram, TelegramActions actions) {
        this.telegram = telegram;
        this.actions = actions;
    }

    public void allowedTo(java.util.function.LongPredicate allowed) {
        this.allowed = allowed;
    }

    public void media(TelegramMedia media) {
        this.media = media;
    }

    /**
     * Список своих стикеров с описанием каждого.
     * <p>
     * Одного эмодзи мало: по нему не выбрать, какой стикер уместен сейчас.
     * Описания берутся зрением и кэшируются, поэтому список стоит дорого
     * только в первый раз.
     */
    /**
     * Сколько стикеров брать из каждого пака при широком списке. Три —
     * разумный компромисс: выбор достаточный, а описание быстрое.
     */
    private static final int PER_PACK = 3;

    /**
     * Описания стикеров кэшируются в памяти: каждый раз прогонять их через
     * модель зрения — это секунды ожидания на каждое сообщение. Vision
     * кэширует на диск, но даже чтение диска и разбор строк ощутимы,
     * когда стикеров десятки.
     */
    private final java.util.Map<Long, String> descriptionCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    public Tool list() {
        return Tool.simple("sticker_list", "Returns your stickers with a description of each — "
                + "a sample from every installed pack plus your favourites and recent ones. "
                + "Use this before #sticker_send to pick one that fits the mood.", arguments -> {
                    // живые люди не выбирают стикер из «последних использованных» —
                    // они в голове держат все свои паки. Так и здесь: сэмпл из каждого
                    List<TdApi.Sticker> stickers = telegram.allStickersForChoice(PER_PACK);
                    if (stickers.isEmpty()) {
                        String packs = packsOfMine();
                        return packs.isEmpty()
                                ? "You have no saved stickers yet."
                                : "You have no stickers yet, but you have packs." + packs;
                    }
                    return describe(stickers) + packsOfMine();
                });
    }

    /**
     * Целый пак по ссылке. Присланный пак — обычный подарок в переписке,
     * и брать из него можно было бы только то, что человек прислал поштучно:
     * поиск по имени открывает весь набор разом.
     */
    public Tool pack() {
        return Tool.named("sticker_pack")
                .describedAs("Opens a whole sticker pack and keeps it: pass a t.me/addstickers/... link "
                        + "or just the pack name. Returns every sticker in it, ready for #sticker_send.")
                .requiredString("name", "Pack link or its short name")
                .build(arguments -> {
                    String name = arguments.path("name").asText("");
                    var found = telegram.stickerSet(name);
                    if (found.isEmpty()) {
                        return "There is no such sticker pack. Check the link or the name.";
                    }
                    TdApi.StickerSet set = found.get();
                    if (!set.isInstalled) {
                        // ставим себе: иначе пак живёт до перезапуска и в Telegram его не видно
                        telegram.installStickerSet(set.id);
                    }
                    log.info("Пак {} ({}) открыт, стикеров: {}", set.name, set.title, set.stickers.length);
                    List<TdApi.Sticker> shown = set.stickers.length > LIMIT
                            ? List.of(set.stickers).subList(0, LIMIT)
                            : List.of(set.stickers);
                    String tail = set.stickers.length > LIMIT
                            ? "\nFirst %d of %d stickers.".formatted(LIMIT, set.stickers.length)
                            : "";
                    return "Pack \"%s\" is yours now.\n%s%s".formatted(set.title, describe(shown), tail);
                });
    }

    /**
     * Список с описаниями. Описания берутся из кэша в памяти, а если стикер
     * ещё не описан — описываются параллельно, чтобы первый вызов не тормозил
     * весь чат на полминуты.
     */
    private String describe(List<TdApi.Sticker> stickers) {
        // те, что уже описаны, отдаются мгновенно; остальные — параллельно
        List<TdApi.Sticker> toDescribe = new java.util.ArrayList<>();
        for (TdApi.Sticker sticker : stickers) {
            if (!descriptionCache.containsKey(sticker.id)) {
                toDescribe.add(sticker);
            }
        }
        if (!toDescribe.isEmpty() && media != null) {
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(
                    Math.min(6, toDescribe.size()),
                    Thread.ofVirtual().name("raine-sticker-", 0).factory())) {
                List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (TdApi.Sticker sticker : toDescribe) {
                    futures.add(pool.submit(() -> {
                        String desc = media.describeSticker(sticker);
                        descriptionCache.put(sticker.id, desc == null ? "" : desc);
                    }));
                }
                for (java.util.concurrent.Future<?> f : futures) {
                    try {
                        // зрение ходит в сеть: без таймаута зависший запрос
                        // подвесил бы весь список стикеров, а с ним и ход
                        f.get(2, java.util.concurrent.TimeUnit.MINUTES);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (java.util.concurrent.TimeoutException e) {
                        f.cancel(true);
                        log.debug("Описание стикера не уложилось в 2 мин — пропускаю");
                    } catch (java.util.concurrent.ExecutionException e) {
                        // один стикер не описался — не повод ронять весь список
                        log.debug("Стикер не описался: {}", e.getMessage());
                    }
                }
            }
        }

        StringBuilder out = new StringBuilder("<stickers>\n");
        for (TdApi.Sticker sticker : stickers) {
            out.append("<sticker ref=\"").append(refs.refFor(sticker.id))
                    .append("\" sticker_id=\"").append(sticker.id)
                    .append("\" emoji=\"").append(sticker.emoji == null ? "" : sticker.emoji)
                    .append("\">");
            String desc = descriptionCache.getOrDefault(sticker.id, "");
            if (!desc.isBlank()) {
                out.append('\n').append(desc.strip()).append('\n');
            }
            out.append("</sticker>\n");
        }
        return out.append("</stickers>").toString();
    }

    /**
     * Имена своих паков идут следом за стикерами — без них она не знает,
     * что у неё вообще есть, и открывать ей нечего. Описания здесь не нужны:
     * содержимое покажет #sticker_pack, а список должен оставаться дешёвым.
     */
    private String packsOfMine() {
        List<TdApi.StickerSetInfo> sets = telegram.stickerSets();
        if (sets.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("\n<sticker_packs>\n");
        for (TdApi.StickerSetInfo set : sets) {
            out.append("<pack name=\"").append(set.name).append("\" title=\"").append(set.title)
                    .append("\" stickers=\"").append(set.size).append("\" />\n");
        }
        return out.append("</sticker_packs>\nOpen any of them with #sticker_pack.").toString();
    }

    /**
     * Установить себе весь пак, из которого пришёл чужой стикер. Когда
     * собеседник кидает классный стикер, живой человек часто забирает себе
     * весь набор, а не одну штуку.
     */
    public Tool savePack() {
        return Tool.named("sticker_save_pack")
                .describedAs("Installs the whole sticker pack that a received sticker belongs to. "
                        + "Use this when someone sent a sticker you really liked and you want "
                        + "the whole pack, not just one sticker.")
                .optionalInteger("ref", "Short sticker number from sticker_list (preferred)")
                .optionalString("sticker_id", "The sticker_id from sticker_list, if you have it")
                .build(arguments -> {
                    java.util.Optional<Telegram.StickerRef> sticker = resolve(arguments);
                    if (sticker.isEmpty()) {
                        return "I don't know that sticker. Use sticker_list to see yours.";
                    }
                    String packName = telegram.installPackBySticker(sticker.get().id());
                    if (packName.isEmpty()) {
                        return "Couldn't find the pack for that sticker, or it's already installed.";
                    }
                    log.info("Пак {} установлен по чужому стикеру", packName);
                    return "Pack \"%s\" installed. Use #sticker_pack with this name to see all stickers in it, "
                            .formatted(packName)
                            + "or pick one right away with #sticker_list.";
                });
    }

    /**
     * Стикер по короткому номеру или по настоящему id. Номер надёжнее:
     * длинный id модель иногда переписывает с ошибкой.
     */
    private java.util.Optional<Telegram.StickerRef> resolve(com.fasterxml.jackson.databind.JsonNode arguments) {
        long ref = ru.rainedev.raine.core.Numbers.longAt(arguments, "ref", 0);
        if (ref > 0 && ref <= Integer.MAX_VALUE) {
            java.util.OptionalLong id = refs.idFor((int) ref);
            if (id.isPresent()) {
                return telegram.findSticker(id.getAsLong());
            }
        }
        long stickerId = ru.rainedev.raine.core.Numbers.longAt(arguments, "sticker_id", 0);
        if (stickerId != 0) {
            return telegram.findSticker(stickerId);
        }
        return java.util.Optional.empty();
    }

    /** Понравившийся чужой стикер можно забрать себе. */
    public Tool save() {
        return Tool.named("sticker_save")
                .describedAs("Saves a sticker so you can use it later. Use this if you liked a sticker someone sent.")
                .optionalInteger("ref", "Short sticker number from sticker_list (preferred)")
                .optionalString("sticker_id", "The sticker_id from sticker_list, if you have it")
                .build(arguments -> {
                    java.util.Optional<Telegram.StickerRef> sticker = resolve(arguments);
                    if (sticker.isEmpty()) {
                        return "You have not seen that sticker. Use sticker_list, open a pack with "
                                + "sticker_pack, or save one you were sent.";
                    }
                    actions.saveSticker(sticker.get());
                    log.info("Стикер сохранён: ref={}", arguments.path("ref").asText(""));
                    return "Sticker saved.";
                });
    }

    /** Стикер вместо слов — иногда точнее любого текста. */
    public Tool send(long chatId) {
        return Tool.named("sticker_send")
                .describedAs("Sends one of your saved stickers. Call sticker_list first to see what you have.")
                .optionalInteger("ref", "Short sticker number from sticker_list (preferred)")
                .optionalString("sticker_id", "The sticker_id from sticker_list, if you have it")
                .optionalString("reply_to_message_id",
                        "Optional. Quote a specific message — a sticker in reply to something said earlier.")
                .optionalInteger("topic_id", "Forum topic ID; inferred from the reply when omitted")
                .build(arguments -> {
                    // круг общения проверяется и здесь: открыть чат — одно,
                    // а отправить в него — другое, и запрет должен работать в обоих
                    if (!allowed.test(chatId)) {
                        log.info("Стикер в чат {} вне круга общения не отправлен", chatId);
                        return "You cannot send anything to that chat.";
                    }
                    // отправить можно всё, что ей известно: избранное, недавнее,
                    // открытый пак, присланный только что стикер
                    java.util.Optional<Telegram.StickerRef> sticker = resolve(arguments);
                    if (sticker.isEmpty()) {
                        log.info("Стикер не найден (ref={}, id={}) — не отправляю",
                                arguments.path("ref").asText(""), arguments.path("sticker_id").asText(""));
                        return "You don't have this sticker. Call sticker_list to see yours, "
                                + "or sticker_pack to open a pack.";
                    }
                    MessageTarget target = MessageTarget.resolve(arguments, chatId, id -> telegram.message(chatId, id));
                    actions.sendStickerInTopic(chatId, sticker.get(), target.replyId(), target.topic());
                    log.info("Стикер отправлен в чат {} (ref={})", chatId, arguments.path("ref").asText(""));
                    return "Sticker sent.";
                });
    }
}
