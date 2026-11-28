package ru.rainedev.raine.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

/**
 * Клиент к любому OpenAI-совместимому эндпоинту (routerai, openrouter, ollama).
 * <p>
 * Стриминг сознательно не используется: в агентном цикле важен цельный ответ
 * с вызовами инструментов, а не постепенный вывод текста.
 */
public final class OpenAiCompatibleClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleClient.class);
    private static final int MAX_ATTEMPTS = 3;

    /** С этого размера запрос считается тяжёлым и шлюз начинает отваливаться. */
    private static final int LARGE_REQUEST_KB = 180;

    /**
     * Предел длины ответа. Без него модель изредка застревает в бесконечном
     * рассуждении, и ход упирается в предел времени вместо ответа.
     */
    private static final int MAX_OUTPUT_TOKENS = 8192;

    /**
     * Признак разговора. Посредник держит по нему кэш подсказки: при двух
     * десятках шагов на одно уведомление разница видна прямо в счёте.
     */
    private final String sessionId = java.util.UUID.randomUUID().toString();

    private final ObjectMapper mapper = new ObjectMapper();
    @FunctionalInterface
    interface Sender {
        HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException;
    }

    private final Sender sender;
    private final java.util.function.Consumer<Duration> pause;

    private final Config.Llm config;
    /** Последний «требует оператора» отказ: действует 5 минут, не навсегда —
     * транзиентный 403 от шлюза не должен хоронить все вызовы до рестарта. */
    private volatile LlmFailure blocked;
    private volatile long blockedUntil;
    /** Предел модели эмбеддингов — 8192 токена; на кириллице это заметно меньше букв. */
    private static final int MAX_EMBEDDING_CHARS = 8_000;

    private static final java.time.Duration BLOCKED_TTL = java.time.Duration.ofMinutes(5);

    private final Config.Embedding embedding;

    public OpenAiCompatibleClient(Config.Llm config, Config.Embedding embedding) {
        this(config, embedding, defaultSender(), OpenAiCompatibleClient::sleep);
    }

    OpenAiCompatibleClient(Config.Llm config, Config.Embedding embedding, Sender sender,
                           java.util.function.Consumer<Duration> pause) {
        this.config = config;
        this.embedding = embedding;
        this.sender = sender;
        this.pause = pause;
    }

    private static Sender defaultSender() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        return request -> http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Override
    public String modelName() {
        return config.model();
    }

    @Override
    public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
        ChatResponse response = complete(chatBody(systemPrompt, history, tools), Duration.ofMinutes(5), MAX_ATTEMPTS);
        // посредники перед DeepSeek иногда не распарс tool-call и отдают его
        // сырыми DSML-тегами в тексте. Вне tools-режима это видно по мусору в
        // text(): один ретрай собирает чистый ответ
        if (tools == null && isRawToolMarkup(response.text())) {
            log.warn("Ответ модели пришёл сырыми tool-тегами — запрашиваю заново");
            response = complete(chatBody(systemPrompt, history, tools), Duration.ofMinutes(5), 2);
        }
        return response;
    }

    /** Сырой формат tool-call (DSML/gofer/шаблонный) в тексте вместо обычного ответа. */
    static boolean isRawToolMarkup(String text) {
        return text != null && (text.contains("<｜") || text.contains("DSML")
                || text.contains("<tool_call>") || text.contains("</tool_call>")
                || text.contains("<invoke") || text.contains("</invoke>"));
    }

    private ChatResponse complete(ObjectNode body, Duration timeout, int attempts) {
        String response = post(config.baseUrl(), config.apiKey(), "chat/completions", body,
                timeout, attempts);
        Transcript.save(withoutImageData(body), response);
        try {
            ChatResponse parsed = mapper.readValue(response, ChatResponse.class);
            if (parsed.usage() != null) {
                log.debug("LLM prefix cache: {} cached / {} input tokens",
                        parsed.usage().cachedInputTokens().map(String::valueOf).orElse("not reported"),
                        parsed.usage().promptTokens());
            }
            return parsed;
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось разобрать ответ модели", e);
        }
    }

    ObjectNode chatBody(String systemPrompt, List<Message> history, JsonNode tools) {
        boolean withTools = tools != null && tools.isArray() && !tools.isEmpty();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", config.model());
        body.put("temperature", config.temperature());
        body.put("max_tokens", MAX_OUTPUT_TOKENS);
        body.set("messages", wireMessages(buildMessages(systemPrompt, history, withTools)));
        if (withTools) {
            body.set("tools", tools);
            body.put("tool_choice", "auto");
        }
        return body;
    }

    /**
     * Сообщения так, как их ждёт эндпоинт. Текст реплик уходит как есть, а
     * приложенные картинки (скриншоты экрана) — отдельным сообщением
     * пользователя сразу после результатов инструментов того же шага:
     * картинку внутри tool-сообщения понимают не все посредники, а
     * пользовательскую — любой, и порядок «вызовы → результаты → снимки»
     * остаётся допустимым для всех.
     */
    private ArrayNode wireMessages(List<Message> messages) {
        ArrayNode out = mapper.createArrayNode();
        List<Attachment> shots = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            out.add(textMessage(message));
            if (!message.attachmentsOrEmpty().isEmpty()) {
                String what = firstLine(message.content());
                for (Message.Attachment shot : message.attachmentsOrEmpty()) {
                    shots.add(new Attachment(shot, "After " + (message.toolCallId() == null ? "your action" : message.toolCallId())
                            + " (" + what + "). " + (shot.caption() == null ? "" : shot.caption())));
                }
            }
            // снимки ждут, пока не кончатся результаты инструментов этого шага:
            // между tool-сообщениями пользовательское некоторые шлюзы не принимают
            boolean toolRunContinues = i + 1 < messages.size() && messages.get(i + 1).role() == Message.Role.TOOL;
            if (!shots.isEmpty() && !toolRunContinues) {
                out.add(imageMessage(shots));
                shots.clear();
            }
        }
        return out;
    }

    /** Снимок вместе с подписью: какая это картинка и в каких координатах по ней попадать. */
    private record Attachment(Message.Attachment image, String caption) {}

    /** Реплика только текстом — ровно тот JSON, что получался и раньше. */
    private ObjectNode textMessage(Message message) {
        ObjectNode node = mapper.createObjectNode();
        node.put("role", message.role().name().toLowerCase(java.util.Locale.ROOT));
        if (message.content() != null) {
            node.put("content", message.content());
        }
        if (message.toolCalls() != null) {
            node.set("tool_calls", mapper.valueToTree(message.toolCalls()));
        }
        if (message.toolCallId() != null) {
            node.put("tool_call_id", message.toolCallId());
        }
        if (message.reasoningContent() != null) {
            node.put("reasoning_content", message.reasoningContent());
        }
        return node;
    }

    private ObjectNode imageMessage(List<Attachment> shots) {
        ObjectNode node = mapper.createObjectNode();
        node.put("role", "user");
        var parts = node.putArray("content");
        parts.addObject().put("type", "text").put("text", "Screenshots of your browser, oldest first. Each picture is preceded by "
                + "what it shows and how its coordinates are counted. Take click coordinates only from a whole-screen picture, "
                + "in the scale its caption names: x to the right, y downwards.");
        for (Attachment shot : shots) {
            parts.addObject().put("type", "text").put("text", shot.caption());
            addImage(parts, shot.image());
        }
        return node;
    }

    private static void addImage(ArrayNode parts, Message.Attachment image) {
        parts.addObject()
                .put("type", "image_url")
                .putObject("image_url")
                .put("url", "data:" + image.mime() + ";base64,"
                        + java.util.Base64.getEncoder().encodeToString(image.data()));
    }

    private static String firstLine(String content) {
        if (content == null || content.isBlank()) {
            return "done";
        }
        String line = content.strip().lines().findFirst().orElse("done");
        return line.length() > 160 ? line.substring(0, 160) + "…" : line;
    }

    /** Копия запроса без самих картинок: журнал читают глазами, а не base64. */
    static JsonNode withoutImageData(JsonNode body) {
        JsonNode copy = body.deepCopy();
        for (JsonNode message : copy.path("messages")) {
            JsonNode content = message.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                JsonNode imageUrl = part.path("image_url");
                JsonNode url = imageUrl.path("url");
                if (url.isTextual() && url.textValue().startsWith("data:")) {
                    ((ObjectNode) imageUrl).put("url", "[image omitted, " + url.textValue().length() + " chars]");
                }
            }
        }
        return copy;
    }

    /**
     * Ставит неизменную системную инструкцию перед динамической историей.
     * Если старый вызывающий передал тот же префикс в истории, не дублирует его.
     * <p>
     * Вспомогательные вызовы (память, дневник, пересказ) идут без инструментов,
     * но в контексте живого разговора остаются assistant tool_calls и
     * tool-результаты. Без описания инструментов шлюз отвечает 400, поэтому
     * такой разговор разворачивается в обычный текст.
     */
    static List<Message> buildMessages(String systemPrompt, List<Message> history, boolean withTools) {
        List<Message> prepared = withTools ? history : flatten(history);
        List<Message> messages = new ArrayList<>(prepared.size() + 1);
        int first = 0;
        String prefix = systemPrompt;
        if ((prefix == null || prefix.isBlank()) && !prepared.isEmpty()
                && prepared.getFirst().role() == Message.Role.SYSTEM) prefix = prepared.getFirst().content();
        if (prefix != null && !prefix.isBlank()) messages.add(Message.system(prefix));
        // Older callers sometimes supplied the same prefix in both the argument and history.
        while (first < prepared.size() && prepared.get(first).role() == Message.Role.SYSTEM
                && java.util.Objects.equals(prefix, prepared.get(first).content())) first++;
        messages.addAll(prepared.subList(first, prepared.size()));
        return messages;
    }

    /**
     * Превращает разговор с инструментами в обычную переписку: assistant-вызовы
     * без слов выбрасываются, а результаты инструментов становятся репликами
     * пользователя. Для пересказа и памяти важен сам текст, а не протокол
     * вызовов — и без него шлюз принимает запрос.
     */
    static List<Message> flatten(List<Message> history) {
        List<Message> out = new ArrayList<>();
        StringBuilder toolResults = new StringBuilder();
        for (Message message : history) {
            switch (message.role()) {
                case TOOL -> appendToolResult(toolResults, message.content());
                case ASSISTANT -> {
                    flushToolResults(out, toolResults);
                    if (message.content() != null && !message.content().isBlank()) {
                        out.add(Message.assistant(message.content()));
                    }
                }
                case USER -> {
                    flushToolResults(out, toolResults);
                    addUser(out, message.content());
                }
                default -> {
                    flushToolResults(out, toolResults);
                    out.add(message);
                }
            }
        }
        flushToolResults(out, toolResults);
        return out;
    }

    private static void appendToolResult(StringBuilder pending, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        if (!pending.isEmpty()) {
            pending.append("\n\n");
        }
        pending.append(content.strip());
    }

    private static void flushToolResults(List<Message> out, StringBuilder pending) {
        if (pending.isEmpty()) {
            return;
        }
        addUser(out, pending.toString());
        pending.setLength(0);
    }

    /** Подряд идущие реплики пользователя склеиваются: шлюзы любят чередование. */
    private static void addUser(List<Message> out, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        if (!out.isEmpty() && out.getLast().role() == Message.Role.USER) {
            Message last = out.removeLast();
            out.add(Message.user(last.content() + "\n\n" + content));
        } else {
            out.add(Message.user(content));
        }
    }

    @Override
    public String describeImage(String model, String systemPrompt, String context, byte[] image) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);

        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);

        // картинка идёт отдельной частью сообщения, а не тегом внутри текста:
        // так её видит любой OpenAI-совместимый шлюз. Границы вложения при этом
        // всё равно называются словами: иначе при нескольких картинках непонятно,
        // где кончается одна и начинается другая
        ObjectNode userMessage = messages.addObject();
        userMessage.put("role", "user");
        var parts = userMessage.putArray("content");
        parts.addObject().put("type", "text").put("text", context);
        parts.addObject().put("type", "text").put("text", "<attachments>");
        addImage(parts, new Message.Attachment(mimeOf(image), image));
        parts.addObject().put("type", "text").put("text", "</attachments>");

        // Зрение — вспомогательное: лучше быстро остаться без описания
        // картинки, чем держать весь ход три минуты (и ещё столько же на повтор).
        String response = post(config.baseUrl(), config.apiKey(), "chat/completions", body,
                Duration.ofSeconds(60), 2);
        try {
            return mapper.readValue(response, ChatResponse.class).text();
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось разобрать описание картинки", e);
        }
    }

    @Override
    public double[] embedding(String input) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", embedding.model());
        // пустую строку эндпоинт не принимает, а пустой текст встречается
        body.put("input", input == null || input.isBlank() ? " " : trimmed(input));

        String response = post(embedding.baseUrl(), embedding.apiKey(), "embeddings", body,
                Duration.ofMinutes(2));
        try {
            JsonNode vector = mapper.readTree(response).path("data").path(0).path("embedding");
            if (!vector.isArray() || vector.isEmpty()) {
                throw new IllegalStateException("Эндпоинт не вернул непустой вектор эмбеддинга");
            }
            double[] result = new double[vector.size()];
            for (int i = 0; i < result.length; i++) {
                JsonNode value = vector.get(i);
                if (!value.isNumber() || !Double.isFinite(value.doubleValue())) {
                    throw new IllegalStateException("Эндпоинт вернул некорректное значение эмбеддинга");
                }
                result[i] = value.doubleValue();
            }
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось разобрать эмбеддинг", e);
        }
    }

    /**
     * У модели эмбеддингов свой предел длины, и превышение она встречает
     * отказом, а не усечением: вектор не считается, и на той стороне просто
     * ничего не вспоминается. Лучше посчитать вектор по началу текста,
     * чем не посчитать вовсе.
     */
    /** Короткая версия тела ответа для журнала: без простыни на пол-экрана. */
    private static String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replaceAll("\\s+", " ").strip();
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }

    private static String trimmed(String input) {
        if (input.length() <= MAX_EMBEDDING_CHARS) {
            return input;
        }
        log.debug("Текст для вектора длиннее допустимого, обрезан: {} → {} символов",
                input.length(), MAX_EMBEDDING_CHARS);
        return input.substring(0, MAX_EMBEDDING_CHARS);
    }

    private String post(String baseUrl, String apiKey, String path, ObjectNode body, Duration timeout) {
        return post(baseUrl, apiKey, path, body, timeout, MAX_ATTEMPTS);
    }

    private String post(String baseUrl, String apiKey, String path, ObjectNode body, Duration timeout,
                        int maxAttempts) {
        LlmFailure unavailable = blocked;
        if (unavailable != null) {
            if (System.currentTimeMillis() < blockedUntil) throw unavailable;
            blocked = null;   // срок истёк — пробуем снова
        }
        HttpRequest request;
        try {
            String payload = mapper.writeValueAsString(body);
            // Размер запроса стоит видеть: на очень больших шлюзы отвечают
            // 502/504, и без этой строки в логе причина неочевидна.
            int kilobytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length / 1024;
            if (kilobytes > LARGE_REQUEST_KB) {
                log.warn("Большой запрос к модели: {} КБ — шлюз может ответить 502/504", kilobytes);
            } else {
                log.debug("Запрос к модели: {} КБ", kilobytes);
            }
var builder = HttpRequest.newBuilder(URI.create(withSlash(baseUrl) + path))
                .header("Content-Type", "application/json")
                // у локального эмбеддера ключа может не быть: на пустой Bearer
                // некоторые прокси отвечают отказом
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(payload));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        // Стабильный идентификатор сессии помогает шлюзу вести запросы одного
        // разговора к тому же узлу — от этого зависит попадание в кэш префикса.
        builder.header("x-session-id", sessionId);
            request = builder.build();
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось собрать запрос", e);
        }

        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpResponse<String> response = sender.send(request);
                if (response.statusCode() / 100 == 2) {
                    return response.body();
                }
                LlmFailure failure = new LlmFailure(response.statusCode(),
                        "Ошибка эндпоинта (%d): %s".formatted(response.statusCode(), abbreviate(response.body())));
                if (!failure.retryable()) {
                    if (failure.requiresOperator()) {
                        blocked = failure;
                        blockedUntil = System.currentTimeMillis() + BLOCKED_TTL.toMillis();
                    }
                    throw failure;
                }
                lastFailure = failure;
                if (attempt < maxAttempts) {
                    Duration delay = retryDelay(response.headers().firstValue("Retry-After").orElse(""), attempt);
                    // Тело ответа нужно в логе: по одному коду 400 не понять,
                    // что именно не понравилось провайдеру.
                    log.warn("Эндпоинт {}: {} — повтор через {} с", response.statusCode(),
                            abbreviate(response.body()), delay.toSeconds());
                    pause.accept(delay);
                    continue;
                }
            } catch (IOException e) {
                lastFailure = new UncheckedIOException("Сеть недоступна", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Запрос прерван", e);
            }

            if (attempt < maxAttempts) {
                log.warn("Попытка {} из {} не удалась: {}", attempt, maxAttempts, lastFailure.getMessage());
                pause.accept(Duration.ofSeconds(2L * attempt));
            }
        }
        throw lastFailure;
    }

    static Duration retryDelay(String header, int attempt) {
        long seconds = 2L * attempt;
        try { seconds = Math.max(seconds, Long.parseLong(header.strip())); }
        catch (NumberFormatException ignored) {
            try {
                var date = java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
                seconds = Math.max(seconds, Duration.between(java.time.Instant.now(), date.toInstant()).toSeconds());
            } catch (java.time.format.DateTimeParseException invalid) { /* use backoff */ }
        }
// больше двух минут ждать Retry-After нельзя: разговор остынет
        return Duration.ofSeconds(Math.clamp(seconds, 1, 120));
    }

    private static String withSlash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание прервано", e);
        }
    }

    private static String mimeOf(byte[] b) {
        if (b.length >= 12 && b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46
                && b[8] == 0x57 && b[9] == 0x45 && b[10] == 0x42 && b[11] == 0x50) {
            return "image/webp";
        }
        if (b.length >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) {
            return "image/png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (b.length >= 3 && b[0] == 0x47 && b[1] == 0x49 && b[2] == 0x46) {
            return "image/gif";
        }
        return "image/jpeg";
    }
}
