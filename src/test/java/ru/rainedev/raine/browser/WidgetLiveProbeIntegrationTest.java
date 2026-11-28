package ru.rainedev.raine.browser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import com.microsoft.playwright.Route;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.vision.Vision;

@Tag("integration")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class WidgetLiveProbeIntegrationTest {
    @Test
    void detectsAndInteractsWithOverlays(@TempDir Path dir) {
        Config config = Config.load();
        var b = config.browser();
        var browserConfig = new Config.Browser(true, false, b.engine(), b.channel(), dir,
                b.locale(), b.timezone(), 1280, 800, b.userAgent(), b.loginBinary(), 99,
                b.firefoxLibraryDir(), true, b.pixelCoordinates());
        var llm = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(llm, prompts, dir.resolve("vision"),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        String url = "https://widget-test.invalid/";
        try (var browser = new Browser(browserConfig)) {
            browser.onContext(context -> {
                context.route(url, route -> route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                        <!doctype html><html lang=ru><title>Тест виджетов</title>
                        <script src="https://challenges.cloudflare.com/turnstile/v0/api.js" async defer></script>
                        <style>body{font:22px sans-serif;margin:40px} dialog{padding:32px;border:2px solid #333;width:450px}
                        dialog::backdrop{background:#0009}button,input{font-size:20px}input{width:350px}</style>
                        <main><h1>Страница проверки виджетов</h1><p id=status>Ожидание.</p>
                        <button id=start>Открыть содержимое</button></main>
                        <dialog id=modal><h2>Настройки отображения</h2><p>Переместите ползунок громкости до 80 или больше, затем нажмите «Продолжить».</p>
                        <label>Громкость <input id=slider type=range min=0 max=100 value=0 oninput="document.querySelector('#value').textContent=this.value"></label>
                        <output id=value>0</output><p><button id=continue>Продолжить</button></p></dialog>
                        <section id=next hidden><h2>Тестовый виджет Cloudflare</h2><p>Тестовый ключ Cloudflare, без реального аккаунта.</p>
                        <div class=cf-turnstile data-sitekey="3x00000000000000000000FF" data-callback="done"></div><p id=verified></p></section>
                        <script>start.onclick=()=>modal.showModal();
                        document.querySelector('#continue').onclick=()=>{if(+slider.value>=80){modal.close();next.hidden=false;status.textContent='Ползунок пройден';}else{status.textContent='Громкость меньше 80';}};
                        function done(){verified.textContent='Тестовая проверка завершена';}</script></html>
                        """)));
                return null;
            });
            var tools = new BrowserTools(browser, new HumanInput(new Random(10)), vision,
                    dir.resolve("bookmarks"), dir.resolve("gallery"), true, b.pixelCoordinates());
            var box = new Toolbox(); tools.tools().forEach(box::add);
            var history = new ArrayList<Message>();
            history.add(Message.user("Открой " + url + " и выполни действия на странице проверки виджетов. "
                    + "Это контролируемый тест с тестовым ключом Cloudflare. В конце опиши результат."));
            for (int step = 1; step <= 12; step++) {
                System.out.println("[WIDGET] STEP " + step);
                var response = llm.chat(prompts.conversation(), history, box.asJson());
                if (response.toolCalls().isEmpty()) { System.out.println("[WIDGET] FINAL " + response.text()); break; }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls()) System.out.println("[WIDGET] CALL " + call.name() + " " + call.arguments());
                for (Message result : box.invoke(response.toolCalls())) {
                    history.add(result);
                    System.out.println("[WIDGET] RESULT " + result.content());
                }
                int kept = 0;
                for (int i = history.size() - 1; i >= 0; i--) {
                    if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 4)
                        history.set(i, history.get(i).withoutAttachments());
                }
            }
            String state = browser.onPage(page -> (String) page.evaluate("""
                    () => JSON.stringify({modal:modal.open, slider:slider.value,
                      status:status.textContent, widgetVisible:!next.hidden,
                      iframes:next.querySelectorAll('iframe').length, verified:verified.textContent})
                    """));
            System.out.println("[WIDGET] ACTUAL " + state);
            System.out.println("[WIDGET] DIAGNOSTICS " + tools.pageInfo().call(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()));
            org.junit.jupiter.api.Assertions.assertTrue(state.contains("Тестовая проверка завершена"), state);
        }
    }
}
