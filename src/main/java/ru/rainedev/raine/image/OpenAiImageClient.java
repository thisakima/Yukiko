package ru.rainedev.raine.image;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Генерация картинок через OpenAI-совместимый эндпоинт (/v1/images/generations).
 * <p>
 * Поддерживает grok-imagine, DALL-E, stable-diffusion через routerai и прочие
 * шлюзы, отдающие ответ в формате OpenAI: {@code {"data": [{"b64_json": "..."}]}}
 * или {@code {"data": [{"url": "..."}]}}.
 */
public final class OpenAiImageClient implements ImageClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiImageClient.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final Path referenceImage;

    public OpenAiImageClient(String baseUrl, String apiKey, List<String> models) {
        this(baseUrl, apiKey, models, null);
    }

    public OpenAiImageClient(String baseUrl, String apiKey, List<String> models, Path referenceImage) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.apiKey = apiKey;
        this.model = models.isEmpty() ? "" : models.get(0);
        this.referenceImage = referenceImage;
    }

    public boolean isAvailable() {
        return apiKey != null && !apiKey.isBlank() && !model.isEmpty();
    }

    /**
     * @param positive описание картинки
     * @param negative что исключить (у некоторых шлюзов поддерживается)
     * @param width    желаемая ширина (округляется до поддерживаемых размеров)
     * @param height   желаемая высота
     * @return байты готовой картинки (PNG или WebP — как пришлёт шлюз)
     */
    @Override
    public boolean wantsKeywordPrompt() {
        return false;   // grok-imagine и подобные ждут обычного описания кадра
    }

    @Override
    public byte[] generate(String positive, String negative, int width, int height,
                           double cfgScale, int steps) {
        return generate(positive, negative, width, height, cfgScale, steps, false);
    }

    @Override
    public byte[] generate(String positive, String negative, int width, int height, double cfgScale, int steps,
                           boolean selfInFrame) {
        // отрицательная часть добавляется в сам промпт: у OpenAI-совместимых
        // шлюзов отдельного поля negative prompt обычно нет
        String prompt = (negative == null || negative.isBlank())
                ? positive
                : positive + ". Avoid: " + negative;

        String size = pickSize(width, height);

        try {
            HttpRequest request = buildRequest(prompt, size, selfInFrame);
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(
                        "Генерация отказала (%d): %s".formatted(response.statusCode(),
                                shorten(response.body())));
            }
            JsonNode root = mapper.readTree(response.body());
            if (root == null) {
                throw new IllegalStateException("Генерация вернула пустой ответ");
            }
            JsonNode data = root.path("data");
            if (!data.isArray() || data.isEmpty()) {
                throw new IllegalStateException("Генерация вернула пустой ответ");
            }
            JsonNode first = data.get(0);
            if (first.hasNonNull("b64_json")) {
                // getMimeDecoder: часть шлюзов вставляет переводы строк в b64,
                // а строгий decoder на них падает
                return Base64.getMimeDecoder().decode(first.get("b64_json").asText());
            }
            if (first.hasNonNull("url")) {
                return download(first.get("url").asText());
            }
            throw new IllegalStateException("В ответе нет ни b64_json, ни url");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Генерация прервана", e);
        } catch (IOException e) {
            throw new IllegalStateException("Генерация недоступна: " + e.getMessage(), e);
        }
    }

    HttpRequest buildRequest(String prompt, String size, boolean selfInFrame) throws IOException {
        boolean useReference = selfInFrame && referenceImage != null;
        var request = HttpRequest.newBuilder(URI.create(baseUrl + (useReference ? "images/edits" : "images/generations")))
                .header("Authorization", "Bearer " + apiKey).timeout(Duration.ofMinutes(3));
        if (!useReference) {
            ObjectNode body = mapper.createObjectNode().put("model", model).put("prompt", prompt)
                    .put("n", 1).put("size", size).put("response_format", "b64_json");
            return request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        }
        if (!Files.isRegularFile(referenceImage) || !isPngOrJpeg(referenceImage)) {
            // probeContentType на Linux без mime-базы часто возвращает null,
            // поэтому проверяем магические байты напрямую
            throw new IOException("camera_reference_image must point to a PNG or JPEG file");
        }
        String boundary = "raine-" + java.util.UUID.randomUUID();
        boolean png = isPngOrJpeg(referenceImage);
        String prefix = part(boundary, "model", model) + part(boundary, "size", size)
                + part(boundary, "prompt", "Use the reference only for facial identity and rendering style. "
                + "Create a new composition, use the saved outfit exactly, and do not copy the reference clothes, accessories or background.\n" + prompt)
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"image\"; filename=\"reference."
                + (png ? "png" : "jpg")
                + "\"\r\nContent-Type: " + (png ? "image/png" : "image/jpeg") + "\r\n\r\n";
        return request.header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(prefix),
                        HttpRequest.BodyPublishers.ofFile(referenceImage),
                        HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"))).build();
    }

    private static String part(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private byte[] download(String url) {
        try {
            HttpResponse<byte[]> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(45)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2 || response.body().length == 0) {
                throw new IllegalStateException("Картинку не удалось забрать (%d)".formatted(response.statusCode()));
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Загрузка прервана", e);
        } catch (IOException e) {
            throw new IllegalStateException("Картинку не удалось забрать: " + e.getMessage(), e);
        }
    }

    /** PNG/JPEG по сигнатуре файла: первые байты надёжнее таблицы mime. */
    private static boolean isPngOrJpeg(Path file) {
        try (var input = Files.newInputStream(file)) {
            byte[] head = input.readNBytes(4);
            if (head.length >= 4 && head[0] == (byte) 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') {
                return true;
            }
            if (head.length >= 3 && head[0] == (byte) 0xFF && head[1] == (byte) 0xD8 && head[2] == (byte) 0xFF) {
                return true;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * OpenAI-совместимые шлюзы принимают только определённые размеры.
     * Приводим произвольные 768–1024 к ближайшему поддерживаемому.
     */
    private static String pickSize(int width, int height) {
        double ratio = (double) width / Math.max(1, height);
        if (ratio > 1.2) {
            return "1536x1024";   // landscape
        }
        if (ratio < 0.8) {
            return "1024x1536";   // portrait
        }
        return "1024x1024";
    }

    private static String shorten(String body) {
        if (body == null) {
            return "";
        }
        String text = body.strip().replace("\n", " ");
        return text.length() > 300 ? text.substring(0, 300) + "..." : text;
    }
}
