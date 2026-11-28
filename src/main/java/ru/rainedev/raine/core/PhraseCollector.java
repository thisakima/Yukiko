package ru.rainedev.raine.core;

import it.tdlight.jni.TdApi;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Подбирает живые фразы из того, что пишут люди, — чтобы учиться манере
 * общения не из застывших правил, а из настоящей речи: из переписки
 * собеседников и из комментариев, которые она читает.
 * <p>
 * Сохраняет фразы с междометиями, смехом, сленгом, капсом, подколами,
 * оскорблениями и нежностями — всеми признаками живой речи и настоящих
 * отношений. Модель получает случайную выборку перед каждым ответом и
 * перенимает интонации, шутки, словечки, манеру подколов и то, как люди
 * друг к другу относятся.
 * <p>
 * Свои реплики в коллекцию не попадают: учиться надо у живых, а не у себя.
 */
public final class PhraseCollector {

    private static final Logger log = LoggerFactory.getLogger(PhraseCollector.class);

    /**
     * Сколько фраз хранить. Больше — коллекция медленнее читается и сильнее
     * шумит в промпте. Меньше — быстро вымывается и не отражает разнообразие.
     */
    private static final int MAX_PHRASES = 400;

    /** Сколько фраз подмешивать в промпт: больше — модель начинает повторять. */
    private static final int INJECT_COUNT = 20;

    /** Сколько держится одна выборка чужих фраз — ради кэша промпта. */
    private static final long SAMPLE_FRESHNESS_MS = 15 * 60 * 1000L;
    private volatile String sampleCache;
    private volatile long sampleAt;

    /** Короче — не фраза, длиннее — уже простыня, так не говорят. */
    private static final int MIN_PHRASE = 2;
    private static final int MAX_PHRASE = 200;

    private final Path file;
    private final long myId;
    private final java.util.function.LongSupplier clock;

    private final Deque<String> phrases = new ArrayDeque<>();

    public PhraseCollector(Path file, long myId) {
        this(file, myId, System::currentTimeMillis);
    }

    PhraseCollector(Path file, long myId, java.util.function.LongSupplier clock) {
        this.file = file;
        this.myId = myId;
        this.clock = java.util.Objects.requireNonNull(clock);
        load();
    }

    /** Разбирает входящее сообщение и, если фраза живая, кладёт в коллекцию. */
    public void observe(TdApi.Message message) {
        if (message.isOutgoing) {
            return;
        }
        if (message.senderId instanceof TdApi.MessageSenderUser user && user.userId == myId) {
            return;
        }
        if (!(message.content instanceof TdApi.MessageText text)) {
            return;
        }
        observeText(text.text.text);
    }

    /**
     * Кладёт в коллекцию любую живую фразу, откуда бы она ни пришла: чужой
     * комментарий под роликом, пост в чужом канале, чья-то подпись. Учиться
     * манере можно не только у собеседников — подростки в комментариях пишут
     * ровно так же, как в личке, только ещё свободнее.
     * <p>
     * Свои тексты сюда не скармливают: учиться надо у живых людей, а не у себя.
     */
    public void observeText(String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String phrase = raw.strip();
        if (phrase.length() < MIN_PHRASE || phrase.length() > MAX_PHRASE) {
            return;
        }
        if (!isAlive(phrase)) {
            return;
        }
        synchronized (phrases) {
            phrases.addLast(phrase);
            while (phrases.size() > MAX_PHRASES) {
                phrases.removeFirst();
            }
        }
        // Keep a non-empty sample stable until its normal expiry. Invalidating
        // on every message reshuffles the prompt and reduces prefix-cache reuse.
        // An empty sample is refreshed immediately when the first phrase arrives.
        synchronized (this) {
            if ("".equals(sampleCache)) sampleCache = null;
        }
        persist();
    }

    /**
     * Случайная выборка для подмешивания в промпт. Пустая строка, если
     * коллекция пуста или нечего показать.
     * <p>
     * Выборка держится несколько минут: иначе каждый момент в промпт попадал
     * бы новый случайный набор, и кэш провайдера сбрасывался бы на этом блоке
     * (а вместе с ним — на всём, что идёт ниже). Менять чужие фразы раз в
     * четверть часа достаточно: манере учатся постепенно.
     */
    public synchronized String sample() {
        long now = clock.getAsLong();
        String cached = sampleCache;
        if (cached != null && now - sampleAt < SAMPLE_FRESHNESS_MS) {
            return cached;
        }
        String fresh = buildSample();
        sampleCache = fresh;
        sampleAt = now;
        return fresh;
    }

    private String buildSample() {
        String[] snapshot;
        synchronized (phrases) {
            if (phrases.isEmpty()) {
                return "";
            }
            snapshot = phrases.toArray(new String[0]);
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        StringBuilder out = new StringBuilder();
        int count = Math.min(INJECT_COUNT, snapshot.length);
        java.util.Set<Integer> picked = new java.util.HashSet<>();
        while (picked.size() < count && picked.size() < snapshot.length) {
            picked.add(rnd.nextInt(snapshot.length));
        }
        for (int idx : picked) {
            out.append("- ").append(snapshot[idx]).append('\n');
        }
        return out.toString();
    }

    /**
     * Признаки живой речи: смех, капс, междометия, сленг, подколы, ругательства,
     * нежности, эмоциональная пунктуация.
     * Нейтральные информационные факты («Сегодня ожидается небольшой дождь»)
     * в коллекцию не попадают — им учиться нечему.
     */
    private static boolean isAlive(String phrase) {
        String low = phrase.toLowerCase();

        // Слишком длинные простыни или шаблонные конструкции — не живой чат
        if (phrase.length() > 250) return false;
        if (low.contains("во-первых") || low.contains("во-вторых") || low.contains("следует отметить")
                || low.contains("стоит отметить") || low.contains("в контексте") || low.contains("разумеется")
                || low.contains("подробный анализ") || low.contains("в целом") || low.contains("как правило")) {
            return false;
        }
        if (phrase.contains(";") || phrase.contains("—")) return false;

        // Отсеиваем любые следы ботов, ИИ и служебных сообщений других ботов в чатах
        if (low.contains("искусственный интеллект") || low.contains("виртуальная личность")
                || low.contains("как языковая модель") || low.contains("как ии") || low.contains("нейросеть")
                || low.contains("нейронка") || low.contains("модель") || low.contains("помочь тебе")
                || low.contains("могу помочь") || low.contains("давай помогу") || low.contains("модерации")
                || low.contains("ads:") || low.contains("бот создан") || low.contains("физического тела")) {
            return false;
        }

        // Смех — всегда живое
        if (low.contains("ахах") || low.contains("хаха") || low.contains("лол")
                || low.contains("ору") || low.contains("кек") || low.contains("рофл")
                || low.contains("xd") || low.contains("ыыы") || low.contains("угх")
                || low.contains("хха") || low.contains("вжаха") || low.contains("ахва")) {
            return true;
        }

        // Капс — эмоциональный акцент
        int upper = 0;
        for (int i = 0; i < phrase.length(); i++) {
            if (Character.isUpperCase(phrase.charAt(i))) upper++;
        }
        if (phrase.length() > 3 && upper * 3 > phrase.length()) return true;

        // Междометия в начале реплики
        String[] startingInterjections = {
                "блин", "бля", "пизд", "охуеть", "капец", "ебать", "ёй", "ой ", "ой,",
                "ну ", "ну,", "чё ", "че ", "хз", "пон", "ага", "мда", "крч", "кст", "щас"
        };
        for (String start : startingInterjections) {
            if (low.startsWith(start)) return true;
        }

        // Сленг и интернет-лексика
        String[] slangWords = {
                "кринж", "вайб", "имб", "база", "защквар", "жиза", "слэй", "мог",
                "аура", "тильт", "риза", "скуф", "альтушка", "краш", "чилить",
                "тюбик", "масик", "читер", "дошик", "рофл", "по приколу", "сигма"
        };
        for (String s : slangWords) {
            if (low.contains(s)) return true;
        }

        // Эмоциональная пунктуация и растянутые буквы
        if (phrase.contains("!!!") || phrase.contains("???") || phrase.contains("…")
                || phrase.matches(".*([а-яА-Я])\\1{2,}.*")) {
            return true;
        }

        // Подколы, перепалки, оскорбления, мат и нежности
        String[] expressiveWords = {
                "дурак", "даун", "дебил", "идиот", "придурок", "кончен", "тупой", "тупая",
                "еблан", "долбоёб", "долбаеб", "ебень", "хуйло", "мудак", "клоун", "дегенерат",
                "чмо", "лох", "отброс", "заебал", "заебись", "отвали", "пошёл ты", "пошел ты",
                "сам ты", "иди нахуй", "умри", "сдохни", "убейся", "повесься", "выпились",
                "ненавижу", "бесишь", "достал", "позор", "обожаю", "люблю тебя", "скучаю",
                "солныш", "зая", "зайка", "котёнок", "милый", "милая", "красав", "лучший", "лучшая"
        };
        for (String exp : expressiveWords) {
            if (low.contains(exp)) return true;
        }

        return false;
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String phrase = line.strip();
                if (!phrase.isEmpty()) {
                    synchronized (phrases) {
                        phrases.addLast(phrase);
                        while (phrases.size() > MAX_PHRASES) {
                            phrases.removeFirst();
                        }
                    }
                }
            }
            log.info("Загружено фраз из {}: {}", file, phrases.size());
        } catch (IOException e) {
            log.warn("Не удалось прочитать {}: {}", file, e.getMessage());
        }
    }

    private void persist() {
        try {
            Files.createDirectories(file.getParent());
            StringBuilder out = new StringBuilder();
            synchronized (phrases) {
                for (String phrase : phrases) {
                    out.append(phrase).append('\n');
                }
            }
            ru.rainedev.raine.storage.AtomicFiles.writeString(file, out.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось сохранить фразы", e);
        }
    }
}
