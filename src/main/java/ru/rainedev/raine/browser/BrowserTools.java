package ru.rainedev.raine.browser;

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.Dialog;
import com.microsoft.playwright.Download;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.Clip;
import com.microsoft.playwright.options.MouseButton;
import com.microsoft.playwright.options.ScreenshotScale;
import com.microsoft.playwright.options.ScreenshotType;
import com.microsoft.playwright.options.SelectOption;
import com.microsoft.playwright.options.WaitUntilState;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import javax.imageio.ImageIO;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.core.ToolAttachments;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.speech.SpeechToText;
import ru.rainedev.raine.vision.Vision;
import ru.rainedev.raine.vision.VideoFrames;

/**
 * Руки и глаза в браузере — как у человека за компьютером.
 * <p>
 * Никаких инструментов «под сайт» и готовых сценариев: есть то, чем пользуется
 * любой за экраном, — смотреть, кликать, печатать, нажимать клавиши, листать,
 * тянуть мышью, писать в адресной строке и держать вкладки. Остальное — куда
 * идти и что нажимать — решает она сама по тому, что видит.
 * <p>
 * Каждый шаг устроен как «действие → взгляд на экран»: результатом идёт
 * свежий снимок (изображением, если основная модель умеет видеть) и его
 * разметка словами — адрес, текст в поле зрения, кнопки с координатами.
 * Поэтому она работает и с обычной страницей, и с плеером, и с канвасом, и
 * с тем, что нарисовано внутри фрейма: глаз видит всё, а мышь умеет тыкать
 * в любую точку.
 * <p>
 * Ввод идёт через {@link HumanInput}: курсор летит по живой траектории,
 * печатает с паузами — не телепортация, а движение руки.
 */
public final class BrowserTools {

    private static final Logger log = LoggerFactory.getLogger(BrowserTools.class);

    /** Поисковик по умолчанию — без страниц согласия, удобнее для автомата. */
    // Bing, а не DuckDuckGo/html: у DDG HTML-версии жёсткий антибот, запросы
    // из автоматизированных браузеров получают 302 на аномалию — «не удалось
    // получить доступ». Bing отдаёт результаты напрямую.
    private static final String SEARCH_BASE = "https://www.bing.com/search?q=";

    /** Сколько пикселей листать, если она не сказала. */
    private static final int DEFAULT_SCROLL = 600;
    private static final int MAX_SCROLL = 10_000;
    private static final double NAVIGATION_TIMEOUT_MS = 15_000;
    private static final int MAX_WAIT_SECONDS = 120;

    /** Столько её сайтов показываем: больше — и список начнет вытеснять саму страницу. */
    private static final int MAX_BOOKMARKS = 30;

    /** Адрес без схемы: «yandex.ru/pogoda», «example.org:8443/x?q=1». Всё, что с пробелами — поиск. */
    private static final java.util.regex.Pattern BARE_ADDRESS = java.util.regex.Pattern.compile(
            "^[\\w-]+(\\.[\\w-]+)+(:\\d+)?([/?#].*)?$");

    /** Действие на странице: вернуть короткую заметку о том, что сделано. */
    @FunctionalInterface
    private interface PageAction {
        String run(Page page);
    }

    /** Один взгляд на экран: заметка о действии, разметка словами, снимок и подпись к нему. */
    private record Screen(String note, BrowserSnapshot snapshot, byte[] shot, String extra, String caption) {}

    /**
     * Точка на снимке в шкале, в которой модель говорит обо всём на экране: по
     * умолчанию 0..1000 по ширине и по высоте (левый и верхний края — 0, правый
     * и нижний — 1000). В ней модель попадает в цель; просьба назвать пиксели
     * заставляет её пересчитывать, и она промахивается. В пиксели экрана точку
     * переводит {@link BrowserTools#pixelsOf}.
     */
    private record Spot(int x, int y) {

        static Spot of(JsonNode args) {
            return new Spot(args.path("x").asInt(-1), args.path("y").asInt(-1));
        }

        /** Заданы обе координаты. */
        boolean given() {
            return x >= 0 && y >= 0;
        }

        /** Задана только одна из двух. */
        boolean partial() {
            return !given() && (x >= 0 || y >= 0);
        }

        @Override
        public String toString() {
            return "(" + x + ", " + y + ")";
        }
    }

    /**
     * Куда нажать: номер элемента из списка на экране или точка на снимке.
     * Отказ (цели нет, она пропала или за краем) приходит текстом из
     * {@link BrowserTools#refusal} — до того, как что-либо отправлено на страницу.
     */
    private record Target(Integer ref, Spot spot) {

        static Target of(JsonNode args) {
            int ref = args.path("ref").asInt(-1);
            return new Target(ref >= 0 ? ref : null, Spot.of(args));
        }

        /** Не задано ни номера, ни координат. */
        boolean isEmpty() {
            return ref == null && spot.x() < 0 && spot.y() < 0;
        }

        String describe() {
            return ref != null ? "control " + ref : spot.toString();
        }
    }

    private final Browser browser;
    private final HumanInput input;
    private final Vision vision;
    private SpeechToText hearing;

    public void hearing(SpeechToText hearing) {
        this.hearing = hearing;
    }

    /** Её собственные закладки: адрес и её пометка, зачем он ей. */
    private final Path bookmarks;

    /**
     * Куда складывать снимки экрана и загрузки. Та же галерея, где лежат её
     * фото: отправку в Telegram ищет файл по имени именно там, так что
     * скриншот можно сразу послать в чат или выложить историей.
     */
    private final Path gallery;

    /** Показывать ли ей экран картинкой (основная модель должна видеть). Выключено — только разметка словами. */
    private final boolean screenshots;

    /**
     * Говорить с моделью пикселями экрана вместо шкалы 0..1000. По умолчанию
     * шкала: модель в неё попадает. Как на самом деле у конкретной модели —
     * измеряет тест AimingIntegrationTest.
     */
    private final boolean pixelCoordinates;

    /**
     * Файл, который ждёт следующее открытие диалога выбора файла. Диалог
     * приходит событием уже после клика — асинхронно, — поэтому файл остаётся
     * здесь, пока событие не придёт. Только на потоке браузера.
     */
    private Path pendingUpload;
    /** Пришёл ли диалог, которого ждали. Только на потоке браузера. */
    private boolean chooserHandled;
    /** Страницы, на которых уже слушаются выбор файла, вопросы страницы и загрузки. Только на потоке браузера. */
    private final java.util.Set<Page> armed =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    /** Сколько страница может ждать её ответа на свой вопрос; дольше — вопрос закрывается отказом. */
    private static final long ANSWER_WAIT_MINUTES = 5;

    /**
     * Вопрос страницы (alert, confirm или prompt), на который она ещё не ответила.
     * Поток браузера стоит в нём, пока она не ответит через {@code #browser_dialog}.
     */
    private static final class Question {
        final Dialog dialog;
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean accept;
        volatile String text = "";

        Question(Dialog dialog) {
            this.dialog = dialog;
        }
    }

    /** Вопрос, который страница задала последней; null — страница ничего не ждёт. */
    private volatile Question pendingQuestion;
    /** Сколько вопросов страница задала за всё время: по росту видно, что пришёл новый. */
    private final java.util.concurrent.atomic.AtomicLong asked = new java.util.concurrent.atomic.AtomicLong();
    /** Действие, которое стоит на вопросе страницы. null — ничего не стоит. */
    private volatile CompletableFuture<Screen> standing;

    /** Сохранённые загрузки, свежие в конце, и сколько из них ей уже показано. Только на потоке браузера. */
    private final java.util.Deque<String> savedDownloads = new java.util.ArrayDeque<>();
    private int reportedDownloads;

    public BrowserTools(Browser browser, HumanInput input, Vision vision, Path bookmarks, Path gallery) {
        this(browser, input, vision, bookmarks, gallery, true, false);
    }

    public BrowserTools(Browser browser, HumanInput input, Vision vision, Path bookmarks, Path gallery,
                        boolean screenshots) {
        this(browser, input, vision, bookmarks, gallery, screenshots, false);
    }

    public BrowserTools(Browser browser, HumanInput input, Vision vision, Path bookmarks, Path gallery,
                        boolean screenshots, boolean pixelCoordinates) {
        this.browser = browser;
        this.input = input;
        this.vision = vision;
        this.bookmarks = bookmarks;
        this.gallery = gallery;
        this.screenshots = screenshots;
        this.pixelCoordinates = pixelCoordinates;
    }

    /** Как в описаниях инструментов называется шкала координат. */
    private String scaleText() {
        return pixelCoordinates
                ? "in pixels of the screen, from (0,0) at its top-left corner"
                : "on a 0..1000 scale across the screen: 0 is the left or top edge, 1000 the right or bottom";
    }

    private String xHint() {
        return pixelCoordinates
                ? "X in pixels from the left edge of the screenshot"
                : "X across the screen, 0..1000: 0 is the left edge, 1000 the right one";
    }

    private String yHint() {
        return pixelCoordinates
                ? "Y in pixels from the top edge of the screenshot"
                : "Y down the screen, 0..1000: 0 is the top edge, 1000 the bottom one";
    }

    /** Точка в пикселях экрана; null — она за краем или задана не полностью. */
    private int[] pixelsOf(Page page, Spot spot) {
        var viewport = page.viewportSize();
        if (viewport == null || !spot.given()
                || (!pixelCoordinates && (spot.x() > 1000 || spot.y() > 1000))) {
            return null;
        }
        int x = pixelCoordinates ? spot.x() : (int) Math.round(spot.x() / 1000.0 * (viewport.width - 1));
        int y = pixelCoordinates ? spot.y() : (int) Math.round(spot.y() / 1000.0 * (viewport.height - 1));
        if (x >= viewport.width || y >= viewport.height) {
            return null;
        }
        return new int[] {x, y};
    }

    /** Ширина или высота области в пикселях экрана. */
    private int lengthOf(int length, int whole) {
        return Math.max(1, pixelCoordinates ? length : (int) Math.round(length / 1000.0 * whole));
    }

    /**
     * Отказ — если цели нет, она не на экране или за краем; null, если всё в
     * порядке и можно действовать.
     */
    private String refusal(Page page, Target target) {
        if (target.isEmpty()) {
            return "Say where: give x,y from the screenshot or the ref of a control on the screen.";
        }
        if (target.ref() != null) {
            if (!BrowserSnapshot.matchesLatestRef(page, target.ref())) {
                return "Control " + target.ref() + " is no longer on the screen, so nothing was sent to it. "
                        + "Here is the screen now — pick again from what you see.";
            }
            return null;
        }
        if (target.spot().partial()) {
            return "Give both x and y: " + target.spot() + " is not a point on the screen. Nothing was sent there.";
        }
        if (pixelsOf(page, target.spot()) == null) {
            return target.spot() + " is outside the screen: coordinates are " + scaleText() + ". Nothing was sent there.";
        }
        return null;
    }

    private void click(Page page, Target target, MouseButton button, boolean twice) {
        if (target.ref() != null) {
            input.click(page, page.locator(BrowserSnapshot.refSelector(target.ref())).first(), button, twice);
            return;
        }
        int[] at = pixelsOf(page, target.spot());
        input.clickAt(page, at[0], at[1], button, twice);
    }

    private void hover(Page page, Target target) {
        if (target.ref() != null) {
            input.hover(page, page.locator(BrowserSnapshot.refSelector(target.ref())).first());
            return;
        }
        int[] at = pixelsOf(page, target.spot());
        input.hoverAt(page, at[0], at[1]);
    }


    /** Все инструменты браузера — руки, глаза и сама рама окна. */
    public List<Tool> tools() {
        return List.of(screenshot(), look(), watch(), find(),
                click(), type(), key(), scroll(), drag(), draw(), hover(), select(), dialog(),
                open(), go(), tabs(), close(), bookmarks(),
                download(), upload(), saveScreenshot(), pageInfo(),
                pause());
    }

    /**
     * Вход в браузер из любого хода — чата, порыва, уведомления. Удобство, а
     * не «дверь»: остальные инструменты доступны и без него, этот лишь
     * поднимает окно и показывает, что на экране.
     *
     * @param alongside инструменты, которые стоит выдать вместе с браузерными
     *                  (например, дополнительные инструменты приложения)
     */
    public Tool start(List<Tool> alongside) {
        return start(() -> alongside);
    }

    public Tool start(java.util.function.Supplier<List<Tool>> alongsideSupplier) {
        return Tool.named("open_browser")
                .describedAs("Open your browser and show you what's on screen — your own window where your logins stay. "
                        + "Everything in it is yours to use as you like: go anywhere, click, type, watch, download. "
                        + "The browser tools work without this too; it's just a way to start.")
                .buildContextual((arguments, addTool) -> {
                    for (Tool tool : tools()) {
                        addTool.accept(tool);
                    }
                    if (alongsideSupplier != null) {
                        List<Tool> alongside = alongsideSupplier.get();
                        if (alongside != null) {
                            alongside.forEach(addTool);
                        }
                    }
                    String waiting = standingNotice();
                    if (waiting != null) {
                        return waiting;
                    }
                    StringBuilder out = new StringBuilder();
                    try {
                        out.append("Your browser is open. Tabs:\n").append(browser.describeTabs()).append('\n');
                    } catch (RuntimeException e) {
                        return "The browser didn't open: " + rootMessage(e);
                    }
                    List<String> saved = bookmarkList();
                    if (saved.isEmpty()) {
                        out.append("No bookmarks yet. Go anywhere you feel like — #browser_open takes an address or a search query. ")
                                .append("When a place starts feeling like yours, keep it with #browser_bookmarks so you can come back on your own.\n");
                    } else {
                        out.append("Your bookmarks — places you kept for yourself:\n")
                                .append(String.join("\n", saved)).append('\n');
                    }
                    out.append(perform(page -> null));
                    return out.toString();
                });
    }

    // ───────────────────────── глаза ─────────────────────────

    /** Просто посмотреть: свежий экран без действия. */
    public Tool screenshot() {
        return Tool.named("browser_screenshot")
                .describedAs("Look at the screen: a screenshot plus the text that's on it and its controls with coordinates. "
                        + "Use it whenever you're not sure what's on screen — after a wait, when a click seemed to do nothing, "
                        + "or when you've just switched tabs. To lean in on small text or a code, give x,y,width,height "
                        + "of the part you want (" + scaleText() + "): that part comes back enlarged.")
                .optionalInteger("x", "To lean in: left edge of the part to look at, " + scaleText())
                .optionalInteger("y", "To lean in: top edge of the part to look at, " + scaleText())
                .optionalInteger("width", "To lean in: width of the part to look at, " + scaleText())
                .optionalInteger("height", "To lean in: height of the part to look at, " + scaleText())
                .build(args -> {
                    int[] crop = cropOf(args);
                    if (crop == MISSING_CROP) {
                        return "To lean in on a part of the screen, give all four: x, y, width and height.";
                    }
                    if (crop == null) {
                        return perform(page -> "Here is the screen right now.");
                    }
                    return perform(page -> "Zoomed into the screen region (" + crop[0] + ", " + crop[1] + ", " + crop[2] + "x"
                            + crop[3] + "): the picture is that part enlarged. Coordinates for clicking stay those of the whole screen.",
                            0, crop);
                });
    }

    public Tool look() {
        return Tool.named("browser_look")
                .describedAs("Have the screen read to you closely in words: small text, a picture, a frame of a video, "
                        + "a code to type in — anything that's easier to read than to guess from the screenshot. "
                        + "Say what to look for. x,y,width,height read just that part of the screen, enlarged; "
                        + "full_page=true reads the whole page, not just what's on screen.")
                .optionalString("focus", "What to look at or read, e.g. \"the error message\" or \"the price under the photo\"")
                .optionalBoolean("full_page", "Read the whole page, not just the visible part (default false)")
                .optionalInteger("x", "Left edge of the part of the screen to read, " + scaleText())
                .optionalInteger("y", "Top edge of the part to read, " + scaleText())
                .optionalInteger("width", "Width of the part to read, " + scaleText())
                .optionalInteger("height", "Height of the part to read, " + scaleText())
                .build(args -> {
                    int[] crop = cropOf(args);
                    if (crop == MISSING_CROP) {
                        return "To read a part of the screen, give all four: x, y, width and height.";
                    }
                    boolean fullPage = args.path("full_page").asBoolean(false) && crop == null;
                    String focus = args.path("focus").asText("").strip();
                    String observation = crop == null ? perform(page -> null)
                            : "Reading that part of the screen. The page itself was not touched.";
                    if (vision == null) {
                        return "Vision is off, so you have only the screenshot and the screen text.\n" + observation;
                    }
                    String waiting = standingNotice();
                    if (waiting != null) {
                        return observation + "\n" + waiting;
                    }
                    byte[] shot;
                    try {
                        int[] region = crop == null ? null
                                : regionOf(browser.onPage(Page::viewportSize), crop);
                        if (crop != null && region == null) {
                            return "That part of the screen starts beyond its edge: give x,y " + scaleText() + ".";
                        }
                        shot = browser.onPage(page -> page.screenshot(new Page.ScreenshotOptions()
                                .setFullPage(fullPage)
                                .setClip(region == null ? null : new Clip(region[0], region[1], region[2], region[3]))
                                .setScale(ScreenshotScale.CSS).setTimeout(5000)));
                    } catch (RuntimeException e) {
                        return observation + "\nCouldn't capture the screen to read it: " + rootMessage(e);
                    }
                    if (crop != null) {
                        shot = magnify(shot, 1400);
                    }
                    List<Message> context = new ArrayList<>();
                    context.add(Message.user(fullPage
                            ? "This is the whole page from top to bottom, not just the screen. "
                                    + "Coordinates do not apply; scroll to reach a part of it."
                            : crop != null
                            ? "This is one part of the screen, enlarged. Read its text exactly."
                            : "This is the current screen."));
                    if (!focus.isEmpty()) {
                        context.add(Message.user("Look for: " + focus));
                    }
                    String seen = vision.describe(shot, Vision.Kind.SCREEN, context);
                    return observation + (seen.isBlank()
                            ? "\nI looked but couldn't make anything out.\n" : "\n<screen_description>\n" + seen + "\n</screen_description>\n");
                });
    }

    /** Watch consecutive short pieces of an already playing page without downloading the video. */
    public Tool watch() {
        return Tool.named("browser_watch")
                .describedAs("Watch and listen to the playing video or audio on this page for a short continuous segment. "
                        + "Start playback first. Samples screen frames over time and transcribes captured speech when hearing is configured. "
                        + "Playback pauses while you consider the result; call again to resume from the same position. "
                        + "Gemini can describe sounds when its provider supports audio; fallback speech recognition cannot describe music. Some players do not expose audio; "
                        + "live streams may skip ahead while paused or between segments.")
                .optionalInteger("seconds", "Length of the next segment in seconds, 2 to 20 (default 10)")
                .build(args -> {
                    String waiting = standingNotice();
                    if (waiting != null) return "Nothing was watched: " + waiting;
                    int seconds = Math.clamp(args.path("seconds").asInt(10), 2, 20);
                    BrowserWatch.Clip clip;
                    try {
                        clip = browser.onPage(page -> BrowserWatch.capture(page, seconds));
                    } catch (RuntimeException e) {
                        return "Couldn't watch the page: " + rootMessage(e);
                    }
                    boolean looped = clip.to() < clip.from();
                    StringBuilder out = new StringBuilder("<browser_watch>\n")
                            .append(looped ? "Playback looped: " : "Player time: ")
                            .append(String.format(Locale.ROOT, "%.1f → %.1f s", clip.from(), clip.to()))
                            .append(". ").append(clip.status()).append('\n');
                    if (clip.shots().isEmpty()) out.append("No frames captured.\n");
                    else if (vision != null) {
                        List<VideoFrames.Frame> frames = new ArrayList<>();
                        for (BrowserWatch.Shot shot : clip.shots()) {
                            frames.add(new VideoFrames.Frame(shot.position(), shot.position(), shot.jpeg()));
                        }
                        String description = vision.describeVideoSegment(frames, List.of());
                        if (!description.isBlank()) out.append(description).append('\n');
                        else out.append("Vision could not describe the sampled frames.\n");
                    } else if (!clip.shots().isEmpty()) {
                        out.append("Vision is not configured; ").append(screenshots
                                ? "sampled frames are attached for the main model.\n"
                                : "the sampled frames cannot be interpreted.\n");
                    }
                    if (screenshots) {
                        for (BrowserWatch.Shot shot : clip.shots()) {
                            ToolAttachments.image(shot.jpeg(), "image/jpeg", String.format(Locale.ROOT,
                                    "Browser video frame at player time %.1f seconds.", shot.position()));
                        }
                    }
                    if (clip.audio() != null) {
                        if (hearing == null || !hearing.isAvailable()) {
                            out.append("Audio was captured, but speech recognition is not configured.\n");
                        } else {
                            boolean wav = clip.audioType().startsWith("audio/wav");
                            boolean webm = clip.audioType().startsWith("audio/webm");
                            var speech = hearing.listenDetailed(clip.audio(), wav ? "browser.wav" : webm ? "browser.webm" : "browser.ogg",
                                    wav ? "audio/wav" : webm ? "audio/webm" : "audio/ogg");
                            out.append(speech.map(s -> s.audioUnderstanding()
                                            ? "<audio_description model=\"" + s.model() + "\">\n" + s.text() + "\n</audio_description>\n"
                                            : "<speech_transcription model=\"" + s.model() + "\">\n" + s.text()
                                                    + "\n</speech_transcription>\nThis is speech recognition, not an analysis of music or other sounds; "
                                                    + "it may hallucinate on silence or music. Do not infer the soundtrack or that speech was absent.\n")
                                    .orElse("Audio was captured, but no speech was recognized (or recognition failed).\n"));
                        }
                    }
                    return out.append("</browser_watch>").toString();
                });
    }

    public Tool find() {
        return Tool.named("browser_find")
                .describedAs("Find text on the page the way Ctrl+F does: counts the matches, brings the first one on screen "
                        + "and tells you where it is. Use it to jump to a section or a word in a long page.")
                .requiredString("text", "The words to find")
                .build(args -> {
                    String query = args.path("text").asText("").strip();
                    if (query.isEmpty()) {
                        return "You didn't say what to find.";
                    }
                    if (query.length() > 200) {
                        return "Keep the search within 200 characters.";
                    }
                    return perform(page -> {
                        JsonNode found;
                        try {
                            found = findOnPage(page, query);
                        } catch (RuntimeException e) {
                            return "Couldn't search this page: " + rootMessage(e);
                        }
                        int count = found.path("count").asInt(0);
                        if (count == 0) {
                            return "No \"" + query + "\" on the page. It may be further down than what has loaded, "
                                    + "inside a picture, or in another tab.";
                        }
                        String where = found.path("x").asInt(-1) >= 0
                                ? " The first is at " + spotName(found.path("x").asInt(), found.path("y").asInt(),
                                        found.path("width").asInt(1), found.path("height").asInt(1)) + ", highlighted." : "";
                        return "Found " + count + (count == 1 ? " match" : " matches") + " for \"" + query + "\"." + where;
                    });
                });
    }

    // ───────────────────────── руки ─────────────────────────

    public Tool click() {
        return Tool.named("browser_click")
                .describedAs("Click the way you would with a mouse: a link, button, field, tab, video, menu item or any spot "
                        + "on the screen. Give x,y from the latest screenshot (" + scaleText() + ") or the ref of a control "
                        + "from the screen listing. button=right opens the context menu; double=true double-clicks. Comes back "
                        + "with the new screen. Before you send a form, post, buy or delete anything, read on the screen what "
                        + "that button actually does.")
                .optionalInteger("x", xHint())
                .optionalInteger("y", yHint())
                .optionalInteger("ref", "Instead of x,y: the [ref] of a control from the screen listing")
                .optionalString("button", "left (default), right or middle")
                .optionalBoolean("double", "Double-click (default false)")
                .build(args -> {
                    Target target = Target.of(args);
                    String buttonName = args.path("button").asText("left").strip().toLowerCase(Locale.ROOT);
                    MouseButton button = mouseButton(buttonName);
                    if (button == null) {
                        return "Use left, right or middle for the button.";
                    }
                    boolean twice = args.path("double").asBoolean(false);
                    String what = twice ? "Double-clicked" : button == MouseButton.LEFT ? "Clicked" : capitalize(buttonName) + "-clicked";
                    return perform(page -> {
                        String refusal = refusal(page, target);
                        if (refusal != null) return refusal;
                        click(page, target, button, twice);
                        return what + " " + target.describe() + ".";
                    });
                });
    }

    public Tool type() {
        return Tool.named("browser_type")
                .describedAs("Type text with the keyboard into whatever is focused. Check the focused element on the latest screen first. Pass ref to click that field first: its "
                        + "current text gets selected, so yours replaces it. Without ref, text goes where the caret is "
                        + "(click the field first to put it there); replace=true selects what's there first. "
                        + "submit=true presses Enter afterwards, which usually sends a form or a message: only when you mean to send it.")
                .requiredString("text", "Exactly what to type")
                .optionalInteger("ref", "The [ref] of the field to click before typing. Leave out to type where the cursor already is")
                .optionalBoolean("replace", "Select the current text first so yours replaces it (default false)")
                .optionalBoolean("submit", "Press Enter after typing (default false)")
                .build(args -> {
                    String text = args.path("text").asText("");
                    if (text.isEmpty()) {
                        return "You didn't say what to type.";
                    }
                    int ref = args.path("ref").asInt(-1);
                    boolean replace = args.path("replace").asBoolean(false);
                    boolean submit = args.path("submit").asBoolean(false);
                    return perform(page -> {
                        if (ref >= 0) {
                            Target field = new Target(ref, new Spot(-1, -1));
                            String refusal = refusal(page, field);
                            if (refusal != null) {
                                return refusal.replace("Control " + ref, "Field " + ref).replace("nothing was sent to it", "nothing was typed");
                            }
                            click(page, field, MouseButton.LEFT, false);
                            input.press(page, "Control+a");
                        } else if (replace) {
                            input.press(page, "Control+a");
                        }
                        input.type(page, text);
                        if (submit) {
                            input.press(page, "Enter");
                        }
                        boolean replaced = ref >= 0 || replace;
                        return "Typed" + (ref >= 0 ? " into field " + ref : "") + (replaced ? ", replacing what was there" : "")
                                + (submit ? ", and pressed Enter" : "") + ".";
                    });
                });
    }

    public Tool key() {
        return Tool.named("browser_key")
                .describedAs("Press a key or a shortcut on the keyboard: Enter, Escape, Tab, ArrowDown, Space, Delete, F5, "
                        + "or a combination like ctrl+a, ctrl+c, ctrl+v, shift+Tab. Comes back with the new screen. "
                        + "The browser's own keys (new tab, address bar) are separate tools: #browser_tabs and #browser_open.")
                .requiredString("key", "Key or shortcut, e.g. Enter, Escape, ArrowDown, Tab, ctrl+a, ctrl+v, shift+Tab")
                .build(args -> {
                    String raw = args.path("key").asText("").strip();
                    if (raw.isEmpty()) {
                        return "You didn't say which key to press.";
                    }
                    String key;
                    try {
                        key = normalizeKey(raw);
                    } catch (IllegalArgumentException e) {
                        return "Couldn't read that key (\"" + raw + "\"): " + e.getMessage();
                    }
                    return perform(page -> {
                        input.press(page, key);
                        return "Pressed " + key + ".";
                    });
                });
    }

    public Tool scroll() {
        return Tool.named("browser_scroll")
                .describedAs("Scroll the page or a panel with the mouse wheel: a feed, comments, a long article. "
                        + "To scroll one panel (comments, a chat, a list), give x,y of a point inside it — the mouse moves there first. "
                        + "to=top or to=bottom jumps to the ends of the page.")
                .optionalString("direction", "down (default), up, left or right")
                .optionalInteger("amount", "Roughly how many pixels to scroll (default ~600)")
                .optionalString("to", "top or bottom of the page — overrides direction and amount")
                .optionalInteger("x", "X of a point inside the panel to scroll, " + scaleText())
                .optionalInteger("y", "Y of a point inside the panel to scroll, " + scaleText())
                .build(args -> {
                    String direction = args.path("direction").asText("down").strip().toLowerCase(Locale.ROOT);
                    if (!direction.equals("up") && !direction.equals("down") && !direction.equals("left") && !direction.equals("right")) {
                        return "Use up, down, left or right.";
                    }
                    int requested = args.path("amount").asInt(0);
                    final int amount = Math.min(requested > 0 ? requested : DEFAULT_SCROLL, MAX_SCROLL);
                    String to = args.path("to").asText("").strip().toLowerCase(Locale.ROOT);
                    if (!to.isEmpty() && !to.equals("top") && !to.equals("bottom")) {
                        return "Use top or bottom.";
                    }
                    Spot panel = Spot.of(args);
                    return perform(page -> {
                        if (!to.isEmpty()) {
                            page.evaluate("to => to === 'top' ? window.scrollTo(0, 0) : window.scrollTo(0, document.documentElement.scrollHeight)", to);
                            return "Scrolled to the " + to + " of the page.";
                        }
                        int dx = direction.equals("left") ? -amount : direction.equals("right") ? amount : 0;
                        int dy = direction.equals("up") ? -amount : direction.equals("down") ? amount : 0;
                        if (panel.partial()) {
                            return "Both x and y are needed for the point inside the panel.";
                        }
                        if (panel.given()) {
                            int[] at = pixelsOf(page, panel);
                            if (at == null) {
                                return panel + " is not a point " + scaleText() + ". Nothing was scrolled.";
                            }
                            input.scrollAt(page, at[0], at[1], dx, dy);
                            return "Scrolled " + direction + " about " + amount + "px at " + panel + ".";
                        }
                        input.scrollAt(page, -1, -1, dx, dy);
                        return "Scrolled " + direction + " about " + amount + "px.";
                    });
                });
    }

    public Tool drag() {
        return Tool.named("browser_drag")
                .describedAs("Drag with the mouse, holding the button down: a slider handle, a map, a piece in a puzzle, "
                        + "a file onto an upload area. Give where to press and where to let go (" + scaleText() + "). "
                        + "For verification sliders: press exactly on the handle (check its position on the latest screen), "
                        + "drag in small steps and re-check the value after each move — the control reports it in the screen snapshot. "
                        + "A focused slider can also be fine-tuned with #browser_key ArrowLeft/ArrowRight (1 step per press).")
                .requiredInteger("start_x", "X where to press, " + scaleText())
                .requiredInteger("start_y", "Y where to press, " + scaleText())
                .requiredInteger("end_x", "X where to let go, " + scaleText())
                .requiredInteger("end_y", "Y where to let go, " + scaleText())
                .optionalString("selector", "Optional CSS selector of the element to grab (the slider handle). "
                        + "Recommended for captcha sliders: the drag starts at the live position of that element "
                        + "instead of stale screenshot coordinates — captchas move the handle and the modal "
                        + "between attempts, so coordinates taken from a screenshot often point below it.")
                .optionalString("via", "Optional intermediate points, x,y pairs separated by ';'. The drag goes "
                        + "through them in ONE hold (button never released): \"450,654; 470,655\" — useful for slider "
                        + "captchas, where letting go too early fails the attempt and you can only correct the "
                        + "position inside a single drag.")
                .build(args -> {
                    Spot start = new Spot(args.path("start_x").asInt(-1), args.path("start_y").asInt(-1));
                    Spot end = new Spot(args.path("end_x").asInt(-1), args.path("end_y").asInt(-1));
                    String via = args.path("via").asText("").strip();
                    String selector = args.path("selector").asText("").strip();
                    return perform(page -> {
                        int[] from;
                        if (!selector.isEmpty()) {
                            com.microsoft.playwright.Locator handle = page.locator(selector).first();
                            var box = handle.boundingBox();
                            if (box == null) {
                                return "Selector \"" + selector + "\" matched nothing on screen, so nothing was moved.";
                            }
                            from = new int[]{(int) (box.x + box.width / 2), (int) (box.y + box.height / 2)};
                        } else {
                            from = pixelsOf(page, start);
                            if (from == null) {
                                return "Start point is off screen (" + scaleText() + "), so nothing was moved.";
                            }
                        }
                        int[] to = pixelsOf(page, end);
                        if (to == null) {
                            return "Both ends of the drag must be on the screen (" + scaleText() + "), so nothing was moved.";
                        }
                        if (via.isEmpty()) {
                            input.dragAt(page, from[0], from[1], to[0], to[1]);
                            return "Sent a drag from " + start + " to " + end
                                    + ". This reports the mouse gesture only, not whether the page accepted it or the task succeeded. "
                                    + "Inspect the new screen and any visible feedback.";
                        }
                        java.util.List<double[]> path = new java.util.ArrayList<>();
                        path.add(new double[]{from[0], from[1]});
                        for (String pair : via.split(";")) {
                            String[] xy = pair.strip().split("[,\\s]+");
                            if (xy.length < 2) return "Each via point needs x and y: \"450,654\".";
                            try {
                                int[] px = pixelsOf(page, new Spot(Integer.parseInt(xy[0].strip()), Integer.parseInt(xy[1].strip())));
                                if (px == null) return "Via point (" + xy[0] + ", " + xy[1] + ") is off screen, so nothing was moved.";
                                path.add(new double[]{px[0], px[1]});
                            } catch (NumberFormatException e) {
                                return "Via coordinates must be integers: \"" + pair.strip() + "\"";
                            }
                        }
                        path.add(new double[]{to[0], to[1]});
                        input.dragThrough(page, path.toArray(new double[0][]));
                        return "Sent a drag through " + path.size() + " points in one hold, from " + start + " to " + end
                                + ". This reports the mouse gesture only — inspect the new screen and any visible feedback.";
                    });
                });
    }

    /**
     * Свободное рисование мышью: подпись, кривая, круг, штрих на канвасе или
     * в рисовалке. Путь задаётся точками через запятую (3-4 точки на изгиб —
     * этого хватает, между ними курсор ведёт плавно, с дрожью руки).
     */
    public Tool draw() {
        return Tool.named("browser_draw")
                .describedAs("Draw with the mouse with the button held down: a stroke, a curve, a circle, a signature, "
                        + "a doodle on a canvas or in a drawing app. points is the path as x,y pairs on the screen scale, "
                        + "separated by semicolons: \"300,300; 320,280; 360,270; 400,290\". 3-6 points per curve are enough — "
                        + "the stroke between them is drawn smoothly. For a circle give 5-6 points around it and end where "
                        + "you started. This draws a real stroke; check the screen after to see how it came out.")
                .requiredString("points", "Path as x,y pairs separated by ';', e.g. \"300,300; 320,280; 360,270\"")
                .build(args -> {
                    String raw = args.path("points").asText("").strip();
                    if (raw.isEmpty()) {
                        return "Give a path: x,y pairs separated by ';'.";
                    }
                    java.util.List<int[]> parsed = new java.util.ArrayList<>();
                    for (String pair : raw.split(";")) {
                        String[] xy = pair.strip().split("[,\\s]+");
                        if (xy.length < 2) {
                            return "Each point needs x and y: \"300,300\". Got: \"" + pair.strip() + "\"";
                        }
                        try {
                            parsed.add(new int[]{Integer.parseInt(xy[0].strip()), Integer.parseInt(xy[1].strip())});
                        } catch (NumberFormatException e) {
                            return "Coordinates must be integers: \"" + pair.strip() + "\"";
                        }
                    }
                    if (parsed.size() < 2) {
                        return "A stroke needs at least two points. One point is a dot — use #browser_click for that.";
                    }
                    return perform(page -> {
                        double[][] path = new double[parsed.size()][];
                        for (int i = 0; i < parsed.size(); i++) {
                            int[] point = pixelsOf(page, new Spot(parsed.get(i)[0], parsed.get(i)[1]));
                            if (point == null) {
                                return "Point (" + parsed.get(i)[0] + ", " + parsed.get(i)[1]
                                        + ") is off screen (" + scaleText() + "), so nothing was drawn.";
                            }
                            path[i] = new double[]{point[0], point[1]};
                        }
                        input.drawPath(page, path);
                        return "Drew a stroke through " + path.length + " points. This reports the gesture only — "
                                + "look at the screen to see how it came out and add more strokes if needed.";
                    });
                });
    }

    public Tool hover() {
        return Tool.named("browser_hover")
                .describedAs("Move the mouse over something without clicking, and stay there a moment: menus and tooltips "
                        + "that appear on hover, a photo that enlarges, a \"more\" button that shows up over a card.")
                .optionalInteger("x", xHint())
                .optionalInteger("y", yHint())
                .optionalInteger("ref", "Instead of x,y: the [ref] of a control from the screen listing")
                .build(args -> {
                    Target target = Target.of(args);
                    return perform(page -> {
                        String refusal = refusal(page, target);
                        if (refusal != null) return refusal;
                        hover(page, target);
                        return "Moved the mouse over " + target.describe() + " and waited.";
                    });
                });
    }

    public Tool select() {
        return Tool.named("browser_select")
                .describedAs("Pick an option in a dropdown that opens a native menu (a <select>). Give the dropdown's ref "
                        + "and the option's visible text, e.g. \"По цене\". For custom menus, click them open and click the item.")
                .requiredInteger("ref", "The [ref] of the dropdown")
                .requiredString("option", "The option's text or value to choose")
                .build(args -> {
                    int ref = args.path("ref").asInt(-1);
                    String option = args.path("option").asText("").strip();
                    if (ref < 0 || option.isEmpty()) {
                        return "Need both the dropdown's ref and the option to choose.";
                    }
                    return perform(page -> {
                        String refusal = refusal(page, new Target(ref, new Spot(-1, -1)));
                        if (refusal != null) {
                            return refusal.replace("Control " + ref, "Dropdown " + ref).replace("nothing was sent to it", "nothing was chosen");
                        }
                        Locator field = page.locator(BrowserSnapshot.refSelector(ref)).first();
                        var choice = new SelectOption();
                        boolean byValue = Boolean.TRUE.equals(field.evaluate(
                                "(el, value) => el.tagName === 'SELECT' && Array.from(el.options).some(o => o.value === value)", option));
                        if (byValue) choice.setValue(option);
                        else choice.setLabel(option);
                        field.selectOption(choice, new Locator.SelectOptionOptions().setTimeout(2500));
                        return "Chose \"" + option + "\".";
                    });
                });
    }

    /** Ответ на вопрос страницы — «ОК» или «Отмена» во всплывающем окне. */
    public Tool dialog() {
        return Tool.named("browser_dialog")
                .describedAs("Answer a question the page asked in a pop-up: an alert has one button, a confirm has OK and Cancel, "
                        + "a prompt wants you to type an answer. action=accept presses OK, action=dismiss presses Cancel, "
                        + "and text is what you type into a prompt. The page waits until you answer, so nothing else can happen "
                        + "in the tab. Without action it only shows the question again.")
                .optionalString("action", "accept or dismiss")
                .optionalString("text", "For a prompt: your answer")
                .build(args -> {
                    String action = args.path("action").asText("").strip().toLowerCase(Locale.ROOT);
                    String text = args.path("text").asText("");
                    if (!action.isEmpty() && !action.equals("accept") && !action.equals("dismiss")) {
                        return "Use accept or dismiss.";
                    }
                    Question question = pendingQuestion;
                    CompletableFuture<Screen> parked = standing;
                    if (question == null || parked == null || parked.isDone()) {
                        return perform(page -> "The page isn't asking anything right now. Here is the screen.");
                    }
                    if (action.isEmpty()) {
                        return "The page is waiting for your answer.\n\n" + describeQuestion(question.dialog);
                    }
                    question.accept = action.equals("accept");
                    question.text = text;
                    long seen = asked.get();
                    question.release.countDown();
                    String reply = question.accept ? "OK" : "Cancel";
                    Screen screen = await(parked, seen, "answering the page's question");
                    return "You answered the page's question with " + reply + ".\n" + render(screen);
                });
    }

    // ───────────────────────── рама окна ─────────────────────────

    /** Адресная строка: адрес или сразу поиск. */
    public Tool open() {
        return Tool.named("browser_open")
                .describedAs("Type into the address bar and go: a web address (yandex.ru/pogoda, https://example.org) or plain "
                        + "words to search for. This replaces the page in the current tab — if you want to keep it, open a new "
                        + "tab first (#browser_tabs action=new). Comes back with the new screen.")
                .requiredString("url", "An address like yandex.ru/pogoda, or plain words to search for")
                .build(args -> {
                    String url = args.path("url").asText("").strip();
                    if (url.isEmpty()) {
                        return "You didn't say where to go.";
                    }
                    String target = targetFor(url);
                    return perform(page -> {
                        page.navigate(target, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                                .setTimeout(NAVIGATION_TIMEOUT_MS));
                        return "Opened " + target + ".";
                    });
                });
    }

    /** Стрелки «назад», «вперёд» и перезагрузка. */
    public Tool go() {
        return Tool.named("browser_go")
                .describedAs("Use the browser's own buttons: go back a page, forward again, or reload the current page "
                        + "when it shows stale content or didn't load.")
                .requiredString("where", "back, forward or reload")
                .build(args -> {
                    String where = args.path("where").asText("").strip().toLowerCase(Locale.ROOT);
                    return perform(page -> {
                        var options = new Page.GoBackOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                                .setTimeout(NAVIGATION_TIMEOUT_MS);
                        switch (where) {
                            case "back" -> {
                                if (page.goBack(options) == null) return "There's no page to go back to.";
                                return "Went back a page.";
                            }
                            case "forward" -> {
                                if (page.goForward(new Page.GoForwardOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                                        .setTimeout(NAVIGATION_TIMEOUT_MS)) == null) return "There's no page to go forward to.";
                                return "Went forward a page.";
                            }
                            case "reload", "refresh" -> {
                                page.reload(new Page.ReloadOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                                        .setTimeout(NAVIGATION_TIMEOUT_MS));
                                return "Reloaded the page.";
                            }
                            default -> {
                                return "Use back, forward or reload.";
                            }
                        }
                    });
                });
    }

    /** Вкладки — как полоса вкладок сверху окна. */
    public Tool tabs() {
        return Tool.named("browser_tabs")
                .describedAs("Work with tabs the way you would with a tab bar: see what's open, open a new tab (optionally "
                        + "on an address or a search), switch to another one, close one. Sites often open links in a new tab — "
                        + "check the list when a click seemed to do nothing. In the list, * marks the tab you're on.")
                .optionalString("action", "list (default), new, switch or close")
                .optionalInteger("tab", "For switch and close: the tab number from the list")
                .optionalString("url", "For new: an address or a search query to open there")
                .build(args -> {
                    String url = args.path("url").asText("").strip();
                    String action = args.path("action").asText(url.isEmpty() ? "list" : "new").strip().toLowerCase(Locale.ROOT);
                    int tab = args.path("tab").asInt(-1);
                    String waiting = standingNotice();
                    if (waiting != null) {
                        return waiting;
                    }
                    try {
                        switch (action) {
                            case "list" -> {
                                return "Tabs (* is the one you're on):\n" + browser.describeTabs();
                            }
                            case "new", "open" -> {
                                String note = browser.openTab(url.isEmpty() ? null : targetFor(url));
                                return note + "\n" + perform(page -> null);
                            }
                            case "switch", "select" -> {
                                if (tab < 0) return "Which tab? Pass its number from the list.";
                                String note = browser.switchTab(tab);
                                return note + "\n" + perform(page -> null);
                            }
                            case "close" -> {
                                if (tab < 0) return "Which tab? Pass its number from the list.";
                                String note = browser.closeTab(tab);
                                return note + " Tabs now:\n" + browser.describeTabs() + "\n" + perform(page -> null);
                            }
                            default -> {
                                return "Use list, new, switch or close.";
                            }
                        }
                    } catch (RuntimeException e) {
                        return "Couldn't do that with tabs: " + rootMessage(e);
                    }
                });
    }

    /** Совсем закрыть браузер — все вкладки. Профиль остаётся. */
    public Tool close() {
        return Tool.named("browser_close")
                .describedAs("Close the browser completely — all tabs. Your logins and bookmarks stay saved. "
                        + "Use it when you're done and want to put it away; any browser tool opens it again.")
                .build(args -> {
                    if (standingNotice() != null) {
                        Question question = pendingQuestion;
                        question.accept = false;
                        question.release.countDown();
                        try {
                            await(standing, asked.get(), "closing the browser");
                        } catch (RuntimeException e) {
                            log.debug("Действие не закончилось перед закрытием браузера: {}", e.getMessage());
                        }
                    }
                    try {
                        browser.closeSession();
                        return "Browser closed. Your logins and bookmarks stay.";
                    } catch (RuntimeException e) {
                        return "Couldn't close the browser: " + rootMessage(e);
                    }
                });
    }

    public Tool bookmarks() {
        return Tool.named("browser_bookmarks")
                .describedAs("Your own bookmarks — places you kept so you can come back on your own. save keeps the current page "
                        + "(or the given address) with a note in your own words: what you like there, what you were doing. "
                        + "The note is what reminds you later, so make it yours. remove forgets one.")
                .optionalString("action", "list (default), save or remove")
                .optionalString("url", "For save: the address to keep (default: the current page). For remove: the address to forget")
                .optionalString("note", "For save: why it's yours, in your own words")
                .build(args -> {
                    String action = args.path("action").asText("list").strip().toLowerCase(Locale.ROOT);
                    String url = args.path("url").asText("").strip();
                    String note = args.path("note").asText("").strip();
                    switch (action) {
                        case "list" -> {
                            List<String> saved = bookmarkList();
                            return saved.isEmpty()
                                    ? "You haven't kept any sites yet. Save one with #browser_bookmarks (action=save) "
                                            + "when a place starts feeling like yours."
                                    : "Your bookmarks:\n" + String.join("\n", saved);
                        }
                        case "save" -> {
                            String waiting = standingNotice();
                            if (waiting != null) {
                                return waiting;
                            }
                            if (url.isEmpty()) {
                                // текущая страница — только если браузер уже открыт: поднимать его
                                // ради «страницы нет» незачем
                                if (browser.isStarted()) {
                                    try {
                                        url = browser.onPage(Page::url);
                                    } catch (RuntimeException e) {
                                        url = "";
                                    }
                                }
                                if (url == null || url.isBlank() || url.startsWith("about:")) {
                                    return "You didn't say which address to keep, and there's no page open to keep.";
                                }
                            }
                            return saveBookmarkLine(normalizeUrl(url), note);
                        }
                        case "remove", "delete", "forget" -> {
                            if (url.isEmpty()) {
                                return "You didn't say which address to forget.";
                            }
                            return removeBookmarkLine(url);
                        }
                        default -> {
                            return "Use list, save or remove.";
                        }
                    }
                });
    }

    // ───────────────────────── файлы ─────────────────────────

    public Tool download() {
        return Tool.named("browser_download")
                .describedAs("Click a download link or button and save the file to your downloads folder, the way you'd press "
                        + "\"Download\" and wait for it. Give x,y (" + scaleText() + ") or the ref of the control. It waits for the file "
                        + "to finish and comes back with the saved name — the file can then be sent to a chat or posted. "
                        + "A download started by a plain click is saved too.")
                .optionalInteger("x", xHint())
                .optionalInteger("y", yHint())
                .optionalInteger("ref", "Instead of x,y: the [ref] of the download link or button")
                .build(args -> {
                    Target target = Target.of(args);
                    if (target.isEmpty()) {
                        return "Say what to download: give x,y from the screenshot or the ref of the link or button.";
                    }
                    return perform(page -> {
                        String refusal = refusal(page, target);
                        if (refusal != null) return refusal;
                        click(page, target, MouseButton.LEFT, false);
                        return "Clicked the download link " + target.describe() + ".";
                    }, 20000);
                });
    }

    public Tool upload() {
        return Tool.named("browser_upload")
                .describedAs("Attach one of your files to the page — a photo, a screenshot, a document — the way you'd press "
                        + "\"Choose file\" and pick it in the dialog. Name the file from your gallery and say where the upload "
                        + "button is (x,y or its ref). If the button is hard to spot, give only the filename: it goes into the "
                        + "page's file field. Look at the screen afterwards: on most sites the file is only sent after you press Submit.")
                .requiredString("filename", "The file name in your gallery, e.g. browser_1234.png or a photo from your gallery")
                .optionalInteger("x", xHint())
                .optionalInteger("y", yHint())
                .optionalInteger("ref", "Instead of x,y: the [ref] of the upload button or area")
                .build(args -> {
                    String name = args.path("filename").asText("").strip();
                    if (!isPlainName(name)) {
                        return "That file name doesn't look right — use just the name, without slashes.";
                    }
                    Path file = galleryFile(name);
                    if (file == null) {
                        return "There's no file named " + name + " in your gallery.";
                    }
                    Target target = Target.of(args);
                    return perform(page -> {
                        if (target.isEmpty()) {
                            Locator field = page.locator("input[type=file]").first();
                            if (field.count() == 0) {
                                return "There's no file field on this page — say where the upload button is (x,y or its ref).";
                            }
                            field.setInputFiles(file);
                            return "Put " + name + " into the page's file field.";
                        }
                        String refusal = refusal(page, target);
                        if (refusal != null) return refusal;
                        arm(page);
                        // диалог открывается кликом, а событие о нём приходит позже:
                        // ждём его, не выпуская файл из рук
                        chooserHandled = false;
                        pendingUpload = file;
                        try {
                            click(page, target, MouseButton.LEFT, false);
                            long deadline = System.currentTimeMillis() + 3000;
                            while (!chooserHandled && System.currentTimeMillis() < deadline) {
                                page.waitForTimeout(50);
                            }
                        } finally {
                            pendingUpload = null;
                        }
                        if (chooserHandled) {
                            return "Chose " + name + " in the file dialog.";
                        }
                        // кнопка не открыла диалог: возможно, у страницы есть спрятанное поле файла
                        Locator field = page.locator("input[type=file]").first();
                        if (field.count() > 0) {
                            field.setInputFiles(file);
                            return "Put " + name + " into the page's file field.";
                        }
                        return "Clicked, but no file dialog opened. Try the page's own upload button.";
                    });
                });
    }

    public Tool saveScreenshot() {
        return Tool.named("browser_save_screenshot")
                .describedAs("Save a picture of the screen as a photo you can send — to a chat (#send_telegram_message with "
                        + "photo_filename) or as a Story (#post_story). Use it when showing beats telling: something you found, "
                        + "a page worth sharing, a thing you want a friend to see. By default it's what's on screen; "
                        + "full_page=true takes the whole page; x,y,width,height take just that part of the screen.")
                .optionalBoolean("full_page", "Capture the whole page, not just the visible part (default false)")
                .optionalInteger("x", "Left edge of the part of the screen to keep, 0..1000")
                .optionalInteger("y", "Top edge of the part to keep, 0..1000")
                .optionalInteger("width", "Width of the part to keep, 0..1000")
                .optionalInteger("height", "Height of the part to keep, 0..1000")
                .build(args -> {
                    boolean full = args.path("full_page").asBoolean(false);
                    int[] crop = cropOf(args);
                    if (crop == MISSING_CROP) {
                        return "To keep a part of the screen, give all four: x, y, width and height.";
                    }
                    String waiting = standingNotice();
                    if (waiting != null) {
                        return waiting;
                    }
                    int[] region;
                    try {
                        region = crop == null ? null : regionOf(browser.onPage(Page::viewportSize), crop);
                    } catch (RuntimeException e) {
                        return "Couldn't take the screenshot: " + rootMessage(e);
                    }
                    if (crop != null && region == null) {
                        return "That part of the screen starts beyond its edge: give x,y " + scaleText() + ".";
                    }
                    final boolean clip = region != null;
                    final int left = clip ? region[0] : 0;
                    final int top = clip ? region[1] : 0;
                    final int clipWidth = clip ? region[2] : 0;
                    final int clipHeight = clip ? region[3] : 0;
                    byte[] shot;
                    try {
                        shot = browser.onPage(page -> page.screenshot(new Page.ScreenshotOptions()
                                .setFullPage(full)
                                .setClip(clip ? new Clip(left, top, clipWidth, clipHeight) : null)
                                .setScale(ScreenshotScale.CSS)
                                .setType(ScreenshotType.PNG)
                                .setTimeout(5000)));
                    } catch (RuntimeException e) {
                        return "Couldn't take the screenshot: " + rootMessage(e);
                    }
                    if (shot == null || shot.length == 0) {
                        return "The screenshot came out empty — take a browser_screenshot to see what's on the page.";
                    }
                    try {
                        Files.createDirectories(gallery);
                        String name = "browser_" + System.currentTimeMillis() + ".png";
                        Files.write(gallery.resolve(name), shot);
                        return "Screenshot saved as " + name + ". Send it with #send_telegram_message "
                                + "(photo_filename=\"" + name + "\") or post it with #post_story.";
                    } catch (IOException e) {
                        log.warn("Не удалось сохранить снимок экрана: {}", e.getMessage());
                        return "Couldn't save the screenshot: " + e.getMessage();
                    }
                });
    }

    // ───────────────────────── время, люди, нутро страницы ─────────────────────────

    public Tool pause() {
        return Tool.named("browser_wait")
                .describedAs("Wait and look again — for a page to load, a video to play out, a reply to come. "
                        + "Use it instead of clicking again when nothing has changed yet.")
                .optionalInteger("seconds", "How long to wait, 1–120 (default 3)")
                .build(args -> {
                    int seconds = Math.clamp(args.path("seconds").asInt(3), 1, MAX_WAIT_SECONDS);
                    return perform(page -> {
                        page.waitForTimeout(seconds * 1000L);
                        return "Waited " + seconds + " s.";
                    });
                });
    }

    /** Нутро страницы — как открыть средства разработчика, только глазами. */
    public Tool pageInfo() {
        return Tool.named("browser_page_info")
                .describedAs("Look under the hood of the open page, like opening the browser's own tools: console errors, "
                        + "failed requests, the video and audio it plays, embedded frames. Read-only. Use it when something "
                        + "doesn't work or load, or to find the address of a video or track to download.")
                .build(args -> {
                    String waiting = standingNotice();
                    if (waiting != null) {
                        return waiting;
                    }
                    try {
                        return browser.onPage(page -> describeInternals(browser, page));
                    } catch (RuntimeException e) {
                        return "The browser isn't available right now: " + rootMessage(e);
                    }
                });
    }

    // ───────────────────────── как устроен шаг ─────────────────────────

    /**
     * Одно действие и взгляд на его результат. Действие и снимок идут одним
     * заходом на потоке браузера: между «нажала» и «увидела» в страницу никто
     * не влезет. Техническая ошибка (нет сети, зависание) не роняет ход — она
     * попадает в заметку, и она сама решает, что делать дальше.
     * <p>
     * Страница может ответить на действие вопросом («Удалить?») — тогда она
     * стоит, пока не получит ответ. Действие при этом остаётся стоять на
     * потоке браузера, а ей сразу возвращается сам вопрос: ответит она
     * отдельным инструментом {@link #dialog()}, и действие продолжится.
     */
    private String perform(PageAction action) {
        return perform(action, 0, null);
    }

    private String perform(PageAction action, long lingerMillis) {
        return perform(action, lingerMillis, null);
    }

    /**
     * @param lingerMillis сколько дать загрузке, начатой действием, закончиться
     * @param crop         часть экрана, которую показать увеличенной, или null
     */
    private String perform(PageAction action, long lingerMillis, int[] crop) {
        String waiting = standingNotice();
        if (waiting != null) {
            return "Nothing was done: " + waiting;
        }
        // номер вопроса читаем до запуска: иначе свежий вопрос можно принять за старый
        final long seen = asked.get();
        final CompletableFuture<Screen> work;
        try {
            work = browser.onPageAsync(page -> {
                arm(page);
                int tabs = page.context().pages().size();
                java.util.Set<String> downloadsBefore = java.util.Set.copyOf(savedDownloads);
                long navigationsBefore = browser.navigations();
                String urlBefore = page.url();
                String note;
                try {
                    note = action.run(page);
                } catch (RuntimeException e) {
                    log.debug("Действие в браузере не удалось: {}", e.getMessage());
                    note = "That didn't work: " + rootMessage(e);
                }
                settle(page, navigationsBefore, urlBefore);
                if (lingerMillis > 0) {
                    long deadline = System.currentTimeMillis() + lingerMillis;
                    while (savedDownloads.size() == downloadsBefore.size() && System.currentTimeMillis() < deadline) {
                        page.waitForTimeout(200);
                    }
                }
                String extra = downloadNote(downloadsBefore);
                if (page.context().pages().size() > tabs) {
                    extra += " A new tab opened: #browser_tabs lists it, and #browser_tabs action=switch brings it forward.";
                }
                int[] region = crop == null ? null : regionOf(page, crop);
                byte[] shot = null;
                String caption = "";
                if (screenshots) {
                    var viewport = page.viewportSize();
                    if (region == null) {
                        shot = screenshotOf(page);
                        caption = "the whole screen, " + (viewport == null ? "" : viewport.width + "x" + viewport.height + " px")
                                + ". Coordinates are " + scaleText() + ".";
                    } else {
                        shot = zoomedShot(page, region);
                        int factor = magnification(region[2], region[3], 1400);
                        caption = "part of the screen that starts at (" + crop[0] + ", " + crop[1] + "), " + crop[2] + "x" + crop[3]
                                + " on the same scale, enlarged to " + region[2] * factor + "x" + region[3] * factor
                                + " px. Not for click coordinates.";
                    }
                }
                return new Screen(note == null ? "" : note, BrowserSnapshot.capture(page), shot, extra, caption);
            });
        } catch (RuntimeException e) {
            log.warn("Браузер недоступен: {}", e.getMessage());
            return "The browser isn't available right now: " + rootMessage(e);
        }
        standing = work;
        return render(await(work, seen, "the browser action"));
    }

    /**
     * Ждёт конца действия. Если страница тем временем задала вопрос, возвращает
     * его сразу: действие остаётся стоять и продолжится после ответа.
     */
    private Screen await(CompletableFuture<Screen> work, long seen, String what) {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(ANSWER_WAIT_MINUTES + 5);
        while (!work.isDone() && asked.get() == seen) {
            if (System.nanoTime() > deadline) {
                browser.giveUp();
                throw new IllegalStateException("Браузер не ответил за " + (ANSWER_WAIT_MINUTES + 5)
                        + " минут, " + what + " не закончилось: результат неизвестен, не повторяй действие вслепую.");
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Браузер прерван", e);
            }
        }
        if (work.isDone()) {
            try {
                return work.join();
            } catch (java.util.concurrent.CompletionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IllegalStateException(cause);
            }
        }
        Question question = pendingQuestion;
        return new Screen("The page asked a question and is waiting for your answer.\n\n" + describeQuestion(question.dialog),
                null, null, "", "");
    }

    /** Текст экрана: заметка о действии и разметка; без разметки — когда страница стоит на вопросе. */
    private String render(Screen screen) {
        if (screen.snapshot() == null) {
            return screen.note();
        }
        if (screen.shot() != null) {
            ToolAttachments.image(screen.shot(), "image/jpeg", screen.caption());
        }
        String text = screen.note().isBlank() ? screen.snapshot().render(pixelCoordinates)
                : screen.note() + "\n" + screen.snapshot().render(pixelCoordinates);
        return screen.extra().isEmpty() ? text : text + (text.endsWith("\n") ? "" : "\n") + screen.extra() + "\n";
    }

    /** Действие стоит на вопросе страницы — верни текст вопроса, иначе null. */
    private String standingNotice() {
        CompletableFuture<Screen> parked = standing;
        Question question = pendingQuestion;
        if (parked == null || parked.isDone() || question == null) {
            return null;
        }
        return "The page asked a question and is waiting for your answer, so nothing else can happen in this tab. "
                + "Answer it with #browser_dialog.\n\n" + describeQuestion(question.dialog);
    }

    /** Слушает страницу: выбор файла, вопросы и загрузки. Только на потоке браузера. */
    private void arm(Page page) {
        if (!armed.add(page)) {
            return;
        }
        page.onFileChooser(chooser -> {
            Path chosen = pendingUpload;
            if (chosen == null) {
                return;
            }
            chooserHandled = true;
            chooser.setFiles(chosen);
        });
        page.onDownload(this::saveDownload);
        page.onDialog(dialog -> {
            Question question = new Question(dialog);
            pendingQuestion = question;
            asked.incrementAndGet();
            // ожидание ответа вынесено из обработчика: Playwright-диспетчер —
            // один на все вкладки, и блокировка на 5 минут замораживала бы
            // действия во всех остальных вкладках
            answerExecutor.execute(() -> {
                boolean answered;
                try {
                    answered = question.release.await(ANSWER_WAIT_MINUTES, TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    answered = false;
                }
                try {
                    if (!answered) {
                        log.info("Страница ждала ответа дольше {} минут — вопрос закрыт отказом", ANSWER_WAIT_MINUTES);
                        dialog.dismiss();
                    } else if (question.accept) {
                        dialog.accept(question.text);
                    } else {
                        dialog.dismiss();
                    }
                } catch (RuntimeException e) {
                    log.debug("Не удалось закрыть вопрос страницы: {}", e.getMessage());
                }
            });
        });
    }

    /** Один служебный поток для ожиданий ответов на вопросы страниц. */
    private final java.util.concurrent.ExecutorService answerExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "raine-browser-dialog");
                t.setDaemon(true);
                return t;
            });

    private String describeQuestion(Dialog dialog) {
        String type = dialog.type() == null ? "question" : dialog.type();
        String text = "The page asks: [" + type + "] \"" + (dialog.message() == null ? "" : dialog.message()) + "\"";
        if ("prompt".equals(dialog.type()) && dialog.defaultValue() != null && !dialog.defaultValue().isEmpty()) {
            text += " (it suggests: \"" + dialog.defaultValue() + "\")";
        }
        return text + ". Answer with #browser_dialog: action=accept presses OK, action=dismiss presses Cancel"
                + ("prompt".equals(dialog.type()) ? ", text is what you type in." : ".");
    }

    /** Любая загрузка сохраняется в её папку, как это делает браузер человека. Только на потоке браузера. */
    private void saveDownload(Download download) {
        try {
            Path dir = gallery.resolve("downloads");
            Files.createDirectories(dir);
            String suggested = download.suggestedFilename();
            String name = suggested == null || suggested.isBlank() ? "download" : Path.of(suggested).getFileName().toString();
            Path saved = dir.resolve(System.currentTimeMillis() + "-" + name);
            download.saveAs(saved);
            savedDownloads.addLast(saved.getFileName().toString());
            while (savedDownloads.size() > 30) {
                savedDownloads.pollFirst();
                // при подрезке сдвигаются индексы отсчёта в downloadNote:
                // раньше «до 30» сообщалось, теперь «ничего нового»
            }
        } catch (RuntimeException | IOException e) {
            log.warn("Не удалось сохранить загрузку: {}", e.getMessage());
        }
    }

    /** Что загрузилось с момента отсчёта — она узнаёт об этом вместе с новым экраном. */
    private synchronized String downloadNote(java.util.Set<String> before) {
        // снимок имён вместо индекса: подрезка очереди не сдвигает смысл отсчёта
        List<String> fresh = savedDownloads.stream().filter(name -> !before.contains(name)).toList();
        return fresh.isEmpty() ? ""
                : " Download finished: " + String.join(", ", fresh) + " — it's in your downloads folder (gallery/downloads).";
    }

    /**
     * Снимок того, что на экране. JPEG: тот же кадр легче PNG в несколько раз.
     * Снимок остаётся чистым, каким его сделал браузер: сетка координат поверх
     * картинки проверялась и только мешала модели попадать в цель.
     */
    private static byte[] screenshotOf(Page page) {
        try {
            return page.screenshot(new Page.ScreenshotOptions().setScale(ScreenshotScale.CSS)
                    .setType(ScreenshotType.JPEG).setQuality(85).setTimeout(3000));
        } catch (RuntimeException e) {
            log.debug("Не удалось снять экран: {}", e.getMessage());
            return null;
        }
    }

    /** Картинку в JPEG заданного качества: мелкий текст на увеличенном снимке должен остаться читаемым. */
    static byte[] jpeg(BufferedImage image, float quality) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("jpg").next();
        var out = new java.io.ByteArrayOutputStream();
        try (var stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(quality);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), parameters);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    /** Часть экрана увеличенной — так человек присматривается к мелкому. */
    private static byte[] zoomedShot(Page page, int[] crop) {
        try {
            byte[] region = page.screenshot(new Page.ScreenshotOptions()
                    .setClip(new Clip(crop[0], crop[1], crop[2], crop[3])).setScale(ScreenshotScale.CSS).setTimeout(3000));
            return magnify(region, 1400);
        } catch (RuntimeException e) {
            log.debug("Не удалось снять часть экрана: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Увеличивает картинку так, чтобы её длинная сторона стала примерно
     * {@code target} пикселей (не меньше чем вдвое), и отдаёт JPEG.
     */
    static byte[] magnify(byte[] image, int target) {
        try {
            BufferedImage source = ImageIO.read(new java.io.ByteArrayInputStream(image));
            if (source == null) {
                return image;
            }
            int longest = Math.max(source.getWidth(), source.getHeight());
            int factor = magnification(source.getWidth(), source.getHeight(), target);
            BufferedImage scaled = new BufferedImage(source.getWidth() * factor, source.getHeight() * factor,
                    BufferedImage.TYPE_INT_RGB);
            var graphics = scaled.createGraphics();
            graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                    java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, scaled.getWidth(), scaled.getHeight(), null);
            graphics.dispose();
            return jpeg(scaled, 0.9f);
        } catch (RuntimeException | IOException e) {
            log.debug("Не удалось увеличить снимок: {}", e.getMessage());
            return image;
        }
    }

    /** Заданы не все четыре координаты области: x, y, width, height нужны вместе. */
    private static final int[] MISSING_CROP = {-1};

    /**
     * x,y,width,height из аргументов — в шкале модели. null — их нет,
     * {@link #MISSING_CROP} — заданы не все.
     */
    private static int[] cropOf(JsonNode args) {
        int x = args.path("x").asInt(-1);
        int y = args.path("y").asInt(-1);
        int width = args.path("width").asInt(0);
        int height = args.path("height").asInt(0);
        if (x >= 0 && y >= 0 && width > 0 && height > 0) {
            return new int[] {x, y, width, height};
        }
        return x >= 0 || y >= 0 || width > 0 || height > 0 ? MISSING_CROP : null;
    }

    /** Область из шкалы модели в пиксели экрана; null — она начинается за краем. */
    private int[] regionOf(Page page, int[] crop) {
        int[] at = pixelsOf(page, new Spot(crop[0], crop[1]));
        if (at == null) {
            return null;
        }
        var viewport = page.viewportSize();
        return new int[] {at[0], at[1], lengthOf(crop[2], viewport.width), lengthOf(crop[3], viewport.height)};
    }

    /** То же, когда под рукой только размер экрана; null — область начинается за краем. */
    private int[] regionOf(com.microsoft.playwright.options.ViewportSize viewport, int[] crop) {
        if (viewport == null) {
            return null;
        }
        int x = pixelCoordinates ? crop[0] : (int) Math.round(crop[0] / 1000.0 * viewport.width);
        int y = pixelCoordinates ? crop[1] : (int) Math.round(crop[1] / 1000.0 * viewport.height);
        if (x >= viewport.width || y >= viewport.height) {
            return null;
        }
        return new int[] {x, y, lengthOf(crop[2], viewport.width), lengthOf(crop[3], viewport.height)};
    }

    /** Точка страницы в шкале модели — теми же числами, какими она сама её назвала бы. */
    private String spotName(int pixelX, int pixelY, int width, int height) {
        if (pixelCoordinates || width <= 0 || height <= 0) {
            return "(" + pixelX + ", " + pixelY + ")";
        }
        return "(" + Math.round(pixelX / (double) width * 1000) + ", " + Math.round(pixelY / (double) height * 1000) + ")";
    }

    /** Во сколько раз увеличить область, чтобы её длинная сторона стала около {@code target} пикселей. */
    static int magnification(int width, int height, int target) {
        return Math.clamp((int) Math.round(target / (double) Math.max(1, Math.max(width, height))), 2, 4);
    }

    /**
     * Дать странице доделать то, что начал клик: перейти, догрузиться,
     * нарисоваться. Человек не снимает глаз с экрана, а она получает один
     * кадр — и он не должен показывать прежнюю страницу там, где уже ушла
     * новая, или пустоту там, где сайт ещё рисуется.
     */
    private void settle(Page page, long navigationsBefore, String urlBefore) {
        page.waitForTimeout(250);
        boolean navigating = browser.navigations() != navigationsBefore;
        // запрос на переход ушёл, а новая страница ещё не встала на место
        long deadline = System.currentTimeMillis() + 8000;
        while (navigating && page.url().equals(urlBefore) && System.currentTimeMillis() < deadline) {
            page.waitForTimeout(100);
        }
        try {
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED,
                    new Page.WaitForLoadStateOptions().setTimeout(navigating ? 8000 : 1500));
            if (navigating) {
                page.waitForLoadState(com.microsoft.playwright.options.LoadState.LOAD,
                        new Page.WaitForLoadStateOptions().setTimeout(4000));
            }
        } catch (TimeoutError ignored) {
            // страница всё ещё грузится — она увидит это на снимке и решит, ждать ли
        }
        if (!page.url().startsWith("about:")) {
            // сайт, который рисуется скриптами, после загрузки ещё пустой
            deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline && looksBlank(page)) {
                page.waitForTimeout(250);
            }
        }
        page.waitForTimeout(150);
    }

    /** На экране ещё ничего нет: ни текста, ни картинки, ни кнопки. */
    private static boolean looksBlank(Page page) {
        try {
            return !Boolean.TRUE.equals(page.evaluate("document.body && (document.body.innerText.trim().length > 0 "
                    + "|| document.querySelector('canvas, img, video, svg, input, button'))"));
        } catch (RuntimeException e) {
            // страница меняется прямо сейчас — значит, уже не пустая
            return false;
        }
    }

    private static String describeInternals(Browser browser, Page page) {
        StringBuilder out = new StringBuilder("<page_info url=\"").append(page.url())
                .append("\" title=\"").append(page.title() == null ? "" : page.title()).append("\">\n");
        List<String> errors = browser.consoleLogs(12, "error");
        List<String> warnings = browser.consoleLogs(6, "warning");
        out.append("Console errors");
        out.append(errors.isEmpty() ? ": none.\n" : ":\n");
        for (String line : errors) out.append("- ").append(line).append('\n');
        if (!warnings.isEmpty()) {
            out.append("Console warnings:\n");
            for (String line : warnings) out.append("- ").append(line).append('\n');
        }
        List<String> failed = browser.networkActivity(60, null, "").stream()
                .filter(line -> line.contains("FAILED") || line.contains("→ 4") || line.contains("→ 5")).toList();
        out.append("Failed requests");
        out.append(failed.isEmpty() ? ": none in the recent ones.\n" : ":\n");
        for (String line : failed) out.append("- ").append(line).append('\n');
        try {
            Object media = page.evaluate("""
                    Array.from(document.querySelectorAll('video, audio')).map(m => ({
                      kind: m.tagName.toLowerCase(), src: m.currentSrc || m.src || '',
                      duration: Number.isFinite(m.duration) ? Math.round(m.duration) : null,
                      readyState: m.readyState, paused: m.paused, width: m.videoWidth || 0, height: m.videoHeight || 0
                    }))""");
            out.append("Media on page:\n");
            boolean any = false;
            for (JsonNode item : MAPPER.valueToTree(media)) {
                any = true;
                boolean loaded = item.path("readyState").asInt(0) >= 1;
                String duration = !loaded ? "not loaded yet"
                        : item.path("duration").isNull() || item.path("duration").isMissingNode()
                        ? "live" : clock(item.path("duration").asInt(0));
                out.append("- ").append(item.path("kind").asText()).append(' ').append(duration)
                        .append(loaded && item.path("paused").asBoolean(true) ? ", paused" : loaded ? ", playing" : "");
                if (item.path("width").asInt(0) > 0) {
                    out.append(", ").append(item.path("width").asInt()).append('x').append(item.path("height").asInt());
                }
                String src = item.path("src").asText("");
                out.append(src.isEmpty() ? "" : " — " + src).append('\n');
            }
            if (!any) out.append("- none.\n");
        } catch (RuntimeException e) {
            out.append("Media on page: couldn't be read.\n");
        }
        List<Frame> frames = page.frames().stream().filter(frame -> frame != page.mainFrame()).toList();
        out.append("Embedded frames");
        out.append(frames.isEmpty() ? ": none.\n" : ":\n");
        for (Frame frame : frames) {
            String url = frame.url();
            out.append("- ").append(url == null || url.isBlank() ? "(empty)" : url).append('\n');
        }
        return out.append("</page_info>").toString();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    private static String clock(int seconds) {
        return seconds >= 3600 ? "%d:%02d:%02d".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60)
                : "%d:%02d".formatted(seconds / 60, seconds % 60);
    }

    /** Поиск по тексту страницы, как Ctrl+F: считает совпадения, подсвечивает первое и приносит его на экран. */
    private static JsonNode findOnPage(Page page, String query) {
        Object found = page.evaluate("""
                (query) => {
                  const shown = (el) => {
                    if (el.closest('[inert]')) return false;
                    if (el.checkVisibility) return el.checkVisibility({checkOpacity: true, checkVisibilityCSS: true});
                    const st = getComputedStyle(el);
                    return st.visibility === 'visible' && st.opacity !== '0';
                  };
                  const skip = /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|TEXTAREA)$/;
                  const matches = [];
                  const needle = query.toLowerCase();
                  const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
                  for (let node = walker.nextNode(); node && matches.length < 500; node = walker.nextNode()) {
                    const el = node.parentElement;
                    if (!el || skip.test(el.tagName) || !shown(el)) continue;
                    const text = node.nodeValue;
                    const lower = text.toLowerCase();
                    let from = 0, at;
                    while (matches.length < 500 && (at = lower.indexOf(needle, from)) >= 0) {
                      matches.push([node, at]);
                      from = at + query.length;
                    }
                  }
                  if (!matches.length) return {count: 0, x: -1, y: -1};
                  const [node, at] = matches[0];
                  const range = document.createRange();
                  range.setStart(node, at);
                  range.setEnd(node, at + query.length);
                  const selection = window.getSelection();
                  selection.removeAllRanges();
                  selection.addRange(range);
                  node.parentElement.scrollIntoView({block: 'center'});
                  const box = range.getBoundingClientRect();
                  return {count: matches.length, x: Math.round(box.left + box.width / 2), y: Math.round(box.top + box.height / 2),
                    width: window.innerWidth, height: window.innerHeight};
                }
                """, query);
        try {
            return MAPPER.readTree(MAPPER.writeValueAsString(found));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Не удалось разобрать результат поиска", e);
        }
    }

    // ───────────────────────── мелочи ─────────────────────────

    /** Адресная строка сама решает, адрес ей дали или вопрос: слово без точки — в поиск. */
    static String targetFor(String text) {
        String trimmed = text.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Пустой адрес");
        }
        return looksLikeAddress(trimmed) ? normalizeUrl(trimmed)
                : SEARCH_BASE + URLEncoder.encode(trimmed, StandardCharsets.UTF_8);
    }

    static boolean looksLikeAddress(String text) {
        if (text.startsWith("about:") || text.startsWith("http://") || text.startsWith("https://")) {
            return true;
        }
        if (text.contains(" ") || text.contains("://")) {
            return false;
        }
        return BARE_ADDRESS.matcher(text).matches() || text.startsWith("localhost");
    }

    /**
     * Имена клавиш приводятся к тем, что понимает браузер: «esc» → Escape,
     * «ctrl+a» → Control+a, «cmd+c» → Meta+c. Человек пишет как ему удобно.
     */
    static String normalizeKey(String raw) {
        String key = raw.strip();
        if (key.endsWith("++")) {
            key = key.substring(0, key.length() - 2) + "+Equal";
        }
        String[] parts = key.split("\\+", -1);
        if (parts.length == 0 || (parts.length == 1 && parts[0].isEmpty())) {
            throw new IllegalArgumentException("no key given");
        }
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            out.add(switch (part.toLowerCase(Locale.ROOT)) {
                case "ctrl", "control" -> "Control";
                case "shift" -> "Shift";
                case "alt", "option" -> "Alt";
                case "cmd", "command", "meta", "super", "win", "windows" -> "Meta";
                case "esc" -> "Escape";
                case "enter", "return" -> "Enter";
                case "space", "spacebar" -> "Space";
                case "del" -> "Delete";
                case "ins" -> "Insert";
                case "up", "arrowup" -> "ArrowUp";
                case "down", "arrowdown" -> "ArrowDown";
                case "left", "arrowleft" -> "ArrowLeft";
                case "right", "arrowright" -> "ArrowRight";
                case "minus", "-" -> "Minus";
                case "plus", "+", "=" -> "Equal";
                case "pgup", "pageup" -> "PageUp";
                case "pgdn", "pagedown" -> "PageDown";
                default -> part.length() == 1 ? part
                        : Character.toUpperCase(part.charAt(0)) + part.substring(1).toLowerCase(Locale.ROOT);
            });
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("no key given");
        }
        // ctrl+C и ctrl+c — одна и та же комбинация, а рука жмёт строчную.
        // Один Shift — не в счёт: shift+a и есть заглавная A.
        boolean shortcut = out.stream().anyMatch("Control"::equals) || out.stream().anyMatch("Alt"::equals)
                || out.stream().anyMatch("Meta"::equals);
        if (shortcut) {
            out.replaceAll(part -> part.length() == 1 ? part.toLowerCase(Locale.ROOT) : part);
        }
        return String.join("+", out);
    }

    private static MouseButton mouseButton(String name) {
        return switch (name) {
            case "left" -> MouseButton.LEFT;
            case "right" -> MouseButton.RIGHT;
            case "middle" -> MouseButton.MIDDLE;
            default -> null;
        };
    }

    private static String capitalize(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /** Файл из её галереи — или из папки загрузок внутри неё. */
    private Path galleryFile(String name) {
        Path direct = gallery.resolve(name);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path downloaded = gallery.resolve("downloads").resolve(name);
        return Files.isRegularFile(downloaded) ? downloaded : null;
    }

    private static boolean isPlainName(String name) {
        return !name.isEmpty() && !name.contains("/") && !name.contains("\\") && !name.contains("..");
    }

    /** Её сайты: строка на адрес, с её пометкой. */
    private List<String> bookmarkList() {
        try {
            if (!Files.exists(bookmarks)) {
                return List.of();
            }
            List<String> kept = new ArrayList<>();
            for (String line : Files.readAllLines(bookmarks)) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty()) {
                    kept.add(trimmed);
                }
            }
            return kept.size() > MAX_BOOKMARKS
                    ? kept.subList(kept.size() - MAX_BOOKMARKS, kept.size())
                    : kept;
        } catch (IOException e) {
            log.debug("Закладки не прочитались: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Сохраняет адрес. Тот же адрес перезаписывается — иначе список заполнился бы
     * одним и тем же сайтом на десять строк, а пометка у неё каждый раз своя.
     */
    private synchronized String saveBookmarkLine(String url, String note) {
        try {
            // заметка от модели: перевод строки сделал бы из одной закладки
            // несколько строк списка
            String cleanUrl = normalizeUrl(url).replaceAll("[\\r\\n]+", " ");
            String cleanNote = note.replaceAll("[\\r\\n]+", " ").strip();
            List<String> kept = new ArrayList<>(bookmarkList());
            kept.removeIf(line -> line.startsWith("- " + cleanUrl + " ") || line.equals("- " + cleanUrl));
            kept.add(cleanNote.isEmpty() ? "- " + cleanUrl : "- " + cleanUrl + " — " + cleanNote);
            if (kept.size() > MAX_BOOKMARKS) {
                kept = new ArrayList<>(kept.subList(kept.size() - MAX_BOOKMARKS, kept.size()));
            }
            Path parent = bookmarks.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(bookmarks, kept, StandardCharsets.UTF_8);
            return "Kept " + cleanUrl + (cleanNote.isEmpty() ? "." : " with your note.");
        } catch (IOException e) {
            log.warn("Не удалось сохранить закладку: {}", e.getMessage());
            return "Couldn't keep that address: " + e.getMessage();
        }
    }

    private synchronized String removeBookmarkLine(String url) {
        List<String> kept = new ArrayList<>(bookmarkList());
        String wanted = normalizeUrl(url);
        boolean removed = kept.removeIf(line -> line.equals("- " + wanted) || line.startsWith("- " + wanted + " — "));
        if (!removed) {
            return "There's no bookmark for " + wanted + ".";
        }
        try {
            Files.write(bookmarks, kept, StandardCharsets.UTF_8);
            return "Forgot " + wanted + ".";
        } catch (IOException e) {
            log.warn("Не удалось убрать закладку: {}", e.getMessage());
            return "Couldn't forget that address: " + e.getMessage();
        }
    }

    private static String normalizeUrl(String url) {
        String trimmed = url.strip();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("about:")) {
            return trimmed;
        }
        return "https://" + trimmed;
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }
}
