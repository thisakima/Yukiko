package ru.rainedev.raine.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.EmotionalResidue;
import ru.rainedev.raine.core.LifeLoop;
import ru.rainedev.raine.core.Mood;
import ru.rainedev.raine.core.PhraseCollector;
import ru.rainedev.raine.core.Rest;
import ru.rainedev.raine.core.Surroundings;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.memory.Diary;
import ru.rainedev.raine.memory.DiaryEntry;
import ru.rainedev.raine.memory.Relationships;
import ru.rainedev.raine.memory.WorkingMemory;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramDelivery;

/** Read-only dashboard bound to the local machine. */
public final class WebUi implements AutoCloseable {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(WebUi.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern LOG_LINE = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?)\\s+(TRACE|DEBUG|INFO|WARN|ERROR)\\s+(.*?) - (.*)$");
    private static final String[] PAGES = {"/", "/dashboard", "/thoughts", "/relationships", "/stats", "/logs"};

    private final HttpServer server;
    private final ExecutorService executor = Executors.newFixedThreadPool(6,
            Thread.ofPlatform().daemon().name("raine-webui-", 0).factory());
    private final Path logFile;
    private final Path gallery;
    private final Clock clock;
    private final Instant startedAt;
    private final AtomicLong requests = new AtomicLong(), errors = new AtomicLong();
    private volatile TelegramDelivery delivery;
    private volatile BooleanSupplier alive = () -> true;
    private volatile Supplier<String> customStatus = () -> "";
    private volatile LifeLoop loop;
    private volatile Relationships relationships;
    private volatile Diary diary;
    private volatile WorkingMemory memory;
    private volatile Mood mood;
    private volatile EmotionalResidue residue;
    private volatile Surroundings surroundings;
    private volatile PhraseCollector phrases;
    private volatile Telegram telegram;
    private volatile LlmClient llm;
    private volatile Rest rest;
    private volatile String characterName = "Yukiko";
    private volatile Supplier<Optional<Path>> avatar = Optional::empty;
    private volatile boolean avatarConfigured;

    public static final DailyStatsTracker STATS = new DailyStatsTracker();
    public static final class DailyStatsTracker {
        private final Map<LocalDate, long[]> days = new ConcurrentHashMap<>();
        public synchronized void recordReply(long chatId, boolean isGroup, boolean isOwner) {
            LocalDate today = LocalDate.now();
            days.keySet().removeIf(date -> date.isBefore(today.minusDays(9)));
            days.computeIfAbsent(today, ignored -> new long[3])[isOwner ? 0 : isGroup ? 1 : 2]++;
        }
        synchronized long[] forDay(LocalDate date) { return days.getOrDefault(date, new long[3]).clone(); }
    }

    private WebUi(int port, Path logFile, Path gallery, Clock clock) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.logFile = logFile;
        this.gallery = gallery;
        this.clock = clock;
        this.startedAt = clock.instant();
        server.setExecutor(executor);
        route("/", ex -> {
            if (!List.of(PAGES).contains(ex.getRequestURI().getPath())) { ex.sendResponseHeaders(404, -1); return; }
            asset(ex, "index.html", "text/html; charset=utf-8");
        });
        route("/assets/dashboard.css", ex -> asset(ex, "dashboard.css", "text/css; charset=utf-8"));
        route("/assets/dashboard.js", ex -> asset(ex, "dashboard.js", "text/javascript; charset=utf-8"));
        route("/api/status", ex -> json(ex, status()));
        route("/api/mood", ex -> json(ex, mood()));
        route("/api/schedule", ex -> json(ex, schedule()));
        route("/api/logfile", ex -> json(ex, Map.of("path", logFile == null ? "" : logFile.toAbsolutePath().toString())));
        route("/api/tail", ex -> json(ex, tail(limit(ex, "n", 300, 2000), number(ex, "since", 0))));
        route("/api/logs", ex -> json(ex, logEntries()));
        route("/api/stats", ex -> json(ex, activity()));
        route("/api/queue", ex -> json(ex, queue()));
        route("/api/working-memory", ex -> json(ex, Map.of("content", memory == null ? "" : memory.read())));
        route("/api/diary", ex -> json(ex, entries(limit(ex, "limit", 50, 500))));
        route("/api/thoughts", ex -> json(ex, entries(16)));
        route("/api/interests", ex -> json(ex, phrases == null ? List.of() : phrases.sample().lines()
                .map(line -> line.replaceFirst("^- ", "")).filter(line -> !line.isBlank()).toList()));
        route("/api/relationships", this::people);
        route("/api/my-photo", ex -> {
            if (telegram == null && !avatarConfigured) { ex.sendResponseHeaders(503, -1); return; }
            image(ex, avatar.get());
        });
        route("/api/user-photo/", this::userPhoto);
        route("/gallery/", this::galleryPhoto);
        server.start();
        log.info("Веб-панель: http://127.0.0.1:{}", port());
    }

    public static WebUi start(int port, Path logFile, Path gallery) throws IOException {
        return port <= 0 ? null : new WebUi(port, logFile, gallery, Clock.systemDefaultZone());
    }

    static WebUi localPreview(Path logFile, Path gallery, Clock clock) throws IOException {
        return new WebUi(0, logFile, gallery, clock);
    }

    public WebUi delivery(TelegramDelivery value) { delivery = value; return this; }
    public WebUi alive(BooleanSupplier value) { alive = value; return this; }
    public WebUi customStatus(Supplier<String> value) { customStatus = value; return this; }
    public WebUi loop(LifeLoop value) { loop = value; return this; }
    public WebUi relationships(Relationships value) { relationships = value; return this; }
    public WebUi diary(Diary value) { diary = value; return this; }
    public WebUi workingMemory(WorkingMemory value) { memory = value; return this; }
    public WebUi mood(Mood value) { mood = value; return this; }
    public WebUi residue(EmotionalResidue value) { residue = value; return this; }
    public WebUi surroundings(Surroundings value) { surroundings = value; return this; }
    public WebUi phraseCollector(PhraseCollector value) { phrases = value; return this; }
    public WebUi llmClient(LlmClient value) { llm = value; return this; }
    public WebUi rest(Rest value) { rest = value; return this; }
    public WebUi characterName(String value) { characterName = value; return this; }
    public WebUi telegram(Telegram value) { telegram = value; avatar = value::currentProfilePhoto; return this; }
    WebUi avatar(Supplier<Optional<Path>> value) { avatar = value; avatarConfigured = true; return this; }
    public int port() { return server.getAddress().getPort(); }
    @Override public void close() { server.stop(0); executor.shutdownNow(); }

    private Map<String, Object> status() {
        return Map.ofEntries(Map.entry("name", characterName), Map.entry("processAlive", alive.getAsBoolean()),
                Map.entry("telegramOnline", delivery != null && delivery.online()),
                Map.entry("telegramReady", delivery != null && delivery.ready()),
                Map.entry("generation", delivery == null ? 0 : delivery.generation()),
                Map.entry("now", clock.millis()),
                Map.entry("uptimeMs", java.time.Duration.between(startedAt, clock.instant()).toMillis()),
                Map.entry("errors", errors.get()), Map.entry("requests", requests.get()),
                Map.entry("queued", loop == null ? 0 : loop.queued()),
                Map.entry("model", llm == null ? "" : llm.modelName()), Map.entry("custom", customStatus.get()),
                Map.entry("zone", clock.getZone().normalized().equals(java.time.ZoneOffset.UTC) ? "UTC" : clock.getZone().getId()));
    }

    private Map<String, Object> mood() {
        var result = new LinkedHashMap<String, Object>();
        result.put("energy", mood == null ? null : Math.round(mood.energy() * 100));
        result.put("feeling", residue == null ? null : residue.dominant().map(f -> Map.of(
                "label", f.label(), "why", f.why(), "intensity", Math.round(f.decayedNow() * 100), "at", f.atMillis())).orElse(null));
        result.put("resting", rest != null && rest.isResting());
        result.put("phase", loop == null ? "initializing" : loop.currentPhase());
        result.put("lastSentAt", loop == null ? 0 : loop.lastSentAt());
        result.put("queued", loop == null ? 0 : loop.queued());
        var context = dayContext(ZonedDateTime.now(clock));
        result.put("location", context.location());
        result.put("activity", context.activity());
        result.put("locationSource", context.source());
        return result;
    }

    private record DayContext(String location, String activity, String source) {}
    private DayContext dayContext(ZonedDateTime now) {
        if (surroundings == null || !surroundings.enabled()) return new DayContext("", "", "");
        var current = surroundings.reportedAt(now.toInstant());
        if (current.isPresent()) {
            var scene = current.get();
            return new DayContext(scene.location(), scene.activity(), "Текущая отметка персонажа");
        }
        var context = Surroundings.locationActivityAt(now.toLocalDateTime());
        return new DayContext(context.location().equals("не задано") ? "" : context.location(),
                context.activity(), "Ориентир по распорядку");
    }

    private Map<String, Object> schedule() {
        ZonedDateTime now = ZonedDateTime.now(clock);
        int minute = now.getHour() * 60 + now.getMinute();
        var blocks = surroundings == null || !surroundings.enabled() ? List.of()
                : Surroundings.routine(now.getDayOfWeek()).stream().map(b -> Map.of(
                        "startMinute", b.startMinute(), "endMinute", b.endMinute(), "label", b.label(),
                        "kind", b.context().isCollege() ? "study" : b.context().isTransit() ? "travel"
                                : b.context().isNight() ? "night" : "free",
                        "current", minute >= b.startMinute() && minute < b.endMinute())).toList();
        return Map.of("date", now.toLocalDate().toString(), "zone", now.getZone().normalized().equals(java.time.ZoneOffset.UTC) ? "UTC" : now.getZone().getId(),
                "minute", minute, "schedule", blocks);
    }

    private List<Map<String, Object>> entries(int count) {
        return diary == null ? List.of() : diary.query(new double[0]).stream().map(Diary.Match::entry)
                .sorted(Comparator.comparingLong((DiaryEntry e) -> timestamp(e.id())).reversed()).limit(count)
                .map(e -> Map.<String, Object>of("id", e.id(), "at", timestamp(e.id()), "body", e.body(),
                        "confidence", e.metadata().confidence(), "usageCount", e.metadata().usageCount())).toList();
    }

    private static long timestamp(String id) {
        try { return Math.multiplyExact(Long.parseLong(id), 1000L); }
        catch (NumberFormatException | ArithmeticException ignored) { return 0; }
    }

    private Map<String, Object> queue() {
        var items = loop == null ? List.of() : loop.notifications().stream().map(n -> Map.of(
                "text", n.text() == null ? "" : n.text(), "ownText", n.ownText(), "impulse", n.impulse())).toList();
        return Map.of("queued", items.size(), "items", items);
    }

    private Map<String, Object> activity() {
        LocalDate today = LocalDate.now(clock);
        return Map.of("days", java.util.stream.IntStream.rangeClosed(-9, 0).mapToObj(today::plusDays)
                .map(date -> Map.of("date", date.toString(), "replies", STATS.forDay(date))).toList());
    }

    private void people(HttpExchange ex) throws IOException {
        var path = ex.getRequestURI().getPath();
        if (path.equals("/api/relationships")) {
            json(ex, relationships == null ? List.of() : relationships.people().values().stream()
                    .sorted(Comparator.comparingInt(Relationships.Person::intimacy).reversed()
                            .thenComparingLong(Relationships.Person::userId)).map(WebUi::person).toList());
        } else {
            var p = relationships == null ? null : relationships.person(Long.parseLong(path.substring("/api/relationships/".length())));
            if (p == null) { ex.sendResponseHeaders(404, -1); return; }
            json(ex, person(p));
        }
    }

    private static Map<String, Object> person(Relationships.Person p) {
        return Map.of("userId", Long.toString(p.userId()), "name", p.name(), "intimacy", p.intimacy(),
                "coldUntil", p.coldUntil(), "notes", p.notes().stream().distinct().toList(), "lastInteraction", p.lastInteraction());
    }

    private void userPhoto(HttpExchange ex) throws IOException {
        long user = Long.parseLong(ex.getRequestURI().getPath().substring("/api/user-photo/".length()));
        var tg = telegram;
        if (tg == null) { ex.sendResponseHeaders(404, -1); return; }
        image(ex, tg.userPhoto(user).flatMap(photo -> {
            if (photo.sizes == null) return Optional.empty();
            return java.util.Arrays.stream(photo.sizes).filter(s -> s != null && s.photo != null)
                    .max(Comparator.comparingLong(s -> (long) s.width * s.height))
                    .flatMap(s -> tg.download(s.photo.id, java.time.Duration.ofSeconds(5)));
        }));
    }

    private void galleryPhoto(HttpExchange ex) throws IOException {
        if (gallery != null && Files.isDirectory(gallery)) {
            Path root = gallery.toRealPath();
            Path file = root.resolve(ex.getRequestURI().getPath().substring("/gallery/".length())).normalize();
            if (file.startsWith(root) && Files.isRegularFile(file) && file.toRealPath().startsWith(root)) {
                image(ex, Optional.of(file.toRealPath()));
                return;
            }
        }
        ex.sendResponseHeaders(404, -1);
    }

    private void image(HttpExchange ex, Optional<Path> photo) throws IOException {
        if (photo.isEmpty() || !Files.isRegularFile(photo.get())) { ex.sendResponseHeaders(404, -1); return; }
        Path file = photo.get();
        String type = Files.probeContentType(file);
        if (type == null || !List.of("image/jpeg", "image/png", "image/webp", "image/gif", "image/avif").contains(type)) {
            ex.sendResponseHeaders(415, -1); return;
        }
        byte[] bytes = Files.readAllBytes(file);
        ex.getResponseHeaders().set("Content-Type", type);
        String etag = '"' + java.util.UUID.nameUUIDFromBytes(bytes).toString() + '"';
        ex.getResponseHeaders().set("ETag", etag);
        if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) { ex.sendResponseHeaders(304, -1); return; }
        send(ex, 200, type, bytes);
    }

    private record Tail(List<String> lines, long size, long since) {}
    private Tail tail(int n, long since) throws IOException {
        if (logFile == null || !Files.isRegularFile(logFile)) return new Tail(List.of(), 0, 0);
        try (var file = new java.io.RandomAccessFile(logFile.toFile(), "r")) {
            long size = file.length();
            if (since > size) since = 0;
            since = Math.max(0, since);
            long start = Math.max(since, size - Math.max(8192, n * 480L));
            boolean partial = false;
            if (start > 0) { file.seek(start - 1); partial = file.read() != '\n'; }
            file.seek(start);
            byte[] bytes = new byte[(int) (size - start)];
            file.readFully(bytes);
            int end = bytes.length;
            while (end > 0 && bytes[end - 1] != '\n') end--;
            if (end == 0) return new Tail(List.of(), size, start);
            int begin = 0;
            if (partial) while (begin < end && bytes[begin++] != '\n') { /* skip leading fragment */ }
            var lines = new String(bytes, begin, end - begin, StandardCharsets.UTF_8).lines().toList();
            return new Tail(lines.subList(Math.max(0, lines.size() - n), lines.size()), size, start + end);
        }
    }

    private record LogEvent(String time, String level, String logger, String message) {}
    private Map<String, Object> logEntries() throws IOException {
        var lines = tail(1000, 0).lines();
        var events = new ArrayList<LogEvent>();
        String time = "", level = "OTHER", logger = "";
        StringBuilder message = new StringBuilder();
        for (String line : lines) {
            var match = LOG_LINE.matcher(line);
            if (match.matches()) {
                if (!message.isEmpty() || !time.isEmpty()) events.add(new LogEvent(time, level, logger, message.toString()));
                time = match.group(1); level = match.group(2); logger = match.group(3);
                message.setLength(0);
                message.append(match.group(4));
            } else {
                if (!message.isEmpty()) message.append('\n');
                message.append(line);
            }
        }
        if (!message.isEmpty() || !time.isEmpty()) events.add(new LogEvent(time, level, logger, message.toString()));
        return Map.of("events", events.reversed(), "available", logFile != null && Files.isRegularFile(logFile));
    }

    @FunctionalInterface private interface Endpoint { void handle(HttpExchange ex) throws IOException; }
    private void route(String path, Endpoint endpoint) {
        server.createContext(path, ex -> {
            try (ex) {
                // защита от DNS-rebinding: чужая страница резолвит домен на
                // 127.0.0.1 и делает same-origin fetch к панели. Запросы с
                // чужим Host (не localhost и не 127.0.0.1) отклоняются
                String host = ex.getRequestHeaders().getFirst("Host");
                if (host != null) {
                    String name = host.contains(":") ? host.substring(0, host.indexOf(':')) : host;
                    if (!name.equals("localhost") && !name.equals("127.0.0.1") && !name.equals("[::1]")
                            && !name.equals("::1")) {
                        ex.sendResponseHeaders(403, -1);
                        return;
                    }
                }
                String actual = ex.getRequestURI().getPath();
                if (!path.equals("/") && !path.endsWith("/") && !actual.equals(path)
                        && !(path.equals("/api/relationships") && actual.startsWith(path + "/"))) {
                    ex.sendResponseHeaders(404, -1); return;
                }
                ex.getResponseHeaders().set("Cache-Control", "no-cache, private");
                ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                ex.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; img-src 'self' blob:; style-src 'self' 'unsafe-inline'; object-src 'none'; frame-ancestors 'none'");
                if (!ex.getRequestMethod().equals("GET")) { ex.sendResponseHeaders(405, -1); return; }
                requests.incrementAndGet();
                try { endpoint.handle(ex); }
                catch (Exception e) {
                    errors.incrementAndGet();
                    log.debug("Dashboard request failed at {}", path, e);
                    if (ex.getResponseCode() < 0) send(ex, e instanceof IllegalArgumentException ? 400 : 500,
                            "application/json; charset=utf-8", JSON.writeValueAsBytes(Map.of("error", "Не удалось загрузить данные")));
                }
            }
        });
    }

    private static void asset(HttpExchange ex, String name, String type) throws IOException {
        try (var input = WebUi.class.getResourceAsStream("/web/" + name)) {
            if (input == null) throw new IOException("Missing web asset " + name);
            send(ex, 200, type, input.readAllBytes());
        }
    }

    private static void json(HttpExchange ex, Object value) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        send(ex, 200, "application/json; charset=utf-8", JSON.writeValueAsBytes(value));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static int limit(HttpExchange ex, String name, int fallback, int max) {
        return (int) Math.clamp(number(ex, name, fallback), 1, max);
    }

    private static long number(HttpExchange ex, String name, long fallback) {
        String query = ex.getRequestURI().getRawQuery();
        if (query != null) for (String arg : query.split("&")) {
            if (arg.startsWith(name + "=")) {
                try { return Long.parseLong(arg.substring(name.length() + 1)); }
                catch (NumberFormatException ignored) { return fallback; }
            }
        }
        return fallback;
    }
}
