package ru.rainedev.raine.browser;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.ConsoleMessage;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

/**
 * Тело для браузера: живой Firefox под управлением Playwright.
 * <p>
 * Профиль постоянный — в нём остаются входы на сайты,
 * так что логиниться заново после перезапуска не нужно. Профиль у каждого
 * движка свой: они несовместимы между собой. Браузер открывается лениво, при
 * первом же действии, и закрывается вместе с приложением.
 * <p>
 * <b>Поток.</b> Playwright требует, чтобы все обращения к одному экземпляру
 * шли из одного потока, а бот живёт на виртуальных потоках. Поэтому браузер
 * держит свой единственный поток, и вся работа с ним идёт через
 * {@link #onPage(Function)} — вызывающий поток (виртуальный) просто ждёт
 * результата.
 */
public final class Browser implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Browser.class);

    /** Сколько ждать закрытия браузера при остановке, чтобы не висеть вечно. */
    private static final long CLOSE_TIMEOUT_SECONDS = 20;

    /** Xvfb процесс для виртуального дисплея (если используется). */
    private Process xvfbProcess = null;

    /** Порт для Xvfb (если используется). */
    private int xvfbDisplay = 0;

    /** Таймаут действий на странице: загрузка, ожидание элемента. */
    private static final double PAGE_TIMEOUT_MS = 30_000;

    /**
     * Флаги запуска Chromium: первый убирает приметку автоматизации, второй
     * спасает в контейнере с маленькой общей памятью, остальные — чтобы не
     * предлагал «сделать его основным» при каждом старте. Firefox такие флаги
     * не понимает, ему нужны свои.
     */
    private static final List<String> CHROMIUM_ARGS = List.of(
            "--disable-blink-features=AutomationControlled",
            "--disable-dev-shm-usage",
            "--no-first-run",
            "--no-default-browser-check");

    /**
     * Настройки Firefox: убрать первый запуск, телеметрию и вкладку «Что нового»
     * — пустой профиль, который на первом же сайте показывает служебные страницы,
     * выглядит не как браузер человека.
     */
    private static final Map<String, Object> FIREFOX_PREFS = Map.of(
            "browser.shell.checkDefaultBrowser", false,
            "browser.startup.homepage_override.mstone", "ignore",
            "datareporting.policy.dataSubmissionEnabled", false,
            "toolkit.telemetry.enabled", false,
            "app.shield.optoutstudies.enabled", false,
            // Playwright включает marionette/webdriver-режим на уровне браузера:
            // без этих префов navigator.webdriver остаётся true и Google/TikTok
            // видят автоматизацию раньше, чем срабатывает любой init-script
            "dom.webdriver.enabled", false,
            "marionette.enabled", false,
            "privacy.resistFingerprinting", false);

    /**
     * Глубокий стелс для Firefox: маскирует все основные векторы фингерпринтинга,
     * по которым сайты отличают автоматизацию от живого браузера.
     * <p>
     * Скрипт внедряется через {@code context.addInitScript} — выполняется до
     * любого JS на странице, в том числе в подфреймах (плеер часто в
     * отдельном iframe).
     */
    private static final String STEALTH_SCRIPT = """
            // Безопасный defineProperty: сайты (TikTok) сами переопределяют
            // navigator-поля, и наш бросок TypeError убивал весь скрипт целиком —
            // все последующие маскировки не применялись, а капча фейлилась.
            const safeDefine = (obj, prop, descriptor) => {
                try {
                    const current = Object.getOwnPropertyDescriptor(obj, prop);
                    if (current && !current.configurable) return;   // уже занято сайтом — не трогаем
                    descriptor.configurable = true;
                    Object.defineProperty(obj, prop, descriptor);
                } catch (e) { /* свойство не переопределяется — живём как есть */ }
            };
            // ===== navigator.webdriver =====
            // У обычного браузера false, у автоматизированного — true.
            // Важно: возвращаем ровно false (boolean), не undefined — typeof проверка.
            safeDefine(navigator, 'webdriver', {get: () => false});

            // ===== navigator.languages =====
            // У автоматизации часто только ['en-US'].
            safeDefine(navigator, 'languages', {
                get: () => Object.freeze(['ru-RU', 'ru', 'en-US', 'en'])
            });

            // ===== navigator.hardwareConcurrency =====
            // Headless/боты часто выдают 1 или 2. Реальный десктоп — 4–16.
            safeDefine(navigator, 'hardwareConcurrency', {get: () => 8});

            // ===== navigator.platform =====
            // Должен совпадать с ОС.
            safeDefine(navigator, 'platform', {get: () => 'Linux x86_64'});

            // ===== navigator.deviceMemory =====
            // В Firefox есть, в headless часто 0.25/0.5 — явная примета.
            safeDefine(navigator, 'deviceMemory', {get: () => 8});

            // ===== navigator.maxTouchPoints =====
            // На десктопе 0, на тачскринах >0. Боты иногда оставляют 0 в headless — ок,
            // но лучше явно задать.
            safeDefine(navigator, 'maxTouchPoints', {get: () => 0});

            // ===== navigator.vendor / vendorSub =====
            // Firefox: vendor пустой, vendorSub пустой. Chromium — "Google Inc.".
            // Не подделываем под Chrome — это сразу сгорит. Оставляем как в Firefox.
            // safeDefine(navigator, 'vendor', {get: () => ''});
            // safeDefine(navigator, 'vendorSub', {get: () => ''});

            // ===== navigator.product / productSub =====
            safeDefine(navigator, 'product', {get: () => 'Gecko'});
            safeDefine(navigator, 'productSub', {get: () => '20030107'});

            // ===== navigator.userAgentData (Client Hints) =====
            // Если есть — подменяем brands/mobile/platform.
            if (navigator.userAgentData) {
                try {
                    safeDefine(navigator.userAgentData, 'brands', {
                        get: () => Object.freeze([
                            {brand: 'Firefox', version: '120'},
                            {brand: 'Not:A-Brand', version: '8'}
                        ])
                    });
                    safeDefine(navigator.userAgentData, 'mobile', {get: () => false});
                    safeDefine(navigator.userAgentData, 'platform', {get: () => 'Linux'});
                } catch (e) {}
            }

            // ===== window.Notification =====
            // В headless может отсутствовать — в живом Firefox на Linux есть всегда.
            if (typeof window.Notification === 'undefined') {
                window.Notification = {
                    permission: 'default',
                    requestPermission: () => Promise.resolve('default')
                };
            }

            // ===== screen =====
            // Headless часто отдаёт 800x600 или 0x0. Реальное значение вычисляем
            // из окна: экран обязан быть не меньше окна, иначе Google ловит
            // рассинхрон «окно 1280, экран 1920 у одного монитора» и режет вход.
            try {
                const w = Math.max(innerWidth, 1280);
                const h = Math.max(innerHeight, 800);
                safeDefine(screen, 'width', {get: () => w});
                safeDefine(screen, 'height', {get: () => h + 40});
                safeDefine(screen, 'availWidth', {get: () => w});
                safeDefine(screen, 'availHeight', {get: () => h});
                safeDefine(screen, 'colorDepth', {get: () => 24});
                safeDefine(screen, 'pixelDepth', {get: () => 24});
                safeDefine(screen, 'deviceXDPI', {get: () => 96});
                safeDefine(screen, 'deviceYDPI', {get: () => 96});
                safeDefine(screen, 'logicalXDPI', {get: () => 96});
                safeDefine(screen, 'logicalYDPI', {get: () => 96});
            } catch (e) {}

            // ===== Canvas fingerprinting =====
            // getImageData — вектор фингерпринтинга. Шумим только в возвращаемой
            // копии и никогда не трогаем сам canvas: иначе портится всё, что на
            // нём нарисовано, включая капчи и игры, и страница ломается.
            (() => {
                const origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
                CanvasRenderingContext2D.prototype.getImageData = function (x, y, w, h) {
                    const imgData = origGetImageData.apply(this, arguments);
                    const data = imgData.data;
                    for (let i = 0; i < data.length; i += 4) {
                        if (Math.random() < 0.002) {
                            data[i] = (data[i] + 1) & 0xff; // R
                        }
                    }
                    return imgData;
                };
            })();

            // ===== navigator.plugins =====
            // У системного Firefox на Linux всегда есть встроенный PDF-viewer.
            // Пустой список plugins — примета автоматизации.
            try {
                safeDefine(navigator, 'plugins', {
                    get: () => {
                        const pdf = {
                            name: 'PDF Viewer', description: 'Portable Document Format',
                            filename: 'internal-pdf-viewer', length: 1
                        };
                        const list = [pdf];
                        list.item = i => list[i] || null;
                        list.namedItem = n => list.find(p => p.name === n) || null;
                        list.refresh = () => {};
                        return list;
                    }
                });
                safeDefine(navigator, 'mimeTypes', {
                    get: () => {
                        const m = [{ type: 'application/pdf', suffixes: 'pdf', description: 'Portable Document Format' }];
                        m.item = i => m[i] || null;
                        m.namedItem = n => m.find(x => x.type === n) || null;
                        return m;
                    }
                });
            } catch (e) {}

            // ===== Следы автоматизации в window =====
            // Playwright и juggler оставляют свойства на window и прототипах.
            try {
                for (const key of Object.keys(window)) {
                    if (/playwright|pw_?bundled|__pw|juggler|marionette/i.test(key)) {
                        try { delete window[key]; } catch (e) {}
                    }
                }
                // document-свойства, характерные для патченной сборки
                try { delete document.__playwright_evaluation_script; } catch (e) {}
                safeDefine(document, '__playwright_evaluation_script', {
                    get: () => undefined, configurable: true
                });
            } catch (e) {}

            // ===== Canvas fingerprinting =====
            // VENDOR/RENDERER — выдают драйвер GPU. Подменяем на общие.
            (() => {
                if (typeof WebGLRenderingContext !== 'undefined') {
                    const getParameter = WebGLRenderingContext.prototype.getParameter;
                    WebGLRenderingContext.prototype.getParameter = function (param) {
                        // 37445 = UNMASKED_VENDOR_WEBGL, 37446 = UNMASKED_RENDERER_WEBGL
                        if (param === 37445) return 'Mozilla';
                        if (param === 37446) return 'Mozilla';
                        return getParameter.apply(this, arguments);
                    };
                }
                // WebGL2
                if (typeof WebGL2RenderingContext !== 'undefined') {
                    const getParameter = WebGL2RenderingContext.prototype.getParameter;
                    WebGL2RenderingContext.prototype.getParameter = function (param) {
                        if (param === 37445) return 'Mozilla';
                        if (param === 37446) return 'Mozilla';
                        return getParameter.apply(this, arguments);
                    };
                }
            })();

            // ===== Battery API =====
            // navigator.getBattery() — может выдать уникальный заряд/статус.
            // В Firefox на десктопе часто нет, но если есть — подменяем.
            (() => {
                if (navigator.getBattery) {
                    const origGetBattery = navigator.getBattery.bind(navigator);
                    navigator.getBattery = () => Promise.resolve({
                        charging: true,
                        chargingTime: 0,
                        dischargingTime: Infinity,
                        level: 1,
                        addEventListener: () => {},
                        removeEventListener: () => {},
                        dispatchEvent: () => true
                    });
                }
            })();

            // Часовой пояс задаётся через context.setTimezoneId и берётся из
            // настроек. Здесь его подменять нельзя: при другом поясе страница
            // увидит противоречие между JS и заголовками.
            """;

    /**
     * Дополнительно только для Chromium: {@code window.chrome} у него есть, и
     * антибот проверяет его наличие. Firefox такой подделки не простит — у него
     * этого объекта отродясь нет, и он стал бы приметой.
     */
    private static final String STEALTH_SCRIPT_CHROMIUM = """
            Object.defineProperty(navigator, 'webdriver', {get: () => false});
            window.chrome = window.chrome || {runtime: {}};
            """;

    private final Config.Browser config;
    private volatile ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /**
     * Сколько ждать одно действие. Долгая лента или ожидание элемента
     * укладываются с запасом, а настоящее зависание обрывается, а не тянет
     * за собой всю жизнь.
     */
    private static final long ACTION_TIMEOUT_MINUTES = 10;
    /**
     * Первый запуск браузера ограничен отдельно: зависший старт (занятый
     * профиль, чужой процесс, битый лок) не должен держать её жизнь десять
     * минут. Уже открытый браузер получает обычный, длинный лимит.
     */
    private static final long LAUNCH_TIMEOUT_SECONDS = 90;
    /** Один раз уже зависли: новые действия не ставим в очередь бесконечно. */
    private volatile boolean wedged;

    // всё ниже живёт и меняется только на потоке браузера
    private Playwright playwright;
    private BrowserContext context;
    private Page page;
    private String engine;
    private boolean headless;

    /**
     * Что происходило на страницах: консоль, сеть и переходы. Это не память
     * и не управление, а глаза и уши на случай, если сайт молча не работает
     * или капча не пускает: тогда видно, какой запрос упал и что сказала
     * консоль. Кольцевые буферы, чтобы долгая жизнь не съела память.
     */
    private static final int MAX_DIAGNOSTIC_ENTRIES = 300;
    private static final int MAX_VISITED = 200;
    private final java.util.concurrent.ConcurrentLinkedDeque<ConsoleEntry> consoleEntries =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.concurrent.ConcurrentLinkedDeque<NetworkEntry> networkEntries =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.concurrent.ConcurrentLinkedDeque<String> visited =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    /** Сколько раз страница получала запрос на переход (главный фрейм, документ). */
    private final java.util.concurrent.atomic.AtomicLong navigations = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.Set<Page> diagnosed =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    /** Одна запись консоли страницы. */
    public record ConsoleEntry(long at, String level, String text, String url, int line) {}

    /** Один запрос или ответ страницы. */
    public record NetworkEntry(long at, String method, String url, String resourceType, int status, String failure) {}

    public Browser(Config.Browser config) {
        this.config = config;
        this.executor = newExecutor();
    }

    /** Один поток браузера. Пересоздаётся, если прежний завис. */
    private static ExecutorService newExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "raine-browser");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Если предыдущее действие не уложилось в таймаут, поток браузера мог
     * остаться в нативной библиотеке навсегда. Тогда его не спасти, но можно
     * бросить и поднять новый: лучше заново открыть браузер, чем остаться
     * без него до перезапуска всего бота.
     */
    private synchronized void recoverIfWedged() {
        if (!wedged) {
            return;
        }
        log.warn("Браузер завис в прошлом действии — перезапускаю его поток");
        ExecutorService old = executor;
        try {
            old.shutdownNow();
        } catch (Exception ignored) {
            // старый поток всё равно уже не наш
        }
        // Зависший браузер всё ещё держит профиль: без этого новый запуск
        // честно упрётся в занятый профиль и будет ждать вечно. Гасим именно
        // свои процессы этого профиля, не чужие браузеры.
        killProfileProcesses(profilePath());
        executor = newExecutor();
        // профиль и Playwright остаются за прежним потоком; начнём с чистого
        playwright = null;
        context = null;
        page = null;
        wedged = false;
    }

    public boolean isEnabled() {
        return config.enabled();
    }

    public Path profilePath() {
        return config.profileFor().toAbsolutePath().normalize();
    }

    /**
     * Путь к бинарнику движка, которым управляет Playwright.
     * <p>
     * Нужен, чтобы открыть то же окно и тот же профиль обычным процессом, без
     * автоматизации: сайты не видят робота и пускают войти, а вход остаётся в
     * профиле — дальше им пользуется она. Версии обязаны совпадать: Firefox 137
     * не открывает профиль, созданный Firefox 159 (проверено).
     */
    public static Path engineBinary(Config.Browser config) {
        if ("camoufox".equals(config.engineName())) {
            Path binary = camoufoxBinary();
            if (binary != null) return binary;
        }
        try (Playwright playwright = Playwright.create()) {
            BrowserType type = switch (config.engineName()) {
                case "chromium" -> playwright.chromium();
                case "webkit" -> playwright.webkit();
                default -> playwright.firefox();
            };
            return Path.of(type.executablePath());
        }
    }

    /**
     * Бинарь Camoufox (антидетект Firefox): под ~/.cache/camoufox/browsers/official,
     * подпапка версии, файл camoufox. null — не установлен.
     */
    static Path camoufoxBinary() {
        Path cache = Path.of(System.getProperty("user.home"), ".cache", "camoufox", "browsers", "official");
        if (!Files.isDirectory(cache)) return null;
        try (var versions = Files.list(cache)) {
            return versions.filter(Files::isDirectory)
                    .max(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .map(dir -> dir.resolve("camoufox"))
                    .filter(Files::exists)
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** Открыт ли браузер прямо сейчас. */
    public boolean isStarted() {
        return context != null;
    }

    /**
     * Закрывает текущий сеанс (все вкладки и профиль), но оставляет Playwright
     * и поток живыми: следующее действие снова поднимет контекст. Так #browser_close
     * действительно закрывает браузер, а любой его инструмент может открыть.
     */
    public String closeSession() {
        return submit(() -> {
            if (context != null) {
                quietly(context::close, "профиль");
                context = null;
                page = null;
                diagnosed.clear();
                consoleEntries.clear();
                networkEntries.clear();
                visited.clear();
            }
            return "closed";
        });
    }

    /**
     * Выполняет действие на активной странице, открывая браузер, если нужно.
     * Всё, что делает с Playwright любой инструмент, обязано идти через сюда —
     * иначе обращения попадут не на тот поток и Playwright упадёт.
     */
    public <T> T onPage(Function<Page, T> action) {
        return submit(() -> {
            ensureStarted();
            return action.apply(page);
        });
    }

    /** То же, но с доступом к контексту — нужен, например, для новых вкладок. */
    public <T> T onContext(Function<BrowserContext, T> action) {
        return submit(() -> {
            ensureStarted();
            return action.apply(context);
        });
    }

    /**
     * Действие на активной странице без ожидания: оно выполняется на потоке
     * браузера, а вызывающий получает будущее и решает сам, сколько ждать.
     * Нужно там, где действие может остановиться посреди пути — например,
     * страница задала вопрос и ждёт ответа, — а вызывающему надо узнать об
     * этом сразу, не дожидаясь конца действия.
     */
    public <T> CompletableFuture<T> onPageAsync(Function<Page, T> action) {
        if (closed.get()) {
            throw new IllegalStateException("Браузер уже закрыт");
        }
        synchronized (this) {
            recoverIfWedged();
            try {
                return CompletableFuture.supplyAsync(() -> {
                    ensureStarted();
                    return action.apply(page);
                }, executor);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                throw new IllegalStateException("Поток браузера остановлен — попробуй ещё раз.");
            }
        }
    }

    /**
     * Действие не уложилось в срок: поток браузера мог остаться в нативной
     * библиотеке навсегда. Отмечаем это, чтобы следующий вызов не встал в
     * очередь за ним, а перезапустил браузер.
     */
    void giveUp() {
        wedged = true;
    }

    /**
     * Список вкладок, как полоса вкладок в браузере. Активная помечена «*».
     * Сайты сами открывают новые вкладки (target=_blank), и без этого она
     * оставалась бы на старой, не понимая, куда делся клик.
     */
    /** Заголовок текущей вкладки (для проверок и инструментов). */
    public String currentTitle() {
        return submit(() -> {
            ensureStarted();
            return text(page::title, "no title");
        });
    }

    public String describeTabs() {
        return submit(() -> {
            ensureStarted();
            List<Page> pages = context.pages();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < pages.size(); i++) {
                Page tab = pages.get(i);
                out.append(tab == page ? "* " : "  ").append(i).append(": ")
                        .append(text(tab::title, "(no title)"))
                        .append(" — ").append(text(tab::url, "about:blank")).append('\n');
            }
            return out.toString();
        });
    }

    /** Открывает новую вкладку (можно сразу на адрес) и делает её текущей. */
    public String openTab(String url) {
        return submit(() -> {
            ensureStarted();
            Page tab = context.newPage();
            attachDiagnostics(tab);
            try {
                if (url != null && !url.isBlank()) {
                    navigateSafely(tab, url);
                }
            } catch (RuntimeException e) {
                quietly(tab::close, "новую вкладку");
                throw e;
            }
            page = tab;
            return "Opened a new tab" + (url == null || url.isBlank() ? "." : " on " + url + ".");
        });
    }

    /**
     * Навигация с проверкой схемы. http/https произвольны — это работа браузера,
     * а вот file:// выдал бы ей содержимое локальных файлов, javascript: —
     * исполнение кода в контексте открытой страницы.
     */
    private static void navigateSafely(Page tab, String url) {
        String trimmed = url.strip();
        String low = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (low.startsWith("file:") || low.startsWith("javascript:") || low.startsWith("data:")
                || low.startsWith("about:") || low.startsWith("chrome:") || low.startsWith("resource:")) {
            throw new IllegalArgumentException("Only http/https pages can be opened, not \"" + trimmed + "\".");
        }
        tab.navigate(trimmed, new Page.NavigateOptions()
                .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED).setTimeout(15_000));
    }

    /** Переключается на вкладку по номеру из {@link #describeTabs()}. */
    public String switchTab(int index) {
        return submit(() -> {
            ensureStarted();
            List<Page> pages = context.pages();
            if (index < 0 || index >= pages.size()) {
                return "There is no tab " + index + " — you have " + pages.size() + " open.";
            }
            page = pages.get(index);
            return "Switched to tab " + index + " (" + text(page::title, "no title") + ").";
        });
    }

    /** Закрывает вкладку; текущей становится соседняя. Последнюю не закрываем. */
    public String closeTab(int index) {
        return submit(() -> {
            ensureStarted();
            List<Page> pages = context.pages();
            if (index < 0 || index >= pages.size()) {
                return "There is no tab " + index + " — you have " + pages.size() + " open.";
            }
            Page closing = pages.get(index);
            if (pages.size() == 1) {
                // без страницы браузеру нечего показывать: чистим, но не закрываем
                closing.navigate("about:blank");
                return "That was the last tab — cleared it to a blank page instead of closing.";
            }
            boolean wasActive = closing == page;
            closing.close();
            List<Page> left = context.pages();
            if (wasActive && !left.isEmpty()) {
                page = left.get(Math.min(index, left.size() - 1));
            }
            return "Closed tab " + index + ".";
        });
    }

    private static String text(java.util.function.Supplier<String> value, String fallback) {
        try {
            String result = value.get();
            return result == null || result.isBlank() ? fallback : result;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /**
     * Один поток браузера: всё, что делает Playwright, идёт сюда. Задача может
     * быть долгой (пролистать ленту, подождать элемент), но не бесконечной:
     * зависший браузер не должен останавливать её жизнь, как однажды случилось.
     */
    private <T> T submit(Callable<T> task) {
        if (closed.get()) {
            throw new IllegalStateException("Браузер уже закрыт");
        }
        boolean launching;
        java.util.concurrent.Future<T> future;
        // Блокировка держится только на выбор потока и постановку задачи:
        // держать её всё время действия нельзя — тогда close() и следующий
        // вызов ждали бы десять минут.
        synchronized (this) {
            recoverIfWedged();
            launching = context == null;
            try {
                future = executor.submit(task);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                throw new IllegalStateException("Поток браузера остановлен — попробуй ещё раз.");
            }
        }
        try {
            if (launching) {
                return future.get(LAUNCH_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            return future.get(ACTION_TIMEOUT_MINUTES, java.util.concurrent.TimeUnit.MINUTES);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            wedged = true;
            long seconds = launching ? LAUNCH_TIMEOUT_SECONDS : ACTION_TIMEOUT_MINUTES * 60;
            throw new IllegalStateException("Браузер не ответил за " + seconds
                    + " с — результат действия неизвестен: оно могло выполниться. "
                    + "Не повторяй его автоматически; после восстановления проверь состояние страницы.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException(cause == null ? e : cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Браузер прерван", e);
        }
    }

    /**
     * Playwright на «неофициальной» системе (Arch, CachyOS) при каждом запуске
     * проверяет системные библиотеки и сыплет предупреждениями о недостающих
     * .so — при этом браузер прекрасно работает. Проверку отключаем: она
     * только шумит и задерживает старт.
     */
    private static Playwright.CreateOptions playwrightOptions() {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.put("PLAYWRIGHT_SKIP_VALIDATE_HOST_REQUIREMENTS", "1");
        return new Playwright.CreateOptions().setEnv(env);
    }

    /**
     * Приводит профиль в запускаемое состояние. Firefox пишет лок как ссылку
     * вида {@code host:+pid}, Chromium — {@code host-pid}. Если процесс из лока
     * уже мёртв, лок — мусор после падения и его надо снять. Если жив, запуск
     * второго браузера на том же профиле всё равно не пройдёт, и лучше сказать
     * это сразу, чем висеть.
     */
    static void prepareProfile(Path profile) {
        cleanFirefoxLock(profile.resolve("lock"), profile.resolve(".parentlock"));
        cleanChromiumLock(profile.resolve("SingletonLock"),
                profile.resolve("SingletonCookie"), profile.resolve("SingletonSocket"));
    }

    private static void cleanFirefoxLock(Path lock, Path parentLock) {
        long pid = pidFromSymlink(lock, '+');
        if (pid > 0) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                throw new IllegalStateException("Профиль браузера занят живым процессом "
                        + pid + ". Закрой его (или перезапусти приложение) и попробуй снова.");
            }
            log.info("Убираю мёртвый лок Firefox от процесса {}", pid);
            deleteQuietly(lock);
            deleteQuietly(parentLock);
        } else if (Files.exists(lock) && Files.isSymbolicLink(lock)) {
            // ссылка есть, а PID не разобрать — такой лок всё равно не рабочий
            log.info("Убираю нечитаемый лок Firefox {}", lock);
            deleteQuietly(lock);
            deleteQuietly(parentLock);
        }
    }

    private static void cleanChromiumLock(Path singletonLock, Path cookie, Path socket) {
        long pid = pidFromSymlink(singletonLock, '-');
        if (pid > 0) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                throw new IllegalStateException("Профиль браузера занят живым процессом "
                        + pid + ". Закрой его (или перезапусти приложение) и попробуй снова.");
            }
            log.info("Убираю мёртвый лок Chromium от процесса {}", pid);
            deleteQuietly(singletonLock);
            deleteQuietly(cookie);
            deleteQuietly(socket);
        }
    }

    /** PID из лок-ссылки: всё после последнего разделителя, если это число. */
    private static long pidFromSymlink(Path link, char separator) {
        try {
            if (!Files.isSymbolicLink(link)) {
                return -1;
            }
            String target = Files.readSymbolicLink(link).toString();
            int cut = target.lastIndexOf(separator);
            if (cut < 0 || cut == target.length() - 1) {
                return -1;
            }
            return Long.parseLong(target.substring(cut + 1).replace("+", "").strip());
        } catch (Exception e) {
            return -1;
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.debug("Не удалось удалить {}: {}", path, e.getMessage());
        }
    }

    /**
     * Гасит браузеры, запущенные на этом профиле. Нужно только после зависания:
     * поток с Playwright уже не спасти, а профиль он держит. Чужие браузеры
     * (обычный Firefox пользователя) не трогаются — совпадение по пути профиля.
     */
    private static void killProfileProcesses(Path profile) {
        String absolute = profile.toAbsolutePath().toString();
        // «--» обязательно: без него getopt у pkill съедает «-p» из «-profile»
        // как свой --pid, и убийца молча ничего не убивает
        String escaped = absolute.replace("\\", "\\\\").replace(".", "\\.")
                .replace("+", "\\+").replace("[", "\\[").replace("]", "\\]")
                .replace("(", "\\(").replace(")", "\\)").replace("{", "\\{").replace("}", "\\}")
                .replace("*", "\\*").replace("?", "\\?").replace("^", "\\^").replace("$", "\\$")
                .replace("|", "\\|");
        runQuietly("pkill", "-f", "--", "-profile " + escaped);
        runQuietly("pkill", "-f", "--", "--user-data-dir=" + escaped);
    }

    private static void runQuietly(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try (var input = process.getInputStream()) {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (Exception e) {
            log.debug("Не удалось выполнить {}: {}", String.join(" ", command), e.getMessage());
        }
    }

    /**
     * Подписывается на события страницы один раз. Вкладки, открытые сайтом
     * через target=_blank, тоже попадают сюда — иначе она видела бы только
     * первую страницу, а сеть и ошибки остальных терялись бы.
     */
    void attachDiagnostics(Page target) {
        if (target == null || !diagnosed.add(target)) {
            return;
        }
        target.onConsoleMessage(message -> addConsole(consoleEntry(message, target)));
        target.onPageError(error -> addConsole(new ConsoleEntry(System.currentTimeMillis(),
                "error", error == null ? "" : error, safeUrl(target), 0)));
        target.onRequest(request -> {
            if (request.isNavigationRequest() && request.frame() != null && request.frame().parentFrame() == null) {
                navigations.incrementAndGet();
            }
            addNetwork(new NetworkEntry(System.currentTimeMillis(),
                    request.method(), request.url(), request.resourceType(), 0, request.failure()));
        });
        target.onResponse(response -> addNetwork(new NetworkEntry(System.currentTimeMillis(),
                response.request().method(), response.url(), response.request().resourceType(),
                response.status(), null)));
        target.onRequestFailed(request -> addNetwork(new NetworkEntry(System.currentTimeMillis(),
                request.method(), request.url(), request.resourceType(), 0, request.failure())));
        target.onFrameNavigated(frame -> {
            try {
                if (frame.parentFrame() != null) {
                    return;
                }
                String url = frame.url();
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    addVisited(url);
                }
            } catch (RuntimeException ignored) {
                // страница закрылась во время перехода — нечего записывать
            }
        });
    }

    private ConsoleEntry consoleEntry(ConsoleMessage message, Page target) {
        String url = safeUrl(target);
        int line = 0;
        try {
            // В этой версии Playwright location — готовая строка «url:line:col».
            String location = message.location();
            if (location != null && !location.isBlank()) {
                int cut = location.lastIndexOf(':');
                if (cut > 0) {
                    try {
                        line = Integer.parseInt(location.substring(cut + 1));
                        location = location.substring(0, cut);
                    } catch (NumberFormatException ignored) {
                        // не разобрали номер строки — оставим всю строку
                    }
                }
                if (!location.isBlank()) {
                    url = location;
                }
            }
        } catch (RuntimeException ignored) {
            // у некоторых сообщений нет места — оставляем адрес страницы
        }
        return new ConsoleEntry(System.currentTimeMillis(), message.type(), message.text(), url, line);
    }

    private static String safeUrl(Page target) {
        try {
            return target.url();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void addConsole(ConsoleEntry entry) {
        consoleEntries.addLast(entry);
        while (consoleEntries.size() > MAX_DIAGNOSTIC_ENTRIES) {
            consoleEntries.pollFirst();
        }
    }

    private void addNetwork(NetworkEntry entry) {
        networkEntries.addLast(entry);
        while (networkEntries.size() > MAX_DIAGNOSTIC_ENTRIES) {
            networkEntries.pollFirst();
        }
    }

    private void addVisited(String url) {
        if (visited.peekLast() != null && visited.peekLast().equals(url)) {
            return;
        }
        visited.addLast(url);
        while (visited.size() > MAX_VISITED) {
            visited.pollFirst();
        }
    }

    /** Последние записи консоли; level пустой — все уровни. */
    public List<String> consoleLogs(int limit, String level) {
        int max = Math.clamp(limit, 1, MAX_DIAGNOSTIC_ENTRIES);
        String wanted = level == null ? "" : level.strip().toLowerCase();
        List<String> out = new ArrayList<>();
        for (ConsoleEntry entry : consoleEntries) {
            if (!wanted.isEmpty() && !wanted.equalsIgnoreCase(entry.level())) {
                continue;
            }
            String time = java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(entry.at()),
                    java.time.ZoneId.systemDefault()).withNano(0).toString();
            String where = entry.url() == null || entry.url().isBlank() ? ""
                    : " (" + entry.url() + (entry.line() > 0 ? ":" + entry.line() : "") + ")";
            out.add(time + " [" + entry.level() + "] " + entry.text() + where);
        }
        return out.size() <= max ? out : new ArrayList<>(out.subList(out.size() - max, out.size()));
    }

    /** Последние запросы и ответы; фильтры необязательны. */
    public List<String> networkActivity(int limit, String resourceType, String urlContains) {
        int max = Math.clamp(limit, 1, MAX_DIAGNOSTIC_ENTRIES);
        String type = resourceType == null ? "" : resourceType.strip();
        String needle = urlContains == null ? "" : urlContains.strip().toLowerCase();
        List<String> out = new ArrayList<>();
        for (NetworkEntry entry : networkEntries) {
            if (!type.isEmpty() && !type.equalsIgnoreCase(entry.resourceType())) {
                continue;
            }
            if (!needle.isEmpty() && (entry.url() == null || !entry.url().toLowerCase().contains(needle))) {
                continue;
            }
            String status = entry.status() > 0 ? String.valueOf(entry.status())
                    : entry.failure() == null ? "pending" : "FAILED: " + entry.failure();
            out.add(entry.method() + " " + entry.url() + " → " + status + " [" + entry.resourceType() + "]");
        }
        return out.size() <= max ? out : new ArrayList<>(out.subList(out.size() - max, out.size()));
    }

    /** Куда она заходила в этой сессии — от старых к новым. */
    public List<String> history() {
        return new ArrayList<>(visited);
    }

    /** Сколько переходов страница начинала за сессию: по росту видно, что клик повёл куда-то ещё. */
    public long navigations() {
        return navigations.get();
    }

    /** Только на потоке браузера: открывает профиль и первую страницу. */
    private void ensureStarted() {
        if (context != null) {
            return;
        }
        Path profile = profilePath();
        try {
            Files.createDirectories(profile);
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось создать профиль браузера " + profile, e);
        }
        // Следы упавшего браузера: лок-файл на мёртвый PID. Firefox с таким
        // локом либо показывает диалог «профиль уже используется» и висит, либо
        // ждёт вечно. Мёртвый лок убираем, живой — честно называем причиной.
        prepareProfile(profile);
        if (playwright == null) {
            playwright = Playwright.create(playwrightOptions());
        }
        String engine = config.engineName();
        BrowserType type = switch (engine) {
            case "chromium" -> playwright.chromium();
            case "webkit" -> playwright.webkit();
            default -> playwright.firefox();
        };
        // Camoufox — антидетект-форк Firefox: полный playwright API поверх
        // сборки, которую TikTok/Google не отличают от человека.
        Path camoufoxBinary = "camoufox".equals(engine) ? camoufoxBinary() : null;
        if (camoufoxBinary != null) {
            var camoufoxOptions = options(engine, headless, this.xvfbDisplay)
                    .setExecutablePath(camoufoxBinary)
                    .setArgs(java.util.List.of("--no-remote"));
            this.engine = "camoufox";
            try {
                context = type.launchPersistentContext(profile, camoufoxOptions);
                log.info("Camoufox запущен: {}", camoufoxBinary);
            } catch (RuntimeException e) {
                log.warn("Camoufox не запустился с окном ({}) — пробую headless", e.getMessage());
                context = type.launchPersistentContext(profile, camoufoxOptions.setHeadless(true));
            }
            context.addInitScript(false ? STEALTH_SCRIPT_CHROMIUM : STEALTH_SCRIPT);
            context.setDefaultTimeout(PAGE_TIMEOUT_MS);
            context.onPage(this::attachDiagnostics);
            wedged = false;
            List<Page> pages = context.pages();
            page = pages.isEmpty() ? context.newPage() : pages.get(0);
            attachDiagnostics(page);
            return;
        }

        // Получаем настройку Xvfb
        int xvfbDisplay = config.xvfbDisplay();
        if (xvfbDisplay < 0) xvfbDisplay = 0; // safety

        // Запускаем Xvfb если нужен виртуальный дисплей для headed-режима.
        // Если его нет — не падаем здесь, а даём обычному fallback уйти в headless.
        if (!config.headless() && xvfbDisplay > 0) {
            try {
                startXvfb(xvfbDisplay);
                this.xvfbDisplay = xvfbDisplay;
            } catch (RuntimeException e) {
                log.warn("Не удалось запустить Xvfb: {} — пробую без виртуального дисплея", e.getMessage());
                this.xvfbDisplay = 0;
            }
        }

        headless = config.headless();
        try {
            context = type.launchPersistentContext(profile, options(engine, headless, this.xvfbDisplay));
        } catch (RuntimeException e) {
            // без дисплея (Xvfb) headed-запуск не выйдет — падаем в headless,
            // чтобы она всё равно могла сидеть в сети, а не лежать
            if (headless) {
                throw e;
            }
            log.warn("Не удалось открыть браузер с окном ({}) — пробую без окна. "
                    + "Для окна нужен дисплей, например Xvfb.", e.getMessage());
            headless = true;
            context = type.launchPersistentContext(profile, options(engine, true, 0));
        }
        context.addInitScript("chromium".equals(engine) ? STEALTH_SCRIPT_CHROMIUM : STEALTH_SCRIPT);
        context.setDefaultTimeout(PAGE_TIMEOUT_MS);
        context.onPage(this::attachDiagnostics);
        wedged = false;
        List<Page> pages = context.pages();
        page = pages.isEmpty() ? context.newPage() : pages.get(0);
        attachDiagnostics(page);
        log.info("Браузер запущен: {} ({}), профиль {}", engine, headless ? "без окна" : "с окном", profile);
    }

    /**
     * Запускает Xvfb на указанном дисплее.
     * Вызывается только на потоке браузера перед запуском браузера.
     */
    private void startXvfb(int display) {
        String displayStr = ":" + display;
        // Уже поднят? Проверяем с таймаутом: зависший X-сервер не должен
        // останавливать всю жизнь (именно так бот однажды встал на полтора часа).
        if (runCheck("xdpyinfo -display " + displayStr)) {
            log.debug("Xvfb уже запущен на дисплее {}", displayStr);
            return;
        }

        // Запускаем Xvfb: -screen 0 1920x1080x24 +extension RANDR
        // -ac отключает контроль доступа (нужно для Playwright)
        // -nolisten tcp отключает TCP прослушивание (безопасность)
        try {
            List<String> cmd = List.of(
                    "Xvfb", displayStr,
                    "-screen", "0", "1920x1080x24",
                    "-ac", "-nolisten", "tcp",
                    "+extension", "RANDR",
                    "+extension", "RENDER",
                    "+extension", "GLX"
            );
            xvfbProcess = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start();

            // Даем Xvfb время на запуск
            Thread.sleep(1000);

            boolean started = runCheck("xdpyinfo -display " + displayStr)
                    // Метод 2: порт 6000+display слушает X-сервер
                    || runCheck("ss -ltn | grep -q :" + (6000 + display))
                    // Метод 3: сам процесс Xvfb на этом дисплее
                    || runCheck("pgrep -f \"Xvfb.*" + displayStr + "\"");

            if (!started) {
                throw new IllegalStateException("Xvfb не запустился на дисплее " + displayStr);
            }

            log.info("Xvfb запущен на дисплее {}", displayStr);
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось запустить Xvfb на дисплее :" + display, e);
        }
    }

    /**
     * Короткая проверка внешней командой: возвращает true при коде 0.
     * <p>
     * Вывод обязательно вычитывается: если не читать пайп, процесс упрётся
     * в заполненный буфер и будет ждать вечно, а с ним и весь браузер.
     * Таймаут — чтобы зависший X-сервер не подвесил её навсегда.
     */
    static boolean runCheck(String shellCommand) {
        Process process = null;
        try {
            process = new ProcessBuilder("sh", "-c", shellCommand)
                    .redirectErrorStream(true)
                    .start();
            // Вывод вычитываем в отдельном потоке: если процесс молчит и не
            // завершается, чтение в текущем потоке повисло бы само по себе.
            final Process draining = process;
            Thread.ofVirtual().start(() -> {
                try (var reader = draining.getInputStream()) {
                    reader.transferTo(java.io.OutputStream.nullOutputStream());
                } catch (Exception ignored) {
                    // процесс убит или закрыт — нечего читать
                }
            });
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.debug("Проверка «{}» не ответила за 5 с", shellCommand);
                return false;
            }
            return process.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.debug("Проверка «{}» не удалась: {}", shellCommand, e.getMessage());
            return false;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private BrowserType.LaunchPersistentContextOptions options(String engine, boolean headless, int xvfb) {
        var options = new BrowserType.LaunchPersistentContextOptions()
                .setHeadless(headless)
                .setIgnoreHTTPSErrors(true)
                .setViewportSize(config.viewportWidth(), config.viewportHeight());
        boolean useCodecDir = "firefox".equals(engine) && notBlank(config.firefoxLibraryDir());
        if (xvfb > 0 || useCodecDir) {
            // setEnv заменяет окружение процесса целиком. Оставить только
            // DISPLAY значит отнять HOME, PATH, TMPDIR, XAUTHORITY — Firefox
            // от этого может не стартовать или зависнуть на старте.
            Map<String, String> env = new HashMap<>(System.getenv());
            if (xvfb > 0) env.put("DISPLAY", ":" + xvfb);
            if (useCodecDir) {
                Path codecDir = Path.of(config.firefoxLibraryDir()).toAbsolutePath();
                if (!Files.isDirectory(codecDir)) {
                    log.warn("Каталог библиотек Firefox не найден: {}", codecDir);
                } else {
                    String inherited = env.get("LD_LIBRARY_PATH");
                    env.put("LD_LIBRARY_PATH", inherited == null || inherited.isBlank()
                            ? codecDir.toString() : codecDir + java.io.File.pathSeparator + inherited);
                }
            }
            options.setEnv(env);
        }
        String channel = config.channel();
        if (channel != null && !channel.isBlank()) {
            // канал «firefox» не существует для Chromium/WebKit: не передаём
            // его чужому движку, иначе запуск падает на неизвестном канале
            boolean compatible = switch (engine) {
                case "chromium" -> !"firefox".equalsIgnoreCase(channel);
                case "firefox" -> "firefox".equalsIgnoreCase(channel)
                        || "beta".equalsIgnoreCase(channel)
                        || "nightly".equalsIgnoreCase(channel);
                default -> false;
            };
            if (compatible) {
                options.setChannel(channel);
            }
        }
        if ("chromium".equals(engine)) {
            options.setArgs(CHROMIUM_ARGS);
        } else if ("firefox".equals(engine)) {
            options.setFirefoxUserPrefs(FIREFOX_PREFS);
        }
        if (notBlank(config.locale())) {
            options.setLocale(config.locale());
        }
        if (notBlank(config.timezone())) {
            options.setTimezoneId(config.timezone());
        }
        // UA сборки Playwright (например «Firefox/137.0») не существует в
        // публичных релизах — Google и TikTok держат списки автоматизационных
        // версий и режут вход. Если свой UA не задан, подставляем последний
        // реальный релиз Firefox с точным соответствием платформы
        options.setUserAgent(notBlank(config.userAgent())
                ? config.userAgent()
                : "Mozilla/5.0 (X11; Linux x86_64; rv:146.0) Gecko/20100101 Firefox/146.0");
        return options;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.submit(() -> {
                if (context != null) {
                    quietly(context::close, "профиль");
                }
                if (playwright != null) {
                    quietly(playwright::close, "playwright");
                }
                diagnosed.clear();
                consoleEntries.clear();
                networkEntries.clear();
                visited.clear();
                return null;
            }).get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Не удалось аккуратно закрыть браузер: {}", e.getMessage());
        } finally {
            executor.shutdownNow();
            // Останавливаем Xvfb если запускали его сами
            stopXvfb();
        }
    }

    /** Останавливает Xvfb если мы его запускали. */
    private void stopXvfb() {
        if (xvfbProcess != null && xvfbProcess.isAlive()) {
            try {
                xvfbProcess.destroy();
                if (!xvfbProcess.waitFor(5, TimeUnit.SECONDS)) {
                    xvfbProcess.destroyForcibly();
                }
                log.debug("Xvfb на дисплее :{} остановлен", xvfbDisplay);
            } catch (Exception e) {
                log.debug("Ошибка при остановке Xvfb: {}", e.getMessage());
            }
        }
        xvfbProcess = null;
        xvfbDisplay = 0;
    }

    private static void quietly(Runnable action, String what) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.debug("{} закрылся не сразу: {}", what, e.getMessage());
        }
    }
}
