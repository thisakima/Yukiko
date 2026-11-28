package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.WaitUntilState;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Настоящая модель и настоящий браузер, но без Telegram и без её профиля:
 * проверяет главное допущение Computer Use — что провайдер принимает снимок
 * экрана после результатов инструментов и что модель по снимку попадает в
 * кнопку, которой нет в тексте страницы. Ходит в настоящий эндпоинт и тратит
 * токены, поэтому по умолчанию исключён. Запуск: ./gradlew integrationTest
 */
@Tag("integration")
class BrowserVisionIntegrationTest {

    private static final String ORIGIN = "https://browser-test.invalid";

    @Test
    void mainModelReadsTheScreenshotAndAimsAtTheButton(@TempDir Path dir) throws Exception {
        Config config = Config.load();
        // надписи нарисованы на канвасе: в тексте страницы их нет, только в снимке
        String[] codes = {"K7F2", "Q9XJ", "B3WR"};
        int[][] boxes = {{80, 90}, {540, 330}, {980, 620}};
        String wanted = codes[new Random().nextInt(codes.length)];
        StringBuilder script = new StringBuilder();
        for (int i = 0; i < codes.length; i++) {
            script.append("draw(%d, %d, '%s'); ".formatted(boxes[i][0], boxes[i][1], codes[i]));
        }
        String page = """
                <title>Vision fixture</title>
                <body style="margin:0"><canvas id="c" width="1280" height="800"></canvas>
                <script>
                  const ctx = document.querySelector('#c').getContext('2d');
                  ctx.font = '28px sans-serif';
                  function draw(x, y, code) {
                    ctx.fillStyle = '#2b2b2b'; ctx.fillRect(x, y, 220, 90);
                    ctx.fillStyle = '#ffffff'; ctx.fillText(code, x + 60, y + 55);
                  }
                  %s
                  window.hit = '';
                  document.querySelector('#c').addEventListener('click', event => {
                    for (let i = 0; i < boxes.length; i++) {
                      const [x, y] = boxes[i];
                      if (event.clientX >= x && event.clientX <= x + 220 && event.clientY >= y && event.clientY <= y + 90) window.hit = 'button' + i;
                    }
                  });
                  const boxes = %s;
                </script></body>
                """.formatted(script, java.util.Arrays.deepToString(boxes));

        var browserConfig = new Config.Browser(true, true, "firefox", "firefox", dir, "ru-RU",
                "Europe/Moscow", 1280, 800, "", "", 0);
        try (var browser = new Browser(browserConfig)) {
            browser.onContext(context -> {
                context.route(ORIGIN + "/vision", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html; charset=utf-8").setBody(page)));
                return null;
            });
            var tools = new BrowserTools(browser, new HumanInput(new Random(1)), null,
                    dir.resolve("bookmarks.md"), dir.resolve("gallery"), true);
            var box = new Toolbox(tools.open(), tools.click());

            ToolCall open = toolCall("open1", "browser_open", "{\"url\":\"" + ORIGIN + "/vision\"}");
            Message opened = box.invoke(List.of(open)).getFirst();
            assertEquals(1, opened.attachmentsOrEmpty().size(), "снимок должен быть приложен к результату");

            LlmClient llm = new OpenAiCompatibleClient(config.llm(), config.embedding());
            List<Message> history = new ArrayList<>(List.of(
                    Message.user("На экране три кнопки с кодами. Нажми на ту, где код " + wanted + "."),
                    assistant(open),
                    opened));
            ChatResponse response = llm.chat("""
                    Ты работаешь в браузере как человек за компьютером: смотри на снимок экрана, который приходит \
                    после результатов инструментов, и действуй по координатам — x и y в шкале от 0 до 1000 по ширине \
                    и по высоте снимка. Отвечай только вызовом инструмента.""", history, box.asJson());

            assertEquals(1, response.toolCalls().size(), response.toolCalls().toString());
            ToolCall call = response.toolCalls().getFirst();
            assertEquals("browser_click", call.name(), call.toString());
            var point = new com.fasterxml.jackson.databind.ObjectMapper().readTree(call.arguments());
            int x = (int) Math.floor(point.path("x").asInt() / 1000.0 * 1280 + 0.5);
            int y = (int) Math.floor(point.path("y").asInt() / 1000.0 * 800 + 0.5);
            int index = List.of(codes).indexOf(wanted);
            System.out.printf("[vision] цель %s: центр (%d, %d), кликнула (%d, %d), промах %d px%n", wanted,
                    boxes[index][0] + 110, boxes[index][1] + 45, x, y,
                    Math.max(Math.abs(x - boxes[index][0] - 110), Math.abs(y - boxes[index][1] - 45)));

            box.invoke(List.of(call));
            String hit = browser.onPage(p -> (String) p.evaluate("window.hit"));
            assertEquals("button" + List.of(codes).indexOf(wanted), hit,
                    "модель должна попасть в кнопку " + wanted + ", а кликнула (" + x + ", " + y + ")");
        }
    }

    private static ToolCall toolCall(String id, String name, String arguments) {
        return new ToolCall(id, "function", new ToolCall.Function(name, arguments));
    }

    private static Message assistant(ToolCall call) {
        return new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
    }
}
