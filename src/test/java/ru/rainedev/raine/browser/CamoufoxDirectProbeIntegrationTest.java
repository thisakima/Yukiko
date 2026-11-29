package ru.rainedev.raine.browser;

import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.vision.Vision;

/** engine=camoufox: полный BrowserTools поверх антидетект-браузера. Живой тест TikTok. */
@Tag("integration")
class CamoufoxDirectProbeIntegrationTest {
    @Test
    void probe() throws Exception {
        var b = Config.load().browser();
        // подменяю движок на camoufox — как в config.properties
        var camoufoxConfig = new Config.Browser(true, false, "camoufox", b.channel(),
                Path.of("data/browser/profile-camoufox"), b.locale(), b.timezone(),
                1280, 800, b.userAgent(), b.loginBinary(), 0, b.firefoxLibraryDir(),
                true, b.pixelCoordinates());
        var config = Config.load();
        var model = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(model, prompts,
                Path.of("data/browser/cache"), config.vision().model(), config.vision().cheapModel(),
                config.character().name()) : null;
        try (var browser = new Browser(camoufoxConfig)) {
            var tools = new BrowserTools(browser, new HumanInput(new java.util.Random(3)), vision,
                    Path.of("data/browser/bookmarks.md"), config.camera().gallery(), true, b.pixelCoordinates());
            var box = new Toolbox(); tools.tools().forEach(box::add);
            var history = new ArrayList<Message>();
            history.add(Message.user("Зайди на tiktok.com/@this_akimaa и напиши, что видишь на профиле: "
                    + "имя, число подписчиков, есть ли кнопка подписки или уже подписаны. "
                    + "Через camoufox/fingerprint проверь webdriver."));
            for (int step = 1; step <= 12; step++) {
                System.out.println("[CAMFULL] STEP " + step);
                var response = model.chat(prompts.conversation(), history, box.asJson());
                if (response.toolCalls().isEmpty()) { System.out.println("[CAMFULL] FINAL " + response.text()); return; }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls())
                    System.out.println("[CAMFULL] CALL " + call.name() + " " + call.arguments().toString().substring(0, Math.min(120, call.arguments().toString().length())));
                for (Message result : box.invoke(response.toolCalls())) {
                    history.add(result);
                    System.out.println("[CAMFULL] RESULT " + (result.content() == null ? "" : result.content().substring(0, Math.min(150, result.content().length()))));
                }
                int kept = 0;
                for (int i = history.size() - 1; i >= 0; i--)
                    if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 3)
                        history.set(i, history.get(i).withoutAttachments());
            }
        }
    }
}
