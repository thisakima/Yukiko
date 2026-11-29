package ru.rainedev.raine.browser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.vision.Vision;

/** Живой сценарий: профиль → закреплённое видео → лайк → комментарий (через Camoufox). */
@Tag("integration")
@Timeout(value = 25, unit = TimeUnit.MINUTES)
class TikTokCamoufoxEngageTest {
    @Test
    void likeAndCommentPinned() {
        var config = Config.load();
        var model = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(model, prompts, config.vision().cacheDir(),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        var bridge = ru.rainedev.raine.browser.CamoufoxBridge.connectOrLaunch(
                Path.of("venv_calls/bin/python"), Path.of("firefox_bridge.py"), false);
        org.junit.jupiter.api.Assertions.assertNotNull(bridge, "Camoufox-мост не поднялся");
        try {
            var toolbox = new Toolbox();
            addTools(toolbox, bridge);
            var history = new ArrayList<Message>();
            history.add(Message.user("""
                    Твоя задача в TikTok (антидетект-браузер уже открыт, сайт загружен через camoufox_open):

                    1. Зайди на профиль @this_akimaa: camoufox_open url="https://www.tiktok.com/@this_akimaa"
                    2. Найди ЗАКРЕПЛЁННОЕ видео (закреп, помечен иконкой булавки 📌 и обычно стоит первым в сетке).
                       Через camoufox_eval найди его: document.querySelectorAll('[data-e2e="pinned-item"], [class*="pinned"]')
                       или просто первый элемент в сетке видео.
                    3. Кликни на него (camoufox_click по его координатам из getBoundingClientRect).
                    4. Дождись открытия плеера, посчитай лайк-кнопку: camoufox_eval по
                       document.querySelectorAll('[data-e2e="like-button"], [data-e2e="like-count"]') — возьми её
                       координаты через getBoundingClientRect.
                    5. Кликни лайк (camoufox_click). Проверь через camoufox_eval, что кнопка стала активной
                       (aria-pressed=true или класс изменился).
                    6. Открой поле комментария (кнопка comment / клик по ней), введи короткий комментарий
                       СВОИМ стилем (camoufox_click по полю, camoufox_type текст, camoufox_key Enter).
                       Комментарий должен быть про само видео — коротко, по-человечески, строчными.
                    7. Проверь через camoufox_read или eval, что комментарий появился.

                    В конце отчёт: лайк поставлен? комментарий отправлен? была ли капча (и прошла ли)?"""));
            for (int step = 1; step <= 40; step++) {
                System.out.println("[ENGAGE] STEP " + step);
                var response = model.chat(prompts.conversation(), history, toolbox.asJson());
                if (response.toolCalls().isEmpty()) {
                    System.out.println("[ENGAGE] FINAL " + response.text());
                    return;
                }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls())
                    System.out.println("[ENGAGE] CALL " + call.name() + " " + call.arguments().toString().substring(0, Math.min(140, call.arguments().toString().length())));
                var results = toolbox.invoke(response.toolCalls());
                for (var result : results) {
                    history.add(result);
                    String text = result.content() == null ? "" : result.content();
                    System.out.println("[ENGAGE] RESULT " + text.substring(0, Math.min(180, text.length())).replace('\n', ' '));
                    // прикреплённые картинки тоже идут в историю как контекст
                }
                int kept = 0;
                for (int i = history.size() - 1; i >= 0; i--)
                    if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 3)
                        history.set(i, history.get(i).withoutAttachments());
                for (int i = history.size() - 1; i >= 0; i--) {
                    String c = history.get(i).content() == null ? "" : history.get(i).content();
                    if (c.length() > 2500)
                        history.set(i, Message.toolResult(history.get(i).toolCallId(), c.substring(0, 2000) + "…"));
                }
            }
            System.out.println("[ENGAGE] LIMIT: 40 шагов исчерпано");
        } finally {
            bridge.close();
        }
    }

    private void addTools(Toolbox toolbox, ru.rainedev.raine.browser.CamoufoxBridge bridge) {
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_open")
                .describedAs("Open a page in the stealth browser. Comes back with page text.")
                .requiredString("url", "Page address")
                .build(args -> bridge.navigate(args.path("url").asText())));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_read")
                .describedAs("Read the current page text.")
                .build(args -> bridge.text()));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_click")
                .describedAs("Click at x,y in the stealth browser window (1280x800, pixels).")
                .requiredInteger("x", "X")
                .requiredInteger("y", "Y")
                .build(args -> bridge.click(args.path("x").asInt(), args.path("y").asInt(), "px")));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_type")
                .describedAs("Type text where the focus is.")
                .requiredString("text", "Text")
                .build(args -> bridge.type(args.path("text").asText())));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_key")
                .describedAs("Press a key, e.g. Enter.")
                .requiredString("key", "Key")
                .build(args -> bridge.key(args.path("key").asText())));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_scroll")
                .describedAs("Scroll the page, positive dy down.")
                .requiredInteger("dy", "Pixels")
                .build(args -> bridge.evalJs("window.scrollBy(0, " + args.path("dy").asInt() + "); window.scrollY")));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_eval")
                .describedAs("Run JS in the stealth browser page and get result — element positions, states, texts. "
                        + "For elements: document.querySelector('sel')?.getBoundingClientRect() and ?.innerText")
                .requiredString("js", "JS expression")
                .build(args -> bridge.evalJs(args.path("js").asText())));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_drag")
                .describedAs("Hold-and-drag through points (pixels), for captchas. Points as x,y pairs ';'-separated.")
                .requiredString("points", "Path points")
                .build(args -> {
                    String raw = args.path("points").asText("");
                    var pts = new java.util.ArrayList<int[]>();
                    for (String pair : raw.split(";")) {
                        String[] xy = pair.strip().split("[,\\s]+");
                        if (xy.length >= 2) pts.add(new int[]{Integer.parseInt(xy[0].strip()), Integer.parseInt(xy[1].strip())});
                    }
                    return bridge.drag(java.util.Arrays.asList(pts.toArray(new int[0][])));
                }));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_screenshot")
                .describedAs("Screenshot of the stealth browser — приходит картинкой.")
                .build(args -> {
                    String b64 = bridge.screenshot();
                    if (b64 == null || b64.isEmpty()) return "Скриншот не удался.";
                    byte[] png = java.util.Base64.getDecoder().decode(b64);
                    ru.rainedev.raine.core.ToolAttachments.image(png, "image/png", "Экран антидетект-браузера (1280x800, пиксели)");
                    return "Вот экран.";
                }));
    }
}
