package ru.rainedev.raine.browser;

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
import java.nio.file.Path;

/** Подписка на @this_akimaa через антидетект Camoufox. DM не пишем (флаг тиктока на DM с ПК). */
@Tag("integration")
@Timeout(value = 25, unit = TimeUnit.MINUTES)
class TikTokCamoufoxSubscribeTest {
    @Test
    void subscribeViaCamoufox() {
        var config = Config.load();
        var model = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(model, prompts, config.vision().cacheDir(),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        var bridge = ru.rainedev.raine.browser.CamoufoxBridge.connectOrLaunch(
                Path.of("venv_calls/bin/python"), Path.of("firefox_bridge.py"), false);
        org.junit.jupiter.api.Assertions.assertNotNull(bridge, "Camoufox-мост не поднялся");
        try {
            var browserTools = new ru.rainedev.raine.browser.BrowserTools(
                    new Browser(new Config.Browser(false, true, "firefox", "firefox",
                            Path.of("data/browser/profile-disabled"), "ru-RU", "Europe/Moscow",
                            1280, 800, "", "", 0)),
                    new HumanInput(new Random0()), vision,
                    Path.of("data/browser/bookmarks.md"), config.camera().gallery(),
                    false, false);
            var toolbox = new Toolbox();
            // инструменты camoufox из TelegramTools недоступны тут (нужен Telegram) — эмулирую тем же API моста напрямую
            // но для модели даю стандартные camoufox_* вызовы через маленькие обёртки Toolbox
            addCamoufoxTools(toolbox, bridge);
            var history = new ArrayList<Message>();
            history.add(Message.user("""
                    Зайди на tiktok.com/@this_akimaa через camoufox_open. Найди кнопку подписки
                    («Подписаться» / Follow) и нажми её через camoufox_click — координаты бери из текста
                    страницы или camoufox_eval (позиции элементов). Если уже подписана («Вы подписаны») —
                    просто подтверди.

                    ЕСЛИ ПОЯВИТСЯ ПРОВЕРКА (слайдер «Drag the slider to fit the puzzle»):
                    это пазл — кусок картинки смещён, его надо вдвинуть горизонтальным движением слайдера.
                    1. camoufox_eval чтобы узнать точные координаты ручки слайдера и картинки:
                       document.querySelector('[class*=captcha] .TUXButton--default')?.getBoundingClientRect()
                    2. camoufox_drag с точками: от ручки, через промежуточные, с корректировкой —
                       кнопка остаётся зажатой весь путь. НЕ отпускай рано.
                    3. Если капча обновилась с новой картинкой — заново оцени смещение и повтори.
                    НЕ закрывай окно проверки. После решения продолжи подписку.

                    В конце напиши: подписалась ли, была ли проверка, прошла ли ты её."""));
            boolean sawCaptcha = false;
            boolean captchaPassed = false;
            for (int step = 1; step <= 35; step++) {
                System.out.println("[CAMSUB] STEP " + step);
                var response = model.chat(prompts.conversation(), history, toolbox.asJson());
                if (response.toolCalls().isEmpty()) {
                    System.out.println("[CAMSUB] FINAL " + response.text());
                    return;
                }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls())
                    System.out.println("[CAMSUB] CALL " + call.name() + " " + call.arguments().toString().substring(0, Math.min(120, call.arguments().toString().length())));
                var results = toolbox.invoke(response.toolCalls());
                for (var result : results) {
                    history.add(result);
                    String text = result.content() == null ? "" : result.content();
                    System.out.println("[CAMSUB] RESULT " + text.substring(0, Math.min(180, text.length())).replace('\n', ' '));
                    String low = text.toLowerCase();
                    if (low.contains("drag the slider") || low.contains("captcha") || low.contains("пазл")) sawCaptcha = true;
                    if (sawCaptcha && (low.contains("встал") || low.contains("выровнял") || low.contains("решена")
                            || low.contains("капча пропала") || low.contains("пазл закрылся") || low.contains("captcha gone"))) captchaPassed = true;
                }
                int kept = 0;
                for (int i = history.size() - 1; i >= 0; i--)
                    if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 3)
                        history.set(i, history.get(i).withoutAttachments());
                // старые огромные результаты тоже сжимаем: контекст не должен распухнуть
                for (int i = history.size() - 1; i >= 0; i--) {
                    String c = history.get(i).content() == null ? "" : history.get(i).content();
                    if (c.length() > 2500) {
                        history.set(i, Message.toolResult(history.get(i).toolCallId(), c.substring(0, 2000) + "…(сокращено)"));
                    }
                }
            }
            System.out.println("[CAMSUB] LIMIT: sawCaptcha=" + sawCaptcha + " captchaPassed=" + captchaPassed);
        } finally {
            bridge.close();
        }
    }

    private static class Random0 extends java.util.Random {}

    private void addCamoufoxTools(Toolbox toolbox, ru.rainedev.raine.browser.CamoufoxBridge bridge) {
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
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_eval")
                .describedAs("Run JS in the stealth browser page, get result. Use for element positions: "
                        + "document.querySelector('selector')?.getBoundingClientRect()")
                .requiredString("js", "JS expression")
                .build(args -> bridge.evalJs(args.path("js").asText())));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_drag")
                .describedAs("Hold-and-drag through points in the stealth browser (pixels). Button stays pressed "
                        + "for the whole path. Points as x,y pairs separated by ';', e.g. \"498,523; 560,523; 540,523\"")
                .requiredString("points", "Path points")
                .build(args -> {
                    String raw = args.path("points").asText("");
                    var pts = new java.util.ArrayList<int[]>();
                    for (String pair : raw.split(";")) {
                        String[] xy = pair.strip().split("[,\\\\s]+");
                        if (xy.length >= 2) pts.add(new int[]{Integer.parseInt(xy[0].strip()), Integer.parseInt(xy[1].strip())});
                    }
                    return bridge.drag(java.util.Arrays.asList(pts.toArray(new int[0][])));
                }));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_type")
                .describedAs("Type text where the focus is.")
                .requiredString("text", "Text")
                .build(args -> bridge.type(args.path("text").asText())));
        toolbox.add(ru.rainedev.raine.core.Tool.named("camoufox_key")
                .describedAs("Press a key, e.g. Enter.")
                .requiredString("key", "Key")
                .build(args -> bridge.key(args.path("key").asText())));
    }
}
