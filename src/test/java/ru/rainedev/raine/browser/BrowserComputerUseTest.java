package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.Route;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.LifeLoop;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Сам принцип «увидела → подействовала → снова увидела», но целиком и в живом
 * цикле: модель получает снимок экрана изображением, выбирает координаты, и
 * каждый её шаг возвращается ей новым снимком. Никаких селекторов и готовых
 * сценариев — только экран и мышь.
 */
@EnabledIfEnvironmentVariable(named = "RAINE_TEST_BROWSER", matches = "1")
class BrowserComputerUseTest {
    private static final String ORIGIN = "https://browser-test.invalid";

    /** Модель, которая «смотрит» на снимок: координаты берёт с экрана, как зрение. */
    private static class Eyes implements LlmClient {
        final AtomicInteger steps = new AtomicInteger();
        final CountDownLatch done = new CountDownLatch(1);
        volatile String failure;
        JsonNode schema;

        @Override
        public ChatResponse chat(String system, List<Message> history, JsonNode schema) {
            this.schema = schema;
            try {
                return step(history, steps.incrementAndGet());
            } catch (AssertionError | RuntimeException e) {
                failure = e.toString();
                done.countDown();
                throw e;
            }
        }

        private ChatResponse step(List<Message> history, int step) {
            long screens = history.stream().mapToLong(m -> m.attachmentsOrEmpty().size()).sum();
            List<String> text = history.stream().filter(m -> m.role() == Message.Role.TOOL)
                    .map(Message::content).toList();
            return switch (step) {
                case 1 -> {
                    assertEquals(0, screens);
                    assertTrue(schema.toString().contains("browser_click") && schema.toString().contains("browser_type"));
                    yield act(step, "browser_open", "{\"url\":\"" + ORIGIN + "/loop\"}");
                }
                case 2 -> {
                    assertEquals(1, screens, "после перехода она видит экран картинкой");
                    assertTrue(text.getLast().contains("Открыть"), text.getLast());
                    yield act(step, "browser_click", at(200, 130));
                }
                case 3 -> {
                    assertEquals(2, screens);
                    assertTrue(text.getLast().contains("Clicked " + spot(200, 130)), text.getLast());
                    assertTrue(text.getLast().contains("Вопрос"), "поле появилось на экране: " + text.getLast());
                    yield act(step, "browser_click", at(300, 220));
                }
                case 4 -> {
                    yield act(step, "browser_type", "{\"text\":\"погода завтра\"}");
                }
                case 5 -> {
                    assertTrue(text.getLast().startsWith("Typed."), text.getLast());
                    yield act(step, "browser_click", at(570, 220));
                }
                // дальше — ещё снимки, чтобы старые начали уходить из контекста
                case 6 -> act(step, "browser_screenshot", "{}");
                case 7 -> {
                    assertTrue(text.getLast().contains("Найдено: погода завтра"), "клик по кнопке сработал: " + text.getLast());
                    yield act(step, "browser_scroll", "{\"to\":\"top\"}");
                }
                case 8 -> act(step, "browser_screenshot", "{}");
                case 9 -> {
                    assertTrue(text.getLast().contains("Найдено: погода завтра"), text.getLast());
                    long kept = history.stream().filter(m -> !m.attachmentsOrEmpty().isEmpty()).count();
                    assertEquals(4, kept, "в контексте остаются только последние снимки");
                    assertEquals(4, screens);
                    for (Message message : history) {
                        for (Message.Attachment shot : message.attachmentsOrEmpty()) {
                            assertEquals(0xFF, shot.data()[0] & 0xFF, "JPEG");
                            assertEquals(0xD8, shot.data()[1] & 0xFF, "JPEG");
                        }
                    }
                    done.countDown();
                    yield act(step, "wait", "{\"minutes\":60}");
                }
                default -> act(step, "wait", "{\"minutes\":60}");
            };
        }

        private ChatResponse act(int step, String name, String arguments) {
            var call = new ToolCall("step_" + step, "function", new ToolCall.Function(name, arguments));
            var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
            return new ChatResponse("test", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
        }

        /** Точка фикстуры в пикселях — как её назовёт модель: в шкале 0..1000 по экрану 1280x800. */
        private static String at(int px, int py) {
            return "{\"x\":" + scaledX(px) + ",\"y\":" + scaledY(py) + "}";
        }

        private static String spot(int px, int py) {
            return "(" + scaledX(px) + ", " + scaledY(py) + ")";
        }

        private static int scaledX(double px) {
            return (int) Math.floor(px / 1280 * 1000 + 0.5);
        }

        private static int scaledY(double px) {
            return (int) Math.floor(px / 800 * 1000 + 0.5);
        }

        @Override public String modelName() { return "test"; }
        @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
    }

    @Test
    void sheSeesTheScreenActsByCoordinatesAndSeesTheResult(@TempDir Path dir) throws Exception {
        var config = new Config.Browser(true, true, "firefox", "firefox", dir, "ru-RU",
                "Europe/Moscow", 1280, 800, "", "", 0);
        var model = new Eyes();
        try (var browser = new Browser(config)) {
            var tools = new BrowserTools(browser, new HumanInput(new Random(1)), null,
                    dir.resolve("bookmarks.md"), dir.resolve("gallery"), true);
            browser.onContext(context -> {
                context.route(ORIGIN + "/loop", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html; charset=utf-8").setBody("""
                                <title>Loop fixture</title>
                                <button id="open" style="position:absolute;left:100px;top:100px;width:200px;height:60px"
                                        onclick="document.querySelector('#box').hidden = false">Открыть</button>
                                <div id="box" hidden>
                                  <input id="q" style="position:absolute;left:100px;top:200px;width:400px;height:40px" placeholder="Вопрос">
                                  <button id="go" style="position:absolute;left:520px;top:200px;width:100px;height:40px"
                                          onclick="document.querySelector('#out').textContent = 'Найдено: ' + document.querySelector('#q').value">Найти</button>
                                </div>
                                <p id="out"></p>
                                """)));
                return null;
            });
            var loop = new LifeLoop(model, () -> "system", 100_000, null, null, null, null, null, () -> {
                var box = new Toolbox();
                tools.tools().forEach(box::add);
                return box;
            });
            try {
                loop.start();
                assertTrue(model.done.await(90, TimeUnit.SECONDS),
                        "цикл не дошёл до конца. Шаг " + model.steps.get() + (model.failure == null ? "" : ": " + model.failure));
                assertNull(model.failure, model.failure);
                assertEquals(9, model.steps.get());
            } finally {
                loop.stop();
                assertTrue(loop.awaitStopped(java.time.Duration.ofSeconds(3)));
            }
        }
    }
}
