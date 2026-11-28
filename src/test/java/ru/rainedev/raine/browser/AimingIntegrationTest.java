package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Насколько точно главная модель берёт координаты с снимка экрана, и какая
 * просьба попадает чаще. Основа Computer Use — «увидела точку, нажала в неё»:
 * если модель промахивается, все остальное не имеет смысла. Картинка рисуется
 * здесь же, без браузера: тёмные кнопки с кодами, текста в DOM нет — узнать,
 * где кнопка, можно только по изображению.
 * <p>
 * Ходит в настоящий эндпоинт и тратит токены. Запуск: ./gradlew integrationTest --tests '*Aiming*'
 */
@Tag("integration")
@Timeout(value = 45, unit = TimeUnit.MINUTES)
class AimingIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int WIDTH = 1280;
    private static final int HEIGHT = 800;
    private static final int BUTTON_WIDTH = 220;
    private static final int BUTTON_HEIGHT = 90;

    private static final String SYSTEM = """
            You are working in your own browser like a person at a computer. You get a screenshot of the screen. \
            Look at it and click where you are asked to. Answer with one tool call only.""";

    /** Один способ попросить координаты. */
    private record Variant(String name, String ask, String caption, String hint, boolean normalized, boolean grid) {}

    private static final List<Variant> VARIANTS = List.of(
            new Variant("pixels-plain",
                    "На экране три кнопки с кодами. Нажми на ту, где код %s.", null, "", false, false),
            new Variant("pixels-sized",
                    "На экране три кнопки с кодами. Нажми на ту, где код %s.",
                    "the whole screen, 1280x800 px. Click coordinates are counted in its pixels from (0,0) at the top-left.",
                    "", false, false),
            new Variant("pixels-fractions",
                    "На экране три кнопки с кодами. Нажми на ту, где код %s.",
                    "the whole screen, 1280x800 px. Click coordinates are counted in its pixels from (0,0) at the top-left.",
                    " To take x,y, first estimate what fraction of the picture's width and what fraction of its height "
                            + "the centre of the target lies at, then multiply the first by 1280 and the second by 800.",
                    false, false),
            new Variant("normalized-1000",
                    "На экране три кнопки с кодами. Нажми на ту, где код %s. Координаты x и y пиши в шкале от 0 до 1000: "
                            + "доля расстояния по ширине и по высоте всего снимка, умноженная на 1000.",
                    "the whole screen. x and y are on a 0..1000 scale across its width and height.",
                    "", true, false),
            new Variant("pixels-grid",
                    "На экране три кнопки с кодами. Нажми на ту, где код %s.",
                    "the whole screen, 1280x800 px. Click coordinates are counted in its pixels from (0,0) at the top-left. "
                            + "A faint grid labelled every 100 px is drawn over the picture to help you aim; it is not part of the page.",
                    "", false, true));

    private record Target(String code, int x, int y) {}

    private record Trial(double error, boolean hit, int clickedX, int clickedY) {}

    @Test
    void measuresHowWellTheModelAims() throws Exception {
        Config config = Config.load();
        LlmClient llm = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var tools = new Toolbox(Tool.named("browser_click")
                .describedAs("Click at x,y on the screenshot.")
                .requiredInteger("x", "X")
                .requiredInteger("y", "Y")
                .build(args -> "clicked")).asJson();
        Random random = new Random(20261127L);
        Map<String, List<Trial>> results = new LinkedHashMap<>();
        VARIANTS.forEach(variant -> results.put(variant.name(), new ArrayList<>()));
        int trials = Integer.parseInt(System.getProperty("raine.aiming.trials", "8"));

        for (int round = 0; round < trials; round++) {
            List<Target> targets = new ArrayList<>();
            String[] codes = {"K7F2", "Q9XJ", "B3WR"};
            for (String code : codes) {
                int x;
                int y;
                boolean free;
                do {
                    x = 20 + random.nextInt(WIDTH - BUTTON_WIDTH - 40);
                    y = 20 + random.nextInt(HEIGHT - BUTTON_HEIGHT - 40);
                    free = true;
                    for (Target other : targets) {
                        if (Math.abs(other.x() - x) < BUTTON_WIDTH + 60 && Math.abs(other.y() - y) < BUTTON_HEIGHT + 60) {
                            free = false;
                        }
                    }
                } while (!free);
                targets.add(new Target(code, x, y));
            }
            Target wanted = targets.get(random.nextInt(targets.size()));
            byte[] plain = picture(targets);

            for (Variant variant : VARIANTS) {
                Message.Attachment image = new Message.Attachment("image/jpeg", variant.grid() ? grid(plain) : plain,
                        variant.caption());
                List<Message> history = List.of(
                        Message.user(variant.ask().formatted(wanted.code())),
                        Message.user("").withAttachments(List.of(image)));
                ChatResponse response = llm.chat(SYSTEM + variant.hint(), history, tools);
                List<ToolCall> calls = response.toolCalls();
                assertTrue(!calls.isEmpty(), variant.name() + ": модель должна ответить вызовом browser_click, а ответила: "
                        + response.text());
                JsonNode point = JSON.readTree(calls.getFirst().arguments());
                int x = point.path("x").asInt();
                int y = point.path("y").asInt();
                if (variant.normalized()) {
                    x = (int) Math.round(x / 1000.0 * WIDTH);
                    y = (int) Math.round(y / 1000.0 * HEIGHT);
                }
                int centerX = wanted.x() + BUTTON_WIDTH / 2;
                int centerY = wanted.y() + BUTTON_HEIGHT / 2;
                int error = Math.max(Math.abs(x - centerX), Math.abs(y - centerY));
                boolean hit = x >= wanted.x() && x <= wanted.x() + BUTTON_WIDTH && y >= wanted.y() && y <= wanted.y() + BUTTON_HEIGHT;
                results.get(variant.name()).add(new Trial(error, hit, x, y));
                System.out.printf("[aim] %-17s цель %s центр (%4d,%3d) клик (%4d,%3d) промах %3d px %s%n",
                        variant.name(), wanted.code(), centerX, centerY, x, y, error, hit ? "" : "  <-- мимо");
            }
        }

        System.out.println("[aim] ───────── итог, " + trials + " попыток на вариант ─────────");
        for (var entry : results.entrySet()) {
            List<Trial> trialsOfVariant = entry.getValue();
            long hits = trialsOfVariant.stream().filter(Trial::hit).count();
            double mean = trialsOfVariant.stream().mapToInt(t -> (int) t.error()).average().orElse(0);
            int worst = trialsOfVariant.stream().mapToInt(t -> (int) t.error()).max().orElse(0);
            System.out.printf("[aim] %-17s попаданий %d из %d, средний промах %.0f px, худший %d px%n",
                    entry.getKey(), hits, trialsOfVariant.size(), mean, worst);
        }
        // рабочий способ — шкала 0..1000: он и должен попадать, иначе браузер в неё не попадёт тоже
        List<Trial> production = results.get("normalized-1000");
        long hits = production.stream().filter(Trial::hit).count();
        assertTrue(hits * 4 >= production.size() * 3, "шкала 0..1000 должна попадать минимум в трёх попытках из четырёх: "
                + hits + " из " + production.size() + ". Если это не так — у модели другая родная шкала; сравните варианты выше "
                + "и включите подходящую (browser_pixel_coordinates=true для пикселей).");
    }

    /** Тёмные кнопки с кодами на тёмном фоне: где какая — видно только на картинке. */
    static byte[] picture(List<Target> targets) throws Exception {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(new Color(0x111111));
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 28));
        for (Target target : targets) {
            graphics.setColor(new Color(0x2b2b2b));
            graphics.fillRect(target.x(), target.y(), BUTTON_WIDTH, BUTTON_HEIGHT);
            graphics.setColor(Color.WHITE);
            graphics.drawString(target.code(), target.x() + 60, target.y() + 55);
        }
        graphics.dispose();
        return BrowserTools.jpeg(image, 0.9f);
    }

    /** Та самая сетка с подписями через 100 px. */
    static byte[] grid(byte[] picture) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(picture));
        BufferedImage canvas = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
        var graphics = canvas.createGraphics();
        graphics.drawImage(image, 0, 0, null);
        var dark = new Color(0, 0, 0, 70);
        var light = new Color(255, 255, 255, 70);
        for (int x = 100; x < canvas.getWidth(); x += 100) {
            graphics.setColor(dark);
            graphics.fillRect(x, 0, 1, canvas.getHeight());
            graphics.setColor(light);
            graphics.fillRect(x + 1, 0, 1, canvas.getHeight());
        }
        for (int y = 100; y < canvas.getHeight(); y += 100) {
            graphics.setColor(dark);
            graphics.fillRect(0, y, canvas.getWidth(), 1);
            graphics.setColor(light);
            graphics.fillRect(0, y + 1, canvas.getWidth(), 1);
        }
        graphics.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
        var metrics = graphics.getFontMetrics();
        for (int x = 100; x < canvas.getWidth(); x += 100) {
            String label = String.valueOf(x);
            int textWidth = metrics.stringWidth(label);
            graphics.setColor(new Color(0, 0, 0, 160));
            graphics.fillRect(x - textWidth / 2 - 3, 2, textWidth + 6, 15);
            graphics.setColor(Color.WHITE);
            graphics.drawString(label, x - textWidth / 2, 14);
        }
        for (int y = 100; y < canvas.getHeight(); y += 100) {
            String label = String.valueOf(y);
            graphics.setColor(new Color(0, 0, 0, 160));
            graphics.fillRect(2, y - 7, metrics.stringWidth(label) + 6, 15);
            graphics.setColor(Color.WHITE);
            graphics.drawString(label, 5, y + 4);
        }
        graphics.dispose();
        graphics.dispose();
        return BrowserTools.jpeg(canvas, 0.85f);
    }
}
