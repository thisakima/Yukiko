package ru.rainedev.raine.config;

import java.nio.file.Path;

/**
 * Настройки бота. Читаются из config.properties рядом с проектом,
 * любое значение перекрывается переменной окружения (RAINE_API_ID и т.д.).
 * <p>
 * Каждая настройка объявляется вместе с пояснением: недостающие дописываются
 * в файл при запуске, так что после обновления видно, что появилось нового.
 */
public record Config(
        int apiId,
        String apiHash,
        String phone,
        String twoFaPassword,
        long ownerId,
        Path sessionDir,
        Path promptsDir,
        Path diaryDir,
        Path workingMemoryFile,
        int diaryInjectionMaxLength,
        double diaryPlagiarismThreshold,
        double diaryMinRelatedness,
        int diaryConsolidationBudget,
        Vision vision,
        Voice voice,
        Hearing hearing,
        Camera camera,
        String webSearchUrl,
        String webSearchKey,
        String webSearchProvider,
        Llm llm,
        Embedding embedding,
        Character character,
        long contextTokenLimit,
        String lockdown,
        boolean lockdownAllowChannels,
        boolean sleepConsolidation,
        Consolidation consolidation,
        Night night,
        Around around,
        int webUiPort,
        boolean offlineLife,
        boolean readOnly,
        boolean llmTranscript,
        Behaviour behaviour,
        Browser browser
) {

    /** Параметры OpenAI-совместимого эндпоинта. */
    public record Consolidation(int minutes, int maxRequests, long maxTokens) {
        public Consolidation {
            if (minutes < 1 || maxRequests < 1 || maxTokens < 1)
                throw new IllegalArgumentException("Лимиты консолидации должны быть положительными");
        }
    }

    public record Llm(String baseUrl, String model, String apiKey, double temperature) {}

    /**
     * Векторы памяти. По умолчанию — эндпоинт модели, но можно указать
     * локальный: Ollama и любой OpenAI-совместимый сервер отдают /embeddings
     * тем же форматом.
     *
     * @param baseUrl адрес эмбеддингов; пусто — адрес модели
     * @param apiKey ключ эмбеддингов; пусто — без ключа; отсутствие — ключ модели
     * @param model название модели
     */
    public record Embedding(String baseUrl, String apiKey, String model) {}

    /**
     * Модели зрения. Дешёвая для потокового — стикеры и аватарки, основная
     * для того, что важно разглядеть.
     */
    /**
     * @param recentDepth у скольких последних сообщений разглядывать вложения:
     *                    разбор десятка картинок стоит минуты молчания, а разговор
     *                    идёт про последние из них
     */
    public record Vision(boolean enabled, String model, String cheapModel, Path cacheDir, int recentDepth,
                         boolean videoInChannels) {}

    /**
     * Ночной сон. Время выбирается заново каждую ночь в пределах окна:
     * подъём ровно в 7:00 каждый день — это будильник, а не живой человек.
     */
    public record Night(boolean enabled, java.time.LocalTime bedtimeFrom, java.time.LocalTime bedtimeTo,
                        java.time.LocalTime wakeFrom, java.time.LocalTime wakeTo) {}

    /** Знание об окружающем: время суток и погода. */
    public record Around(boolean enabled, double latitude, double longitude) {}

    /** Синтез речи для голосовых сообщений. */
    /**
     * @param provider чем синтезируется: openai (совместимый эндпоинт) или fish
     * @param format   в каком формате просим звук: pcm, wav, mp3 или opus
     * @param voice    голос: для openai — имя, для fish — reference_id
     */
    public record Voice(boolean enabled, String provider, String format, String baseUrl, String apiKey,
                        String model, String voice, String language, double speed, int sampleRate, int bitrate,
                        Path directory) {
        public Voice {
            if (!"openai".equalsIgnoreCase(provider) && !"fish".equalsIgnoreCase(provider)) {
                throw new IllegalArgumentException(
                        "Неизвестный синтез речи '" + provider + "' — бывает openai или fish");
            }
            if (!"pcm".equalsIgnoreCase(format) && !"wav".equalsIgnoreCase(format)
                    && !"mp3".equalsIgnoreCase(format) && !"opus".equalsIgnoreCase(format)) {
                throw new IllegalArgumentException(
                        "Неизвестный формат синтеза '" + format + "' — бывает pcm, wav, mp3 или opus");
            }
        }
    }

    /**
     * Слух: расшифровка звуковой дорожки видео. Голосовые и кружки
     * расшифровывает сам Telegram за премиум, а обычное видео — нет.
     */
    public record Hearing(boolean enabled, String baseUrl, String apiKey, String model, String language) {}

    /** Генерация снимков. */
    /**
     * @param queueMinutes сколько ждать своей очереди в сети добровольцев:
     *                     в загруженный час до картинки бывает три четверти часа
     */
    public record Camera(boolean enabled, String baseUrl, String apiKey, java.util.List<String> models,
                          Path gallery, int maxTrials, int queueMinutes, String referenceImage) {}

    /** Значения, подставляемые в промпты вместо ${CHARACTER_NAME} и прочих. */
    public record Character(String name, String nickname, String ownerName) {
        /** Совместимость со старыми вызовами: владелец — тот же ник. */
        public Character(String name, String nickname) {
            this(name, nickname, nickname);
        }
    }

    /**
     * Повадки, которые хочется менять, не пересобирая проект.
     *
     * @param chatHistoryLength история чата ограничивается объёмом текста,
     *                          а не числом сообщений: тридцать постов из канала —
     *                          это перебор контекста, а тридцать «ок» — наоборот мало
     * @param wakeOnPinnedChat будят ли ночью сообщения из закреплённых чатов
     * @param stickers         пользуется ли стикерами
     * @param toolReminder     как часто напоминать, что переписка — не только текст
     */
    public record Behaviour(int chatHistoryLength, boolean wakeOnPinnedChat,
                            boolean stickers, double toolReminder) {}

    /**
     * Насколько строго ловить повторы за собой.
     *
     * @param triggerMax  совпадение с одним прошлым сообщением
     * @param triggerAvg  средняя похожесть на всё сказанное — хождение по кругу
     * @param maxHistory  сколько своих реплик держать для сравнения
     */
    /**
     * Тело для браузера: живой Firefox под управлением Playwright. Профиль
     * постоянный — в нём остаются входы на сайты, так
     * что логиниться заново после перезапуска не нужно.
     *
     * @param headless    без окна. Для доступа к видимому окну на сервере можно
     *                    использовать виртуальный дисплей (Xvfb)
     * @param engine      chromium | firefox | webkit; Firefox по умолчанию — он
     *                    без приметок Chromium, которые первым делом видит антибот
     * @param userAgent   строка браузера; пусто — оставляет свою
     * @param loginBinary настоящий браузер для ручного входа; пусто — найти самому.
     *                    Вход идёт не тем Firefox, которым управляет Playwright:
     *                    это патченая nightly-сборка, и некоторые сайты могут
     *                    не допускать вход через неё.
     * @param screenshots  показывать ли ей экран браузера снимком (изображением
     *                    в контексте). Нужно, чтобы основная модель видела картинки;
     *                    выключено — она читает только разметку экрана словами
     * @param pixelCoordinates говорить с моделью пикселями экрана вместо шкалы
     *                    0..1000. По умолчанию шкала: модель в неё попадает, а в
     *                    пикселях пересчитывает и промахивается. Что верно для
     *                    конкретной модели, измеряет AimingIntegrationTest
     */
    public record Browser(boolean enabled, boolean headless, String engine, String channel, Path profileDir, String locale,
                          String timezone, int viewportWidth, int viewportHeight, String userAgent,
                          String loginBinary, int xvfbDisplay, String firefoxLibraryDir,
                          boolean screenshots, boolean pixelCoordinates) {

        public Browser(boolean enabled, boolean headless, String engine, String channel, Path profileDir, String locale,
                       String timezone, int viewportWidth, int viewportHeight, String userAgent,
                       String loginBinary, int xvfbDisplay, String firefoxLibraryDir) {
            this(enabled, headless, engine, channel, profileDir, locale, timezone, viewportWidth, viewportHeight,
                    userAgent, loginBinary, xvfbDisplay, firefoxLibraryDir, true, false);
        }

        public Browser(boolean enabled, boolean headless, String engine, String channel, Path profileDir, String locale,
                       String timezone, int viewportWidth, int viewportHeight, String userAgent,
                       String loginBinary, int xvfbDisplay) {
            this(enabled, headless, engine, channel, profileDir, locale, timezone, viewportWidth, viewportHeight,
                    userAgent, loginBinary, xvfbDisplay, "", true, false);
        }

        /**
         * Каталог профиля под конкретный движок. Профили Chromium и Firefox
         * несовместимы: Firefox 137 не открывает профиль, созданный Firefox 159
         * (проверено), и наоборот — поэтому у каждого свой подкаталог.
         */
        public Path profileFor() {
            return profileDir.resolve(engineName() + (channel != null && !channel.equals("firefox") ? "-" + channel : ""));
        }

        /**
         * Профиль для ручного входа — отдельный и от её рабочего, и от личного
         * профиля человека: настоящий браузер другой версии, и общим профилем
         * им не пользоваться.
         */
        public Path loginProfile() {
            return profileDir.resolve("login");
        }

        public String engineName() {
            String value = engine == null ? "" : engine.strip().toLowerCase();
            return switch (value) {
                case "chromium", "chrome" -> "chromium";
                case "webkit" -> "webkit";
                case "camoufox" -> "camoufox";
                default -> "firefox";
            };
        }
    }

    /** Пустое значение настройки означает «как по умолчанию». */
    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static final Path DEFAULT_FILE = Path.of("config.properties");

    public static Path defaultFile() {
        return DEFAULT_FILE;
    }

    public static Config load() {
        return load(DEFAULT_FILE);
    }

    public static Config load(Path file) {
        Settings s = Settings.read(file);
        // These values are read by call_bridge.py from the same properties
        // file, not by Java. Register them without changing or rewriting them.
        s.external("call_vad_silence");
        s.external("call_llm_max_tokens");
        // адрес и ключ модели — по умолчанию у синтеза речи, у распознавания и у векторов
        String llmBaseUrl = s.require("llm_base_url", "адрес модели");
        String llmApiKey = s.require("llm_api_key", "ключ модели");
        Config config = new Config(
                Integer.parseInt(s.require("api_id", "идентификатор приложения с my.telegram.org")),
                s.require("api_hash", "ключ приложения с my.telegram.org"),
                s.require("phone", "номер телефона учётной записи в международном формате"),
                s.get("two_fa_password", "", "двухэтапный пароль (2FA) для входа в Telegram Web"),
                s.number("owner_id", 0, "устарело и не используется: у неё нет владельца"),
                s.path("session_dir", "session", "где хранится сессия Telegram"),
                s.path("prompts_dir", "prompts", "папка с промптами"),
                s.path("diary_dir", "data/diary", "папка дневника — долгой памяти"),
                s.path("working_memory_file", "data/working_memory.md", "файл средней памяти"),
                s.integer("diary_injection_max_length", 4000,
                        "сколько букв воспоминаний подмешивать в разговор за раз"),
                s.fraction("diary_plagiarism_threshold", 0.97,
                        "выше этой близости новая запись дневника считается повтором старой"),
                s.fraction("diary_min_relatedness", 0.80,
                        "ниже этой близости запись не вспоминается, как бы ни просел плавающий порог"),
                s.integer("diary_consolidation_length", 8000,
                        "сколько букв записей сводится за один заход пересмотра во сне; "
                                + "больше — сильнее сжимается память, меньше — бережнее"),
                new Vision(
                        s.flag("vision_enabled", true, "видит ли она картинки и видео"),
                        s.get("vision_model", "openai/gpt-4o-mini", "модель зрения для важного"),
                        s.get("vision_model_cheap", "qwen/qwen3.6-flash",
                                "дешёвая модель зрения: стикеры, аватарки"),
                        s.path("vision_cache_dir", "cache/images", "кэш описаний картинок"),
                        s.integer("vision_recent_messages", 8,
                                "у скольких последних сообщений разглядывать вложения"),
                        s.flag("vision_video_in_channels", false,
                                "разбирать ли ролики в каналах покадрово; обычно хватает заставки")),
                new Voice(
                        s.flag("voice_enabled", true, "может ли записывать голосовые"),
                        s.get("voice_provider", "openai", "чем синтезируется речь: openai или fish"),
                        s.get("voice_format", "pcm",
                                "в каком формате просим звук: pcm, wav, mp3 или opus; "
                                        + "что бы ни пришло, разбирается"),
                        s.get("voice_base_url", llmBaseUrl,
                                "адрес синтеза речи; для fish — https://api.fish.audio/v1"),
                        s.get("voice_api_key", llmApiKey,
                                "ключ синтеза речи; для fish — ключ из fish.audio"),
                        s.get("voice_model", "google/gemini-3.1-flash-tts-preview",
                                "модель синтеза речи; для fish — s2.1-pro-free"),
                        s.get("voice_name", "Leda",
                                "голос: для openai — имя, для fish — reference_id голоса"),
                        s.get("voice_language", "ru",
                                "язык речи: без него синтез угадывает его по тексту; для fish не нужен"),
                        s.fraction("voice_speed", 1.2,
                                "скорость речи; для fish не нужен"),
                        s.integer("voice_sample_rate", 24000, "частота дискретизации синтеза"),
                        s.integer("voice_bitrate", 24000, "битрейт голосового сообщения"),
                        s.path("voice_dir", "data/voice_messages", "куда складывать записанные голосовые")),
                new Hearing(
                        s.flag("hearing_enabled", true, "расшифровывать ли звук из присланных видео"),
                        s.get("hearing_base_url", llmBaseUrl,
                                "адрес распознавания речи"),
                        s.get("hearing_api_key", llmApiKey,
                                "ключ распознавания речи"),
                        s.get("hearing_model", "openai/whisper-1", "модель распознавания речи"),
                        s.get("hearing_language", "ru", "язык, на котором говорят в видео")),
                new Camera(
                        s.flag("camera_enabled", true, "может ли делать снимки"),
                        s.get("camera_base_url", "https://aihorde.net/api/v2/", "адрес очереди рисования"),
                        s.get("camera_api_key", "", "ключ очереди рисования"),
                        java.util.Arrays.stream(s.get("camera_models",
                                "WAI-NSFW-illustrious-SDXL,AMPonyXL,AlbedoBase XL (SDXL),Nova Anime XL",
                                 "модель рисования; для постоянства стиля используется первая из списка").split(","))
                                .map(String::strip)
                                .filter(model -> !model.isEmpty())
                                .toList(),
                        s.path("camera_gallery", "data/gallery", "галерея снимков"),
                        s.integer("camera_max_trials", 3, "сколько раз переснимать, пока снимок не удастся"),
                         s.integer("camera_queue_minutes", 60,
                                 "сколько минут ждать своей очереди в сети добровольцев"),
                         s.get("camera_reference_image", "",
                                 "PNG/JPEG-референс для автопортретов; требует поддержки images/edits у шлюза")),
                s.get("web_search_url", "https://ollama.com/api/web_search", "адрес поиска в сети"),
                s.get("web_search_key", "", "ключ поиска в сети; пустой — только бесплатный DuckDuckGo"),
                s.get("web_search_provider", "auto",
                        "кто ищет: auto (сначала бесплатный DuckDuckGo, при неудаче платный API), "
                                + "duckduckgo (только бесплатный), ollama (только платный по ключу)"),
                new Llm(
                        llmBaseUrl,
                        s.require("llm_model", "название модели"),
                        llmApiKey,
                        s.fraction("llm_temperature", 0.2, "температура модели")),
                new Embedding(
                        orDefault(s.get("embedding_base_url", llmBaseUrl,
                                "адрес эмбеддингов; пусто — адрес модели; "
                                        + "для локальной модели: http://127.0.0.1:11434/v1"), llmBaseUrl),
                        s.get("embedding_api_key", llmApiKey,
                                "ключ эмбеддингов; пусто — без ключа, у локального сервера он не нужен"),
                        s.get("embedding_model", "openai/text-embedding-3-large",
                                "модель для векторов памяти")),
                new Character(
                        s.get("character_name", "Yukiko", "имя"),
                        s.get("character_nickname", "@yukikoo_chan", "ник в Telegram"),
                        s.get("papik_name", "", "как она называет владельца в промптах")),
                s.number("context_token_limit", 40000, "после какого объёма разговор сбрасывается в дневник"),
                s.get("lockdown", "none",
                        "с кем общаться: none/everyone (со всеми, решает сама модель), contacts"),
                s.flag("lockdown_allow_channels", true, "читать ли каналы при суженном круге общения"),
                s.flag("sleep_consolidation", false, "пересматривать ли память во сне"),
                new Consolidation(
                        s.integer("sleep_consolidation_minutes", 30, "предел минут на пересмотр за ночь"),
                        s.integer("sleep_consolidation_max_requests", 20, "предел запросов: ответы и эмбеддинги за ночь"),
                        s.number("sleep_consolidation_max_tokens", 100000, "предел токенов ответов и подсказок за ночь")),
                new Night(
                        s.flag("night_sleep", true, "спит ли она ночью"),
                        s.time("night_bedtime_from", "23:00", "не раньше этого времени ложится"),
                        s.time("night_bedtime_to", "01:00", "не позже этого времени ложится"),
                        s.time("night_wake_from", "06:00", "не раньше этого времени встаёт"),
                        s.time("night_wake_to", "09:00", "не позже этого времени встаёт")),
                new Around(
                        s.flag("around_enabled", true, "знает ли она время суток и погоду за окном"),
                        s.fraction("around_latitude", 55.75, "широта места, где она «живёт»"),
                        s.fraction("around_longitude", 37.62, "долгота места, где она «живёт»")),
                s.integer("web_ui_port", 0,
                        "порт локальной веб-панели (http://127.0.0.1:<порт>) для наблюдения за логами; "
                                + "0 — выключена. Панель слушает только на localhost и ничего не меняет"),
                s.flag("offline_life", true,
                        "жить ли свой день, пока Telegram недоступен: фото, дневник, браузер, мысли. "
                                + "Действия в Telegram при этом всё равно запрещены"),
                s.flag("read_only", false,
                        "только смотреть и ничего не отправлять; по умолчанию полный доступ"),
                s.flag("llm_transcript", true,
                        "записывать ли каждый запрос к модели и ответ в logs/llm — этим разбирают, "
                                + "почему она ответила именно так"),
                new Behaviour(
                        s.integer("chat_max_history_length", 2000,
                                "сколько букв истории чата показывать при открытии"),
                        s.flag("wake_up_on_pinned_chat", false, "будят ли ночью закреплённые чаты"),
                        s.flag("use_stickers", true, "пользуется ли стикерами"),
                        s.fraction("tool_reminder_probability", 0.02,
                                "как часто напоминать, что переписка — не только текст")),
                new Browser(
                        s.flag("browser_enabled", false,
                                "дать ли ей браузер: живой Firefox, чтобы сидеть на сайтах и в соцсетях"),
                        s.flag("browser_headless", false,
                                "браузер без окна; для окна на сервере можно использовать Xvfb"),
                        s.get("browser_engine", "firefox",
                                "движок: firefox (по умолчанию), chromium или webkit"),
                        s.get("browser_channel", "firefox",
                                "канал Firefox: firefox (stable), beta, nightly; для Chromium: stable, beta, dev, canary"),
                        s.path("browser_profile_dir", "data/browser/profile",
                                "постоянный профиль браузера: в нём остаются входы на сайты; "
                                        + "подкаталог на каждый движок и канал"),
                        s.get("browser_locale", "ru-RU", "язык/регион браузера"),
                        s.get("browser_timezone", "Europe/Moscow", "часовой пояс браузера"),
                        s.integer("browser_viewport_width", 1280, "ширина окна браузера"),
                        s.integer("browser_viewport_height", 800, "высота окна браузера"),
                        s.get("browser_user_agent", "",
                                "строка браузера; пусто — оставить свою"),
                        s.get("browser_login_binary", "",
                                "настоящий браузер для ручного входа (например /usr/bin/firefox); "
                                        + "пусто — найти в системе самому"),
                        s.integer("browser_xvfb_display", 99,
                                "номер дисплея Xvfb для headed-режима на Linux без физического дисплея; "
                                        + "0 = не использовать Xvfb, >0 = номер виртуального дисплея (например 99)"),
                         s.get("browser_firefox_library_dir", "",
                                 "каталог совместимых библиотек FFmpeg для рабочего Firefox под Linux"),
                         s.flag("browser_screenshots", true,
                                 "показывать ли ей экран браузера снимком-изображением (нужна основная модель, "
                                         + "которая видит картинки); false — только текст экрана и координаты"),
                         s.flag("browser_pixel_coordinates", false,
                                 "говорить с моделью пикселями экрана вместо шкалы 0..1000. По умолчанию шкала: модель "
                                         + "в неё попадает. Если она систематически промахивается мимо кнопок, измерьте: "
                                          + "./gradlew integrationTest --tests '*Aiming*'")));
        s.sync();
        return config;
    }
}
