package ru.rainedev.raine.browser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Клиент Camoufox-моста (firefox_bridge.py): антидетект Firefox для сайтов,
 * режущих автоматизацию (TikTok и подобные). Playwright-сборка палится их
 * SDK, Camoufox — нет: webdriver убран на уровне сборки, TLS-отпечаток
 * системный, фингерпринт живой.
 * <p>
 * Мост поднимается отдельным процессом ({@code firefox_bridge.py},
 * venv_calls) и слушает 127.0.0.1 — протокол: JSON-строка запроса, JSON-строка
 * ответа.
 */
public final class CamoufoxBridge implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CamoufoxBridge.class);

    public static final int DEFAULT_PORT = 19879;

    private final ObjectMapper mapper = new ObjectMapper();
    private final int port;
    private Socket socket;
    private BufferedReader reader;
    private OutputStream writer;

    private CamoufoxBridge(int port) {
        this.port = port;
    }

    /** Подключается к уже запущенному мосту; null — мост не поднят. */
    public static CamoufoxBridge connect(int port) {
        CamoufoxBridge bridge = new CamoufoxBridge(port);
        try {
            bridge.socket = new Socket("127.0.0.1", port);
            bridge.socket.setSoTimeout(120_000);
            bridge.reader = new BufferedReader(new InputStreamReader(bridge.socket.getInputStream(), StandardCharsets.UTF_8));
            bridge.writer = bridge.socket.getOutputStream();
            log.info("Camoufox-мост подключён на :{}", port);
            return bridge;
        } catch (Exception e) {
            log.debug("Camoufox-мост на :{} не поднят: {}", port, e.getMessage());
            bridge.closeQuietly();
            return null;
        }
    }

    /** Подключается, а если мост не запущен — стартует его процесс и ждёт. */
    public static CamoufoxBridge connectOrLaunch(Path venvPython, Path bridgeScript, boolean headless) {
        CamoufoxBridge bridge = connect(DEFAULT_PORT);
        if (bridge != null) return bridge;
        try {
            List<String> command = new ArrayList<>(List.of(venvPython.toString(), bridgeScript.toString()));
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.environment().put("FF_BRIDGE_HEADLESS", headless ? "true" : "false");
            pb.redirectErrorStream(true);
            Process process = pb.start();
            // журнал моста в отдельный файл: не мешает основному журналу
            Path logFile = Path.of("logs", "camoufox-bridge.log");
            if (logFile.getParent() != null) Files.createDirectories(logFile.getParent());
            Thread logPump = new Thread(() -> {
                try (var in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                     var out = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        out.write(line);
                        out.newLine();
                        out.flush();
                    }
                } catch (Exception ignored) {
                }
            }, "camoufox-bridge-log");
            logPump.setDaemon(true);
            logPump.start();
            // ждём подъёма сокета до 40 секунд (запуск браузера небыстрый)
            for (int attempt = 0; attempt < 40; attempt++) {
                Thread.sleep(1000);
                bridge = connect(DEFAULT_PORT);
                if (bridge != null) return bridge;
                if (!process.isAlive()) {
                    log.warn("Процесс Camoufox-моста умер при запуске, см. {}", logFile);
                    return null;
                }
            }
        } catch (Exception e) {
            log.warn("Не удалось запустить Camoufox-мост: {}", e.getMessage());
        }
        return null;
    }

    private synchronized JsonNode call(JsonNode request) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                writer.write((mapper.writeValueAsString(request) + "\n").getBytes(StandardCharsets.UTF_8));
                writer.flush();
                String line = reader.readLine();
                if (line == null) throw new IllegalStateException("Мост закрыл соединение");
                return mapper.readTree(line);
            } catch (java.net.SocketTimeoutException | java.net.SocketException e) {
                // сокет молчал дольше таймаута или умер: переподключаемся и повторяем команду
                log.debug("Соединение с мостом оборвалось ({}), переподключаюсь", e.getMessage());
                closeQuietly();
                CamoufoxBridge fresh = connect(port);
                if (fresh == null) throw new IllegalStateException("Мост не отвечает: " + e.getMessage());
                this.socket = fresh.socket;
                this.reader = fresh.reader;
                this.writer = fresh.writer;
            }
        }
        throw new IllegalStateException("Мост недоступен после переподключения");
    }

    public String navigate(String url) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "navigate").put("url", url));
            return r.path("error").isMissingNode()
                    ? "Opened " + r.path("url").asText() + " — " + r.path("title").asText()
                    : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Текст страницы (body innerText) — основной «зрительный» канал для модели. */
    public String text() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "text"));
            return r.path("error").isMissingNode() ? r.path("text").asText() : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** HTML страницы — когда текста мало и нужны атрибуты. */
    public String html() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "html"));
            return r.path("error").isMissingNode() ? r.path("html").asText() : "";
        } catch (Exception e) {
            return "";
        }
    }

    public String screenshot() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "screenshot"));
            if (r.path("error").isMissingNode() && r.has("png")) {
                return r.path("png").asText();
            }
            return null;
        } catch (Exception e) {
            log.debug("Скриншот через мост не удался: {}", e.getMessage());
            return null;
        }
    }

    /** Клики по координатам экрана; scale = "px" или "0..1000". */
    public String click(int x, int y, String scale) {
        try {
            var req = mapper.createObjectNode().put("action", "click").put("x", x).put("y", y).put("scale", scale);
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? "Клик сделан." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    public String type(String text) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "type").put("text", text));
            return r.path("error").isMissingNode() ? "Введено." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Надёжный ввод в contenteditable/inputs через playwright fill: заменяет содержимое. */
    public String fill(String selector, String text) {
        try {
            var req = mapper.createObjectNode().put("action", "fill")
                    .put("selector", selector).put("text", text);
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? "Введено." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    public String key(String key) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "key").put("key", key));
            return r.path("error").isMissingNode() ? "Нажато." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Свободный путь точек: рисование и слайдеры капч. */
    public String drag(List<int[]> points) {
        try {
            var req = mapper.createObjectNode().put("action", "drag");
            var arr = req.putArray("points");
            for (int[] p : points) {
                arr.addObject().put("x", p[0]).put("y", p[1]);
            }
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? "Перетаскивание сделано." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    public String evalJs(String js) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "eval").put("js", js));
            return r.path("error").isMissingNode() ? r.path("value").asText() : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    public String closeTab() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "close"));
            return r.path("error").isMissingNode() ? "Вкладка закрыта." : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void closeQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void close() {
        closeQuietly();
    }
}
