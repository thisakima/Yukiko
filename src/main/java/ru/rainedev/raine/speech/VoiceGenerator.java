package ru.rainedev.raine.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

/**
 * Записывает голосовое сообщение: синтезирует речь и упаковывает её в тот
 * формат, который Telegram принимает как голосовое, а не как файл.
 */
public final class VoiceGenerator {

    private static final Logger log = LoggerFactory.getLogger(VoiceGenerator.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    private final Config.Voice config;
    private final Path directory;

    public VoiceGenerator(Config.Voice config, Path directory) {
        this.config = config;
        this.directory = directory;
    }

    public boolean isAvailable() {
        return config.enabled() && config.apiKey() != null && !config.apiKey().isBlank();
    }

    /** Готовое голосовое: файл и длительность, которую надо показать в Telegram. */
    public record Voice(Path file, int seconds) {}

    public Voice speak(String text) {
        short[] samples = synthesize(text);
        if (samples == null || samples.length == 0) {
            throw new IllegalStateException("Синтез вернул пустой звук");
        }
        byte[] ogg = OggOpus.encode(samples, config.sampleRate(), config.bitrate());

        try {
            Files.createDirectories(directory);
            Path file = directory.resolve(System.currentTimeMillis() + ".ogg");
            Files.write(file, ogg);
            int rate = config.sampleRate() > 0 ? config.sampleRate() : 24_000;
            int seconds = Math.max(1, samples.length / rate);
            log.info("Записано голосовое на {} с: {}", seconds, file.getFileName());
            return new Voice(file, seconds);
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось сохранить голосовое", e);
        }
    }

    /**
     * Моно-отсчёты на частоте синтеза. Формат ответа заранее неизвестен:
     * эндпоинт умеет отдавать и отсчёты, и wav, и mp3, и opus — что пришло,
     * то и разбирается.
     */
    private short[] synthesize(String text) {
        if ("fish".equalsIgnoreCase(config.provider())) {
            return fish(text);
        }
        return openAi(text);
    }

    private short[] openAi(String text) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", config.model());
        body.put("voice", config.voice());
        body.put("input", text);
        body.put("response_format", config.format());
        // язык называется явно: иначе синтез угадывает его по тексту и на
        // коротких репликах вроде «ага» может заговорить по-английски
        if (config.language() != null && !config.language().isBlank()) {
            body.put("language", config.language());
        }
        body.put("speed", config.speed());

        try {
            String url = withSlash(config.baseUrl()) + "audio/speech";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .timeout(Duration.ofMinutes(2))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();

            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("Синтез речи отказал (%d)".formatted(response.statusCode()));
            }
            byte[] sound = response.body();
            if (sound.length < 2) {
                throw new IllegalStateException("Синтез вернул пустой звук");
            }
            return Sound.decode(sound, contentType(response), config.sampleRate());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Синтез прерван", e);
        } catch (IOException e) {
            throw new IllegalStateException("Синтез недоступен: " + e.getMessage(), e);
        }
    }

    private short[] fish(String text) {
        ObjectNode body = mapper.createObjectNode();
        body.put("text", text);
        body.put("reference_id", config.voice());
        // Fish сырых отсчётов не отдаёт — только контейнеры
        body.put("format", "pcm".equalsIgnoreCase(config.format()) ? "wav" : config.format());

        try {
            String url = withSlash(config.baseUrl()) + "tts";
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .header("model", config.model())
                    .timeout(Duration.ofMinutes(2))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();

            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("Fish Audio отказал (%d): %s".formatted(response.statusCode(),
                        new String(response.body(), StandardCharsets.UTF_8)));
            }
            if (response.body() == null || response.body().length < 2) {
                throw new IllegalStateException("Fish Audio вернул пустой звук");
            }
            return Sound.decode(response.body(), contentType(response), config.sampleRate());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Синтез прерван", e);
        } catch (IOException e) {
            throw new IllegalStateException("Fish Audio недоступен: " + e.getMessage(), e);
        }
    }

    /** Что эндпоинт назвал в заголовке ответа: по этому решается, как читать звук. */
    private static String contentType(HttpResponse<byte[]> response) {
        return response.headers().firstValue("content-type").orElse("");
    }

    private static String withSlash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }
}
