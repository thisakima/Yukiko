package ru.rainedev.raine.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

/**
 * Распознавание речи из файла.
 * <p>
 * Голосовые и кружки расшифровывает сам Telegram — за премиум, качественно
 * и бесплатно для нас. Но у обычного видео он этого не делает, а половина
 * смысла ролика обычно как раз в звуке. Для таких случаев есть этот путь.
 */
public final class SpeechToText {

    private static final Logger log = LoggerFactory.getLogger(SpeechToText.class);

    private static final String BOUNDARY = "----RaineAudioBoundary";

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    private final Config.Hearing config;

    /**
     * Модель, которая уже сработала. Без этого каждая расшифровка сначала
     * бьётся в настроенную чат-модель, получает «model unavailable» и только
     * потом доходит до рабочей — лишний запрос и лишняя задержка.
     */
    private volatile String workingModel;

    public SpeechToText(Config.Hearing config) {
        this.config = config;
    }

    public boolean isAvailable() {
        return config.enabled() && config.apiKey() != null && !config.apiKey().isBlank();
    }

    /**
     * Модели распознавания по очереди. В конфиге часто стоит чат-модель
     * (например google/gemini-3.8-flash), а она на /audio/transcriptions
     * отвечает «model unavailable». Поэтому после настроенной модели пробуем
     * whisper-1 — он есть у любого OpenAI-совместимого шлюза.
     */
    java.util.List<String> models() {
        java.util.List<String> list = new java.util.ArrayList<>();
        if (workingModel != null) {
            list.add(workingModel);
        }
        if (config.model() != null && !config.model().isBlank()
                && !config.model().strip().equals(workingModel)) {
            list.add(config.model().strip());
        }
        for (String fallback : new String[]{"whisper-1", "openai/whisper-1"}) {
            if (!list.contains(fallback)) {
                list.add(fallback);
            }
        }
        return list;
    }

    /** @return что услышано или пусто, если не вышло */
    public Optional<String> listen(Path audio) {
        try {
            String name = audio.getFileName().toString();
            String type = name.endsWith(".webm") ? "audio/webm" : name.endsWith(".wav") ? "audio/wav" : "audio/ogg";
            return listen(Files.readAllBytes(audio), name, type);
        } catch (IOException e) {
            log.warn("Не удалось прочитать аудио: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Распознать фрагмент непосредственно из памяти, без скачивания ролика. */
    public Optional<String> listen(byte[] audio, String filename, String contentType) {
        return listenDetailed(audio, filename, contentType).map(Result::text);
    }

    public record Result(String text, String model, boolean audioUnderstanding) {}

    public Optional<Result> listenDetailed(byte[] audio, String filename, String contentType) {
        if (!isAvailable()) {
            return Optional.empty();
        }
        if (audio == null || audio.length == 0) return Optional.empty();
        if (isAudioChatModel(config.model())) {
            Optional<String> heard = listenWithAudioChat(audio, contentType);
            return heard.map(text -> new Result(text, config.model(), true));
        }
        for (String model : models()) {
            if (Thread.currentThread().isInterrupted()) return Optional.empty();
            if (isAudioChatModel(model)) continue;
            Optional<String> heard = listenWith(audio, filename, contentType, model);
            if (heard.isPresent()) {
                workingModel = model;
                return Optional.of(new Result(heard.get(), model, false));
            }
        }
        return Optional.empty();
    }

    static boolean isAudioChatModel(String model) {
        if (model == null) return false;
        String name = model.toLowerCase(java.util.Locale.ROOT);
        return name.contains("gemini") || (name.contains("qwen") && name.contains("omni"));
    }

    /** Multimodal models use chat completions; Qwen Omni accepts WAV or MP3. */
    private Optional<String> listenWithAudioChat(byte[] audio, String contentType) {
        String format = switch (contentType == null ? "" : contentType) {
            case "audio/wav", "audio/x-wav" -> "wav";
            case "audio/mpeg" -> "mp3";
            case "audio/ogg" -> "ogg";
            case "audio/webm" -> "webm";
            default -> "";
        };
        if (format.isEmpty()) return Optional.empty();
        boolean qwen = config.model().toLowerCase(java.util.Locale.ROOT).contains("qwen");
        if (qwen && format.equals("ogg")) {
            try {
                audio = wav(Sound.ogg(audio, 16000), 16000);
                format = "wav";
            } catch (IOException | RuntimeException e) {
                log.warn("Не удалось подготовить Ogg для Qwen: {}", e.getMessage());
                return Optional.empty();
            }
        }
        var body = mapper.createObjectNode();
        body.put("model", config.model());
        body.put("max_tokens", 512);
        body.put("temperature", 0.2);
        if (qwen) body.put("reasoning_effort", "none");
        var parts = body.putArray("messages").addObject().put("role", "user").putArray("content");
        parts.addObject().put("type", "text").put("text", "Describe the audible sound in Russian for someone who cannot hear this clip. "
                + "Be concise and concrete: identify speech and its words where clear, voice, intonation and apparent emotion; "
                + "describe music, instruments, rhythm, background noises and notable changes when audible. "
                + "Name a song or artist only if confidently recognizable; otherwise say the identification is uncertain. "
                + "Distinguish what you hear from interpretation. Do not invent lyrics, identity or missing context. "
                + "If silent, unintelligible or uncertain, say so. No preamble or self-reference.");
        var input = parts.addObject().put("type", "input_audio").putObject("input_audio");
        input.put("data", java.util.Base64.getEncoder().encodeToString(audio));
        input.put("format", format);
        try {
            String url = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";
            var request = HttpRequest.newBuilder(URI.create(url + "chat/completions"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .timeout(Duration.ofSeconds(90))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                log.warn("Аудио в {}: HTTP {}: {}", config.model(), response.statusCode(), response.body());
                return Optional.empty();
            }
            String dropped = response.headers().firstValue("x-pv-dropped-params").orElse("");
            if (qwen && dropped.contains("reasoning_effort")) log.warn("Шлюз не применил reasoning_effort для {}", config.model());
            var root = mapper.readTree(response.body());
            var reasoningTokens = root.path("usage").path("completion_tokens_details").path("reasoning_tokens");
            if (qwen && reasoningTokens.asInt(0) > 0) {
                log.warn("{} вернула {} reasoning-токенов при reasoning_effort=none", config.model(), reasoningTokens.asInt());
            }
            String text = root.path("choices").path(0).path("message").path("content").asText("").strip();
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            log.warn("Не удалось передать аудио в {}: {}", config.model(), e.getMessage());
            return Optional.empty();
        }
    }

    private static byte[] wav(short[] samples, int sampleRate) {
        var out = java.nio.ByteBuffer.allocate(44 + samples.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samples.length * 2);
        out.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        out.putInt(sampleRate).putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples.length * 2);
        for (short sample : samples) out.putShort(sample);
        return out.array();
    }

    private Optional<String> listenWith(byte[] audio, String filename, String contentType, String model) {
        // Шлюз иногда отвечает 5xx на ровном месте («media_submit_failed»).
        // Это временное, поэтому один короткий повтор, а не смена модели.
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                byte[] body = multipart(audio, filename, contentType, model);
                String url = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";
                HttpRequest request = HttpRequest.newBuilder(URI.create(url + "audio/transcriptions"))
                        .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                        .header("Authorization", "Bearer " + config.apiKey())
                        .timeout(Duration.ofMinutes(3))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build();

                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status / 100 != 2) {
                    log.warn("Распознавание моделью {} вернуло {}: {}", model, status, response.body());
                    // 5xx — временная беда шлюза, повторяем; 4xx — модель не
                    // подходит, сразу идём к следующей
                    if (status >= 500 && attempt < 2) {
                        Thread.sleep(500);
                        continue;
                    }
                    return Optional.empty();
                }
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(response.body());
                if (root == null) {
                    return Optional.empty();
                }
                String heard = root.path("text").asText("").strip();
                return heard.isEmpty() ? Optional.empty() : Optional.of(heard);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (IOException e) {
                log.warn("Распознать речь моделью {} не вышло (попытка {}): {}", model, attempt, e.getMessage());
                if (attempt >= 2) {
                    return Optional.empty();
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    /** Файл отправляется формой — так этот метод и устроен у всех, кто его умеет. */
    private byte[] multipart(byte[] audio, String filename, String contentType, String model) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(field("model", model));
        out.write(("--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename.replaceAll("[^A-Za-z0-9._-]", "_") + "\"\r\n"
                + "Content-Type: " + ("audio/webm".equals(contentType) ? "audio/webm" : "audio/wav".equals(contentType) ? "audio/wav" : "audio/ogg") + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(audio);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        if (!config.language().isBlank()) {
            out.write(field("language", config.language()));
        }
        out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] field(String name, String value) {
        return ("--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(StandardCharsets.UTF_8);
    }
}
