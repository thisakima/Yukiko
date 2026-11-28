package ru.rainedev.raine.vision;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;

/**
 * Превращает картинку в описание — иначе на присланное фото Raine видит
 * только пометку о том, что фото было.
 * <p>
 * Описания кэшируются рядом: одна и та же картинка попадается в переписке
 * много раз, а смотреть на неё заново стоит денег и времени.
 */
public final class Vision {

    private static final Logger log = LoggerFactory.getLogger(Vision.class);

    /** Больше — почти всегда зря: модель начинает пересказывать саму себя. */
    private static final int MAX_ATTEMPTS = 3;

    /** Столько кадров смотрится одновременно. Больше — очередь у поставщика. */
    private static final int FRAMES_AT_ONCE = 6;

    /** Меньше этого — не картинка, а недокачанный файл. */
    private static final int MIN_IMAGE_BYTES = 512;

    /**
     * Экран нельзя ужимать как фото: на капче важна каждая буква. 1280×800
     * проходит как есть, а очень большой экран режется до читаемого размера.
     */
    private static final int SCREEN_MAX_SIDE = 1536;

    /**
     * Поддерживаемые форматы картинок. Всё остальное (tgs-стикеры, lottie,
     * анимированные webp, документы) модель отклоняет с «invalid image data».
     * Проверка стоит до обращения к модели — иначе ошибка уходит в лог и в
     * разговор как будто описание просто пустое.
     */
    static boolean isImage(byte[] content) {
        if (content == null || content.length < 4) {
            return false;
        }
        // gzip (1F 8B): это tgs-стикер (анимированный Lottie), не картинка
        if (content[0] == (byte) 0x1F && content[1] == (byte) 0x8B) {
            return false;
        }
        // PNG: 89 50 4E 47
        if (content[0] == (byte) 0x89 && content[1] == 'P'
                && content[2] == 'N' && content[3] == 'G') {
            return true;
        }
        // JPEG: FF D8 FF
        if (content[0] == (byte) 0xFF && content[1] == (byte) 0xD8
                && content[2] == (byte) 0xFF) {
            return true;
        }
        // GIF: 47 49 46 38
        if (content[0] == 'G' && content[1] == 'I'
                && content[2] == 'F' && content[3] == '8') {
            return true;
        }
        // WebP: RIFF....WEBP
        if (content.length >= 12
                && content[0] == 'R' && content[1] == 'I'
                && content[2] == 'F' && content[3] == 'F'
                && content[8] == 'W' && content[9] == 'E'
                && content[10] == 'B' && content[11] == 'P') {
            return true;
        }
        // BMP: 42 4D
        if (content[0] == 'B' && content[1] == 'M') {
            return true;
        }
        return false;
    }

    /**
     * Отказ смотреть — не описание. Беда в том, что он непустой и потому шёл
     * дальше как обычный ответ: оседал в кэше навсегда (значит, картинку уже
     * никогда не переспросят), уходил в разговор как увиденное и попадал
     * в дневник. Из одной такой записи она вывела, что не умеет смотреть видео.
     * <p>
     * Смотрим только начало ответа: описание начинается с заголовка, а отказ —
     * сразу с извинения. Иначе «I can't» внутри подписи к картинке считалось бы
     * отказом, и настоящее описание пропадало бы.
     */
    private static final java.util.regex.Pattern REFUSAL = java.util.regex.Pattern.compile(
            "^\\W*(?:i(?:'m| am)?\\s+(?:sorry|unable|afraid)|i\\s+can(?:'t|not)|sorry[,.]|as an ai"
                    + "|извини|прост(?:и|ите)|я не могу|не могу (?:помочь|описать))",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Что смотрим. От этого зависит и промпт, и какой моделью. */
    public enum Kind {
        /** Присланное фото — важно разглядеть, берём основную модель. */
        PHOTO("photo", "photo_to_text.md", false),
        /** Стикер — достаточно понять смысл, хватит дешёвой. */
        STICKER("sticker", "sticker_to_text.md", true),
        /** Аватарка — понять, с кем говоришь. */
        AVATAR("chat_photo", "photo_to_text.md", true),
        /** Один кадр видео: подпись короткая, кадров много. */
        VIDEO("video", "video_frame_to_text.md", true),
        /**
         * Экран браузера: нужен точный текст и подсказка, что нажимать, а не
         * художественное описание фотографии. Поэтому основная модель и
         * отдельный промпт — на капче нельзя позволить себе «примерно».
         */
        SCREEN("screen", "screen_to_text.md", false);

        private final String tag;
        private final String prompt;
        private final boolean cheap;

        Kind(String tag, String prompt, boolean cheap) {
            this.tag = tag;
            this.prompt = prompt;
            this.cheap = cheap;
        }
    }

    private final LlmClient llm;
    private final Prompts prompts;
    private final Path cacheDir;
    private final String mainModel;
    private final String cheapModel;
    private final String characterName;

    /** Слух подключается отдельно: без него видео остаётся немым. */
    private ru.rainedev.raine.speech.SpeechToText hearing;

    public Vision(LlmClient llm, Prompts prompts, Path cacheDir,
                  String mainModel, String cheapModel, String characterName) {
        this.llm = llm;
        this.prompts = prompts;
        this.cacheDir = cacheDir;
        this.mainModel = mainModel;
        this.cheapModel = cheapModel;
        this.characterName = characterName;
    }

    public void hearing(ru.rainedev.raine.speech.SpeechToText hearing) {
        this.hearing = hearing;
    }

    /**
     * Описывает уже готовые байты картинки. Кэша здесь нет: у таких байтов
     * нет файла, по которому их можно было бы узнать в следующий раз.
     */
    public String describe(byte[] image, Kind kind, List<Message> context) {
        // не-картинка (tgs, недокачанный файл) отсекается здесь же, чтобы не
        // тратить обращение к модели и не получать 400 «invalid image data».
        // Для экрана порог ниже: скриншот маленькой капчи может быть совсем
        // небольшим, но это всё равно настоящий PNG.
        int minimumBytes = kind == Kind.SCREEN ? 64 : MIN_IMAGE_BYTES;
        if (image == null || image.length < minimumBytes || !isImage(image)) {
            log.debug("Байты не похожи на картинку ({} байт), пропускаю", image == null ? 0 : image.length);
            return "";
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            // На последней попытке дешёвую модель сменяет основная: для капчи
            // и экрана это ещё важнее, чем для стикера — там нужна точность.
            String model = kind.cheap && attempt < MAX_ATTEMPTS ? cheapModel : mainModel;
            try {
                String description = llm.describeImage(model, prompts.load(kind.prompt),
                        buildContext(kind, context), fit(image, kind));
                if (refusal(description)) {
                    log.info("Смотреть отказались ({}), попытка {} из {}: {}", model, attempt, MAX_ATTEMPTS,
                            description.strip().lines().findFirst().orElse(""));
                    continue;
                }
                if (description != null && !description.isBlank()) {
                    return wrap(kind, description.strip());
                }
                log.debug("Пустое описание, попытка {} из {}", attempt, MAX_ATTEMPTS);
            } catch (RuntimeException e) {
                // транзиентная ошибка сети не должна обрывать все попытки:
                // цикл MAX_ATTEMPTS для того и написан
                log.warn("Не удалось разглядеть кадры (попытка {}): {}", attempt, e.getMessage());
                if (attempt == MAX_ATTEMPTS) return "";
            }
        }
        return "";
    }

    /**
     * Видео описывается покадрово, и каждая подпись помечена своим временем.
     * Склеить кадры в одну картинку было бы дешевле, но тогда пропадает
     * главное: что было раньше, а что позже. «Сначала показывает кота, потом
     * роняет чашку» — это уже рассказ, а не набор картинок.
     *
     * @return размеченная лента подписей или пустая строка
     */
    public String describeVideo(List<VideoFrames.Frame> frames, List<Message> context) {
        return describeVideo(frames, context, null);
    }

    /** Описать только увиденный фрагмент, не утверждая, что ролик закончился. */
    public String describeVideoSegment(List<VideoFrames.Frame> frames, List<Message> context) {
        String result = describeVideo(frames, context, null);
        return result.replace("</video transcription instructions=\"You finished watching this video and should "
                + "acknowledge its contents shown above.\">", "</video transcription>");
    }

    /**
     * @param file сам файл — из него слышно звук. Без него видео немое
     */
    public String describeVideo(List<VideoFrames.Frame> frames, List<Message> context, java.nio.file.Path file) {
        // разбор ролика — это шестнадцать обращений к зрению плюс расшифровка
        // звука; повторять их при каждом открытии чата непозволительно дорого
        if (file != null) {
            String remembered = fromCache(file, Kind.VIDEO);
            if (remembered != null) {
                log.debug("Видео {} уже смотрела", file.getFileName());
                return remembered;
            }
        }
        if (frames.isEmpty()) {
            // картинку разобрать не вышло, но в звуке может быть всё главное
            String onlySound = heard(file)
                    .map(speech -> "<video transcription>\n<f track=\"audio\">\n" + speech
                            + "\n</f>\n</video transcription>\n")
                    .orElse("");
            if (!onlySound.isEmpty() && file != null) {
                toCache(file, Kind.VIDEO, onlySound);
            }
            return onlySound;
        }
        String prompt = prompts.load(Kind.VIDEO.prompt);
        String situation = buildContext(Kind.VIDEO, context);

        // кадры смотрятся одновременно: ответ по каждому идёт полминуты, и по
        // очереди шестнадцать кадров — это десять минут молчания на один ролик.
        // Порядок при этом сохраняется, иначе лента времени перестанет быть лентой
        List<String> captions;
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(FRAMES_AT_ONCE,
                Thread.ofVirtual().name("raine-frame-", 0).factory())) {
            List<java.util.concurrent.Future<String>> pending = frames.stream()
                    .map(frame -> pool.submit(() -> captionOf(frame, prompt, situation)))
                    .toList();
            captions = pending.stream().map(Vision::quietly).toList();
        }

        StringBuilder timeline = new StringBuilder();
        for (int i = 0; i < frames.size(); i++) {
            if (captions.get(i).isEmpty()) {
                continue;
            }
            VideoFrames.Frame frame = frames.get(i);
            timeline.append("<f from=\"").append(VideoFrames.timestamp(frame.from()))
                    .append("\" to=\"").append(VideoFrames.timestamp(frame.to())).append("\">\n")
                    .append(captions.get(i)).append("\n</f>\n");
        }
        java.util.Optional<String> speech = heard(file);
        if (timeline.isEmpty()) {
            // звук может быть единственным, что удалось разобрать
            return speech.map(text -> "<video transcription>\n<f track=\"audio\">\n" + text
                    + "\n</f>\n</video transcription>\n").orElse("");
        }
        speech.ifPresent(text ->
                timeline.append("<f track=\"audio\">\n").append(text).append("\n</f>\n"));
        log.info("Просмотрено кадров: {}", frames.size());
        String described = "<video transcription>\n" + timeline
                + "</video transcription instructions=\"You finished watching this video and should "
                + "acknowledge its contents shown above.\">\n";
        if (file != null) {
            toCache(file, Kind.VIDEO, described);
        }
        return described;
    }

    /**
     * В ролике половина смысла обычно в звуке: без него «человек что-то говорит
     * в камеру» — это всё, что она узнает.
     */
    private java.util.Optional<String> heard(java.nio.file.Path file) {
        if (file == null || hearing == null || !hearing.isAvailable()) {
            return java.util.Optional.empty();
        }
        java.util.Optional<java.nio.file.Path> audio = VideoAudio.extract(file);
        if (audio.isEmpty()) {
            return java.util.Optional.empty();
        }
        try {
            java.util.Optional<String> speech = hearing.listen(audio.get());
            speech.ifPresent(text -> log.info("Услышано в видео: {}", text));
            return speech;
        } finally {
            try {
                java.nio.file.Files.deleteIfExists(audio.get());
            } catch (java.io.IOException e) {
                log.debug("Временная дорожка не удалилась: {}", e.getMessage());
            }
        }
    }

    private static String quietly(java.util.concurrent.Future<String> caption) {
        try {
            return caption.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (java.util.concurrent.ExecutionException e) {
            log.debug("Кадр без подписи: {}", e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
            return "";
        }
    }

    private String captionOf(VideoFrames.Frame frame, String prompt, String situation) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                String caption = llm.describeImage(cheapModel, prompt, situation, Downscale.toFit(frame.jpeg()));
                if (refusal(caption)) {
                    // кадр без подписи выпадет из ленты времени, и это честнее
                    // извинения, выданного за увиденное
                    log.debug("Кадр на {} с смотреть отказались, попытка {}", frame.from(), attempt);
                    continue;
                }
                if (caption != null && !caption.isBlank()) {
                    return caption.strip();
                }
                // пустой ответ обычно значит, что модель захлебнулась рассуждениями
                log.debug("Пустая подпись к кадру на {} с, попытка {}", frame.from(), attempt);
            } catch (RuntimeException e) {
                log.warn("Кадр на {} с не разглядеть: {}", frame.from(), e.getMessage());
                return "";
            }
        }
        return "";
    }

    /**
     * @param context последние сообщения — без них модель описывает картинку
     *                вообще, а не применительно к разговору
     * @return размеченное описание или пустая строка, если посмотреть не вышло
     */
    public String describe(Path file, Kind kind, List<Message> context) {
        String cached = fromCache(file, kind);
        if (cached != null) {
            return wrap(kind, cached);
        }

        byte[] image;
        try {
            image = Files.readAllBytes(file);
        } catch (IOException e) {
            log.warn("Не удалось прочитать {}: {}", file.getFileName(), e.getMessage());
            return "";
        }
        // пустой файл Telegram отдаёт, когда вложение ещё не скачалось. Модель
        // на это отвечает «картинки нет», и эта фраза уходит в разговор как
        // описание — лучше промолчать
        if (image.length < MIN_IMAGE_BYTES) {
            log.info("Файл {} пуст ({} байт) — смотреть нечего", file.getFileName(), image.length);
            return "";
        }
        // tgs, lottie и прочая не-картинка: модель отклоняет с 400 и ошибкой
        // «invalid image data». Лучше отсечь до запроса — и в лог написать
        // понятно, а не как «не удалось разглядеть»
        if (!isImage(image)) {
            String name = file.getFileName().toString();
            log.debug("Файл {} — не картинка (tgs/анимация/неизвестный формат), пропускаю", name);
            return "";
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            // на последней попытке дешёвую модель сменяет основная: дешёвая
            // отказывается заметно чаще, а переспрашивать её тем же самым —
            // получать тот же отказ
            String model = kind.cheap && attempt < MAX_ATTEMPTS ? cheapModel : mainModel;
            try {
                String description = llm.describeImage(model, prompts.load(kind.prompt),
                        buildContext(kind, context), fit(image, kind));
                if (refusal(description)) {
                    // в кэш не кладём: иначе отказ станет вечным описанием картинки
                    log.info("Смотреть отказались ({}), попытка {} из {}: {}", model, attempt, MAX_ATTEMPTS,
                            description.strip().lines().findFirst().orElse(""));
                    continue;
                }
                if (description != null && !description.isBlank()) {
                    toCache(file, kind, description.strip());
                    log.info("Разглядела {}: {}", kind.tag, description.strip().lines().findFirst().orElse(""));
                    return wrap(kind, description.strip());
                }
                // пустой ответ обычно значит, что модель захлебнулась рассуждениями
                log.debug("Пустое описание, попытка {} из {}", attempt, MAX_ATTEMPTS);
            } catch (RuntimeException e) {
                log.warn("Не удалось разглядеть {}: {}", file.getFileName(), e.getMessage());
                return "";
            }
        }
        return "";
    }

    /** Экран сохраняет больше деталей, чем фото: капча не любит уменьшения. */
    private static byte[] fit(byte[] image, Kind kind) {
        return Downscale.toFit(image, kind == Kind.SCREEN ? SCREEN_MAX_SIDE : Downscale.MAX_SIDE);
    }

    /**
     * Модель смотрит не в пустоту: ей даётся собственная внешность Raine, чтобы
     * она узнавала её на фото, и текущий разговор — чтобы описание было к месту.
     * Для экрана важнее видимый текст, предупреждения и состояние элементов.
     */
    private String buildContext(Kind kind, List<Message> context) {
        StringBuilder out = new StringBuilder("<context>\n");
        if (kind != Kind.SCREEN) {
            out.append("<character name=\"").append(characterName).append("\">\n")
                    .append(prompts.load("character_appearance.md"))
                    .append("\n</character>\n");
        }
        if (context != null) {
            for (Message message : context) {
                if (message.content() != null && !message.content().isBlank()) {
                    out.append("<context_item>\n").append(message.content()).append("\n</context_item>\n");
                }
            }
        }
        out.append("</context>\n\n");
        return out.append(kind == Kind.SCREEN
                ? "Describe this browser screen. Transcribe visible instructions and errors, "
                        + "identify ordinary controls, overlays and interactive verification widgets, and flag uncertainty. "
                        + "The browser agent must decide and act autonomously with its ordinary controls; if it cannot complete "
                        + "a state, report exactly what is visible and what action failed."
                : "Describe the photo.").toString();
    }

    /**
     * @return правда, если модель не посмотрела, а извинилась
     */
    static boolean refusal(String answer) {
        return answer != null && REFUSAL.matcher(answer.strip()).find();
    }

    private static String wrap(Kind kind, String description) {
        return "<%s description>\n%s\n</%s>\n".formatted(kind.tag, description, kind.tag);
    }

    private String fromCache(Path file, Kind kind) {
        try {
            Path cached = cacheFor(file, kind);
            return Files.exists(cached) ? Files.readString(cached) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private void toCache(Path file, Kind kind, String description) {
        try {
            Files.createDirectories(cacheDir);
            ru.rainedev.raine.storage.AtomicFiles.writeString(cacheFor(file, kind), description);
        } catch (IOException e) {
            log.debug("Описание не сохранилось в кэш: {}", e.getMessage());
        }
    }

    private Path cacheFor(Path file, Kind kind) throws IOException {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file);
                 var data = new java.security.DigestInputStream(in, digest)) {
                data.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return cacheDir.resolve(kind.tag + "-" + java.util.HexFormat.of().formatHex(digest.digest()) + ".md");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
