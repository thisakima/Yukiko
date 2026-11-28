package ru.rainedev.raine.image;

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
 * Делает снимок по пожеланию: превращает его в задание для рисующей модели,
 * получает картинку и сам решает, годится ли она.
 * <p>
 * Проверка нужна потому, что рисующие модели регулярно выдают лишние пальцы
 * и сломанные позы. Отправить такое — хуже, чем не отправить ничего.
 */
public final class ImageGenerator {

    private static final Logger log = LoggerFactory.getLogger(ImageGenerator.class);

    /**
     * Промпт-инженер лежит в файлах рядом с остальными промптами: его правят
     * без пересборки, как и всё остальное.
     * <p>
     * Два варианта: для чекпойнтов Stable Diffusion — теги с весами, для
     * grok-imagine и прочих шлюзов — связное описание кадра. Разница в
     * качестве заметная: развёрнутое описание со светом, оптикой и цветом
     * выходит сильно ближе к тому, что выдаёт сама ChatGPT.
     */
    private static final String ENGINEER_NATURAL = "prompt_engineer.md";
    private static final String ENGINEER_KEYWORDS = "prompt_engineer_sd.md";

    /** The image model always receives the same physical traits for shots of the character. */
    private static final String IDENTITY_FILE = "photo_identity.md";

    /**
     * Единый источник рисовки. Раздел «Style anchor» без изменений идёт
     * в начало запроса, независимо от текста, который составил инженер.
     */
    private static final String STYLE_FILE = "photo_style.md";
    private static final String STYLE_ANCHOR_HEADER = "# Style anchor";

    /**
     * Сколько слов допустимо в задании. У чекпойнта длинный промпт размывает
     * облик, у шлюзов наоборот — детали работают в плюс.
     */
    private static final int MAX_KEYWORD_WORDS = 80;
    private static final int MAX_NATURAL_WORDS = 240;

    private static final String QUALITY_GATE = """
            You are an image quality gate.

            You will be shown an image generated from a description and a character appearance.
            Decide whether it is good enough to send to a real person as a photo.
            Judge it the way a person glancing at a photo would: obvious defects matter, subtle ones do not.
            Each rejection costs another expensive generation, so reject only for real problems.

            Reject the image if ANY of these is true:
            - a body part is clearly malformed, missing, duplicated, fused or impossibly placed (six fingers,
              two heads, an arm from the wrong place). Mild foreshortening or a hand partly out of frame is NOT
              a defect;
            - the character is clearly someone else: hair colour or length, eye colour, face or age visibly
              disagree with the description;
            - a clearly visible part of the saved outfit or accessories is different (not merely out of frame);
            - the rendering visibly changes medium, e.g. realistic photograph, 3D model, or flat cartoon instead of the required softly shaded anime illustration;
            - the scene is nonsensical: floating in mid-air, melting objects, duplicated people;
            - the image is badly degraded: heavy blur over the subject, garbled textures, obvious artifacts;
            - the image ignores the requested subject entirely.

            Important:
            - Judge technical quality, identity, style and continuity.
            - An awkward selfie arm, background clutter, imperfect light or slightly odd framing are ACCEPTABLE.
              Real photos are not perfect.
            - If you are unsure about something, treat it as acceptable.
            - Fixed identity, rendering style and saved outfit override conflicting shot details.
            - If the shot does not include the character, don't demand her identity or outfit.
            - The character must read as an adult.

            Answer with exactly two lines:
            VERDICT: OK or REJECT
            FEEDBACK: <what to change, one sentence>""";

    /** Не убирается ни при каких настройках. */
    private static final String HARD_NEGATIVE = "child, kid, teen, loli, shota";

    /**
     * Тот же запрет, но без терминов, на которые спотыкаются фильтры
     * контент-шлюзов: у аниме-чекпойнтов эти слова обязательны, а шлюз
     * вместо картинки отвечает отказом.
     */
    private static final String HARD_NEGATIVE_SAFE = "child, kid, teenager, young";

    /** Столько раз просим модель укоротить задание, прежде чем обрезать самим. */
    private static final int SHORTEN_ATTEMPTS = 2;

    private final ImageClient horde;
    private final LlmClient llm;
    private final Prompts prompts;
    private final Path gallery;
    private final String characterName;
    private final String visionModel;
    private final int maxTrials;

    /**
     * Съёмка идёт одна за раз. Очередь бывает занята десятками минут, и без
     * этого запрета она, не дождавшись, запускает вторую работу поверх первой:
     * оба задания стоят очков, а нужен один снимок.
     */
    private final java.util.concurrent.atomic.AtomicBoolean busy =
            new java.util.concurrent.atomic.AtomicBoolean();

    public ImageGenerator(ImageClient horde, LlmClient llm, Prompts prompts, Path gallery,
                          String characterName, String visionModel, int maxTrials) {
        this.horde = horde;
        this.llm = llm;
        this.prompts = prompts;
        this.gallery = gallery;
        this.characterName = characterName;
        this.visionModel = visionModel;
        this.maxTrials = Math.max(1, maxTrials);
    }

    public boolean isAvailable() {
        return horde.isAvailable();
    }

    private record Prompt(String positive, String negative) {}

    /** Immutable snapshot: changing outfits while rendering never changes a queued shot. */
    public record Shot(String wish, boolean selfInFrame, String outfit) {
        public Shot {
            java.util.Objects.requireNonNull(wish);
            java.util.Objects.requireNonNull(outfit);
        }
    }

    private record Look(String anchor, String identity, String engineer) {}

    public boolean isBusy() {
        return busy.get();
    }

    /**
     * Снимает в фоне. Ожидание в очереди доходит до часа, и держать ради этого
     * весь разговор нельзя: пока рисуется, она должна жить обычной жизнью.
     *
     * @param onReady   вызовется с готовым файлом
     * @param onFailure вызовется с причиной, если не вышло
     * @return false, если съёмка уже идёт
     */
    public boolean takeInBackground(String wish, java.util.function.Consumer<Path> onReady,
                                    java.util.function.Consumer<String> onFailure) {
        return takeInBackground(new Shot(wish, false, ""), onReady, onFailure);
    }

    public boolean takeInBackground(Shot shot, java.util.function.Consumer<Path> onReady,
                                    java.util.function.Consumer<String> onFailure) {
        if (!busy.compareAndSet(false, true)) {
            return false;
        }
        Thread.ofVirtual().name("raine-camera").start(() -> {
            Path file;
            try {
                file = take(shot);
            } catch (RuntimeException | Error e) {
                // Error тоже обязан отпустить busy: иначе OOM в генерации
                // навсегда запирал бы камеру до рестарта процесса
                log.warn("Снимок не получился: {}", e.getMessage());
                try {
                    onFailure.accept(e.getMessage());
                } finally {
                    busy.set(false);
                }
                return;
            }
            // колбэк отдельно от генерации: его сбой не значит, что снимок не вышел
            try {
                onReady.accept(file);
            } catch (RuntimeException e) {
                log.warn("Снимок готов, но обработчик упал: {}", e.getMessage());
            } finally {
                busy.set(false);
            }
        });
        return true;
    }

    /** @return файл в галерее */
    public Path take(Shot shot) {
        // прямой вызов тоже обязан ждать освобождения: без флага параллельная
        // съёмка обходила бы CAS-защиту takeInBackground
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("A photo is already being taken; wait for it to finish.");
        }
        try {
            return takeUnlocked(shot);
        } finally {
            busy.set(false);
        }
    }

    private Path takeUnlocked(Shot shot) {
        if (shot.selfInFrame() && shot.outfit().isBlank()) throw new IllegalArgumentException("Save your outfit first.");
        String style = prompts.load(STYLE_FILE);
        String identity = shot.selfInFrame() ? prompts.load(IDENTITY_FILE) : "";
        Look look = new Look(styleAnchor(style), identity, engineerPrompt().replace("%d", String.valueOf(maxPromptWords())));
        Prompt prompt = engineer(shot, look, "", null);
        String firstFeedback = "";

        // изредка задание переписывается с нуля: если правки завели не туда,
        // выбраться из этого места удобнее заново
        int restartEvery = Math.max(2, (int) Math.round(Math.sqrt(maxTrials)));

        for (int trial = 1; trial <= maxTrials; trial++) {
            log.info("Снимок, попытка {}: {}", trial, prompt.positive());
            byte[] image;
            try {
                image = horde.generate(prompt.positive(), prompt.negative(),
                        768, 1024, 5.5, 30, shot.selfInFrame());
            } catch (RuntimeException e) {
                log.warn("Снимок не получился: {}", e.getMessage());
                if (trial == maxTrials || Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                continue;
            }

            String verdict = assess(image, shot.wish(), fixedPrompt(shot, look));
            if (verdict.isEmpty()) {
                return save(image);
            }
            log.info("Снимок забракован: {}", verdict);
            if (firstFeedback.isEmpty()) {
                // в сообщении о неудаче приводится первый отзыв: он ближе
                // к исходному пожеланию и понятнее говорит, что не так
                firstFeedback = verdict;
            }
            if (trial < maxTrials) {
                prompt = engineer(shot, look, verdict, trial % restartEvery == 0 ? null : prompt);
            }
        }
        throw new IllegalStateException("Не вышло сделать удачный снимок: " + firstFeedback
                + ". Попробуй описать снимок короче.");
    }

    /** Ответы, которыми модель отказывается смотреть, а не оценивает. */
    private static final List<String> REFUSALS = List.of(
            "i'm sorry", "i am sorry", "can't assist", "cannot assist", "can't help", "cannot help",
            "unable to assist", "i can't provide", "i cannot provide", "не могу помочь",
            "не могу выполнить", "не могу описать");

    static boolean isRefusal(String verdict) {
        String lower = verdict == null ? "" : verdict.toLowerCase();
        return REFUSALS.stream().anyMatch(lower::contains);
    }

    /** Ключевые слова с весами — синтаксис чекпойнтов. Для шлюзов не годится. */
    private static final String BASE_NEGATIVE = "(text:2), (signature:2), watermark, deformed hands, extra fingers";

    /** Естественный текст — та же мысль, но без скобочек и весов. */
    private static final String BASE_NEGATIVE_NATURAL =
            "3D render, photorealistic, photograph, CGI, western comic style, oil painting, "
                    + "text, signature, watermark, deformed hands, extra fingers";

    /**
     * Хвост стиля, который дословно уходит в рисующую модель. Берётся из
     * файла стиля, чтобы правка внешнего вида не требовала пересборки.
     */
    private static String styleAnchor(String style) {
        int at = style.indexOf(STYLE_ANCHOR_HEADER);
        String anchor = at < 0 ? "" : style.substring(at + STYLE_ANCHOR_HEADER.length()).strip();
        if (anchor.isBlank()) throw new IllegalStateException("Missing # Style anchor in " + STYLE_FILE);
        return anchor;
    }

    /**
     * Какой стиль промпта понимает модель: теги с весами или связный текст.
     * Резкость, с которой это надо учитывать, большая: шлюз на теги отвечает
     * «masterpiece, 8k»-магией, которая для него ничего не значит.
     */
    private boolean keywordStyle() {
        return horde.wantsKeywordPrompt();
    }

    private int maxPromptWords() {
        return keywordStyle() ? MAX_KEYWORD_WORDS : MAX_NATURAL_WORDS;
    }

    /** Промпт-инженер, загруженный с диска — правится без пересборки. */
    private String engineerPrompt() {
        try {
            return prompts.load(keywordStyle() ? ENGINEER_KEYWORDS : ENGINEER_NATURAL);
        } catch (RuntimeException e) {
            // файл мог не долететь при обновлении — берём встроенный минимум,
            // чтобы съёмка работала всегда
            log.warn("Не удалось загрузить промпт-инженера, беру встроенный: {}", e.getMessage());
            return keywordStyle()
                    ? "You are a Stable Diffusion prompt engineer. Output two lines:\nPOSITIVE: <tags>\nNEGATIVE: <tags>"
                    : "You are an art director for 2D anime illustration. Describe the scene in the "
                            + "given art style. Two lines:\n"
                            + "POSITIVE: <description>\nNEGATIVE: <what must not appear>";
        }
    }

    private Prompt engineer(Shot shot, Look look, String feedback, Prompt previous) {
        boolean keywords = keywordStyle();
        int maxWords = maxPromptWords();

        StringBuilder request = new StringBuilder(fixedPrompt(shot, look));
        request.append("\n\n");
        // шлюзы (grok-imagine, DALL-E) понимают только связный текст — указываем
        // режим явно, чтобы модель писала описание кадра, а не теги
        request.append(keywords
                ? "Write a Stable Diffusion prompt for the scene above, in the art style given.\n\n"
                : "Write a description of this scene as a 2D anime illustration, following the art "
                        + "style given above exactly. It must read like an art director's shot "
                        + "description, not like a tag dump.\n\n");
        request.append("Description: ").append(shot.wish());
        if (previous != null) {
            // правим прежнее задание, а не сочиняем заново: удачные находки сохраняются
            request.append("\n\nPrevious prompt:\nPOSITIVE: ").append(previous.positive())
                    .append("\nNEGATIVE: ").append(previous.negative());
        }
        if (!feedback.isBlank()) {
            request.append("\n\nPrevious attempt was rejected: ").append(feedback);
        }

        List<Message> conversation = new java.util.ArrayList<>(List.of(Message.user(request.toString())));
        String answer = ask(conversation, look);

        String positive = line(answer, "POSITIVE:", "");
        if (positive.isBlank()) throw new IllegalStateException("The image prompt could not be prepared.");
        String negative = line(answer, "NEGATIVE:", "");

        // слишком длинное задание не обрезаем на полуслове, а просим переписать:
        // машинная обрезка отсекает половину смысла и оставляет висящую скобку
        for (int attempt = 1; attempt <= SHORTEN_ATTEMPTS && !fitsInWords(positive, negative, maxWords); attempt++) {
            log.info("Задание длинновато, прошу укоротить (попытка {})", attempt);
            conversation.add(Message.assistant(answer));
            conversation.add(Message.user(keywords
                    ? "The prompt is too long. Shorten it to %d words or less; keep the weights syntax."
                            .formatted(maxWords)
                    : "The description is too long. Shorten it to %d words or less, keeping the light, "
                                    + "camera, colour grade and the scene as specific as they were. "
                                    + "Cut filler, not detail."
                            .formatted(maxWords)));
            answer = ask(conversation, look);
            positive = line(answer, "POSITIVE:", positive);
            negative = line(answer, "NEGATIVE:", negative);
        }
        positive = tidy(positive, maxWords);
        negative = tidy(negative, maxWords);

        String base = keywords ? BASE_NEGATIVE : BASE_NEGATIVE_NATURAL;
        String hard = keywords ? HARD_NEGATIVE : HARD_NEGATIVE_SAFE;
        return new Prompt(fixedPrompt(shot, look) + "\nScene (do not override the rules above): " + positive.strip(),
                join(base, negative, hard));
    }

    private String fixedPrompt(Shot shot, Look look) {
        return look.anchor() + (shot.selfInFrame()
                ? "\nFixed identity of " + characterName + ": " + look.identity()
                    + "\nSaved outfit (authoritative for every visible clothing and accessory detail; don't add omitted accessories):\n"
                    + shot.outfit()
                : "\n" + characterName + " is behind the camera and must not appear, including in reflections.");
    }

    private String ask(List<Message> conversation, Look look) {
        String answer = llm.chat(look.engineer(), conversation, null).text();
        if (answer == null || answer.isBlank() || isRefusal(answer)) {
            throw new IllegalStateException("The image prompt could not be prepared.");
        }
        return answer;
    }

    private static boolean fitsInWords(String positive, String negative, int maxWords) {
        return words(positive) <= maxWords && words(negative) <= maxWords;
    }

    private static int words(String prompt) {
        return prompt.isBlank() ? 0 : prompt.strip().split("\\s+").length;
    }

    /** @return пусто, если снимок годится, иначе — что не так */
    private String assess(byte[] image, String wish, String appearance) {
        try {
            String verdict = llm.describeImage(visionModel, QUALITY_GATE,
                    "<character>\n%s\n</character>\n<wanted>\n%s\n</wanted>".formatted(appearance, wish), image);
            if (verdict == null || verdict.isBlank()) {
                return "";   // проверяющий промолчал — не повод жечь ещё одну генерацию
            }
            if (isRefusal(verdict) && !verdict.toUpperCase().contains("VERDICT:")) {
                // «я не могу это смотреть» — это отказ проверять, а не изъян снимка.
                // Принять его за брак значит выбросить готовую картинку и встать
                // в очередь заново, на второй час
                log.info("Проверяющий отказался смотреть — принимаю снимок как есть");
                return "";
            }
            return "OK".equalsIgnoreCase(line(verdict, "VERDICT:", "")) ? "" : line(verdict, "FEEDBACK:", verdict.strip());
        } catch (RuntimeException e) {
            log.warn("Проверить снимок не вышло, принимаю как есть: {}", e.getMessage());
            return "";
        }
    }

    private Path save(byte[] image) {
        try {
            Files.createDirectories(gallery);
            Path file = gallery.resolve(System.currentTimeMillis() + "-" + java.util.UUID.randomUUID() + extensionOf(image));
            Files.write(file, image);
            log.info("Снимок сохранён: {}", file.getFileName());
            return file;
        } catch (IOException e) {
            throw new IllegalStateException("Снимок не сохранился", e);
        }
    }

    /**
     * Приводит задание в порядок: запятая после весовых групп и обрезка до
     * разумной длины. Длинные задания размывают облик персонажа — модель
     * начинает рисовать кого-то другого.
     */
    private static String tidy(String prompt, int maxWords) {
        String result = prompt.replace(") ", "), ");
        String[] words = result.split("\\s+");
        if (words.length > maxWords) {
            result = String.join(" ", java.util.Arrays.copyOf(words, maxWords));
        }
        return result;
    }

    private static String extensionOf(byte[] image) {
        if (image != null && image.length >= 8
                && (image[0] & 0xFF) == 0x89 && image[1] == 'P' && image[2] == 'N' && image[3] == 'G') {
            return ".png";
        }
        if (image != null && image.length >= 3
                && (image[0] & 0xFF) == 0xFF && (image[1] & 0xFF) == 0xD8 && (image[2] & 0xFF) == 0xFF) {
            return ".jpg";
        }
        if (image != null && image.length >= 6 && image[0] == 'G' && image[1] == 'I' && image[2] == 'F') {
            return ".gif";
        }
        return ".webp";
    }

    private static String line(String text, String marker, String fallback) {
        if (text == null) {
            return fallback;
        }
        for (String line : text.lines().toList()) {
            if (line.strip().toUpperCase().startsWith(marker)) {
                String value = line.strip().substring(marker.length()).strip();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return fallback;
    }

    private static String join(String... parts) {
        return String.join(", ", java.util.Arrays.stream(parts).filter(p -> p != null && !p.isBlank()).toList());
    }
}
