package ru.rainedev.raine.browser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.vision.Vision;

@Tag("integration")
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class LiveDrawingProbeIntegrationTest {
    @Test
    void drawsWhateverSheWants(@TempDir Path dir) throws Exception {
        var config = Config.load(); var b = config.browser();
        var isolated = new Config.Browser(true, b.headless(), b.engine(), b.channel(), dir, b.locale(), b.timezone(),
                b.viewportWidth(), b.viewportHeight(), b.userAgent(), b.loginBinary(), b.xvfbDisplay(),
                b.firefoxLibraryDir(), true, b.pixelCoordinates());
        var llm = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(llm, prompts, dir.resolve("cache"),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        try (var browser = new Browser(isolated)) {
            var tools = new BrowserTools(browser, new HumanInput(new Random()), vision, dir.resolve("bookmarks"), dir, true, b.pixelCoordinates());
            var toolbox = new Toolbox(); tools.tools().forEach(toolbox::add);
            var history = new ArrayList<Message>();
            history.add(Message.user("Открой https://jspaint.app/ и нарисуй на холсте то, что тебе самой хочется. "
                    + "Выбирай инструменты и цвета сама, рисуй мышью через браузерные действия. "
                    + "Закончив, посмотри на результат и расскажи, что получилось."));
            boolean opened = false;
            try {
                for (int step = 1; step <= 18; step++) {
                    System.out.println("[DRAW] STEP " + step);
                    var response = llm.chat(prompts.conversation(), history, toolbox.asJson());
                    if (response.toolCalls().isEmpty()) { System.out.println("[DRAW] FINAL " + response.text()); break; }
                    history.add(response.firstMessage().orElseThrow());
                    for (var call : response.toolCalls()) System.out.println("[DRAW] CALL " + call.name() + " " + call.arguments());
                    for (var result : toolbox.invoke(response.toolCalls())) {
                        history.add(result);
                        System.out.println("[DRAW] RESULT " + result.content());
                        if (!opened && result.content() != null && result.content().contains("jspaint.app")) {
                            opened = true;
                            var images = result.attachmentsOrEmpty();
                            if (!images.isEmpty()) Files.write(Path.of("/tmp/opencode/raine-drawing-before.jpg"), images.getLast().data());
                        }
                    }
                    int kept = 0;
                    for (int i = history.size() - 1; i >= 0; i--)
                        if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 4)
                            history.set(i, history.get(i).withoutAttachments());
                }
            } finally {
                if (opened) {
                    byte[] shot = browser.onPage(page -> page.screenshot());
                    Files.write(Path.of("/tmp/opencode/raine-drawing-after.png"), shot);
                    System.out.println("[DRAW] Final screenshot: /tmp/opencode/raine-drawing-after.png");
                }
            }
        }
    }
}
