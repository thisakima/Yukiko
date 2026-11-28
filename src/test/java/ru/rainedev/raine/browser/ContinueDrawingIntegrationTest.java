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
class ContinueDrawingIntegrationTest {
    @Test
    void continuesTheAttachedSketch(@TempDir Path dir) throws Exception {
        Path gallery = Files.createDirectories(dir.resolve("gallery"));
        Path seed = gallery.resolve("yukiko-sketch.png");
        Files.copy(Path.of("/tmp/opencode/raine-canvas.png"), seed);

        var config = Config.load(); var b = config.browser();
        String drawingModel = config.vision().model();
        var drawingLlmConfig = new Config.Llm(config.llm().baseUrl(), drawingModel, config.llm().apiKey(), config.llm().temperature());
        System.out.println("[CONTINUE-DRAW] Using configured vision model for tool-using visual session: " + drawingModel);
        var browserConfig = new Config.Browser(true, b.headless(), b.engine(), b.channel(), dir, b.locale(), b.timezone(),
                b.viewportWidth(), b.viewportHeight(), b.userAgent(), b.loginBinary(), b.xvfbDisplay(),
                b.firefoxLibraryDir(), true, b.pixelCoordinates());
        var llm = new OpenAiCompatibleClient(drawingLlmConfig, config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(llm, prompts, dir.resolve("cache"),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;

        try (var browser = new Browser(browserConfig)) {
            var tools = new BrowserTools(browser, new HumanInput(new Random()), vision,
                    dir.resolve("bookmarks"), gallery, true, b.pixelCoordinates());
            var toolbox = new Toolbox(); tools.tools().forEach(toolbox::add);
            var history = new ArrayList<Message>();
            history.add(Message.user("Open https://jspaint.app/. First inspect the drawing tools and canvas. "
                    + "Load yukiko-sketch.png from the gallery so the attached rough sketch becomes the starting canvas. "
                    + "Continue that sketch rather than replacing it: decide what it could become, then add color, details and a background. "
                    + "Use the screenshots to choose tools and colors, draw with mouse drags, inspect the canvas after strokes, "
                    + "and undo if a stroke missed. Make several deliberate improvements, then inspect the finished canvas and describe it."));
            boolean finished = false;
            try {
                for (int step = 1; step <= 24; step++) {
                    System.out.println("[CONTINUE-DRAW] STEP " + step);
                    var response = llm.chat(prompts.conversation(), history, toolbox.asJson());
                    if (response.toolCalls().isEmpty()) {
                        System.out.println("[CONTINUE-DRAW] FINAL " + response.text());
                        finished = true;
                        break;
                    }
                    history.add(response.firstMessage().orElseThrow());
                    for (var call : response.toolCalls()) System.out.println("[CONTINUE-DRAW] CALL " + call.name() + " " + call.arguments());
                    for (var result : toolbox.invoke(response.toolCalls())) {
                        history.add(result);
                        System.out.println("[CONTINUE-DRAW] RESULT " + result.content());
                        if (!result.attachmentsOrEmpty().isEmpty()) {
                            System.out.println("[CONTINUE-DRAW] SCREENSHOT attached");
                        }
                    }
                    int kept = 0;
                    for (int i = history.size() - 1; i >= 0; i--)
                        if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 4)
                            history.set(i, history.get(i).withoutAttachments());
                }
            } finally {
                byte[] screenshot = browser.onPage(page -> page.screenshot());
                Files.write(Path.of("/tmp/opencode/raine-drawing-continued.png"), screenshot);
                System.out.println("[CONTINUE-DRAW] FINAL_SCREENSHOT /tmp/opencode/raine-drawing-continued.png");
            }
            org.junit.jupiter.api.Assertions.assertTrue(finished, "Модель не завершила рисунок до лимита шагов");
        }
    }
}
