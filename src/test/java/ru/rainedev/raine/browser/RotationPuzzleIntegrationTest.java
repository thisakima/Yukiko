package ru.rainedev.raine.browser;

import com.microsoft.playwright.Route;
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

/** Visual slider exercise on a synthetic page; not an actual site verification. */
@Tag("integration")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class RotationPuzzleIntegrationTest {
    @Test
    void rotateImageAndContinue(@TempDir Path dir) {
        var config = Config.load(); var b = config.browser();
        var browserConfig = new Config.Browser(true, false, b.engine(), b.channel(), dir, b.locale(), b.timezone(),
                1280, 800, b.userAgent(), b.loginBinary(), 99, b.firefoxLibraryDir(), true, b.pixelCoordinates());
        var llm = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(llm, prompts, dir.resolve("cache"),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        String url = "https://rotation-fixture.invalid/";
        try (var browser = new Browser(browserConfig)) {
            browser.onContext(context -> {
                context.route(url, route -> route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                        <!doctype html><html lang=ru><meta charset=utf-8><title>Поворот картинки</title>
                        <style>body{font:22px sans-serif;background:#bbb;margin:40px}dialog{position:fixed;inset:0;margin:auto;border:0;border-radius:12px;padding:25px;width:430px;text-align:center}dialog::backdrop{background:#000a} #picture{display:block;width:240px;height:240px;margin:20px auto;border-radius:50%;border:3px solid #333;transform:rotate(90deg)}input{width:360px}button{font-size:20px;padding:10px}</style>
                        <h1>Лента видео</h1><p id=status>Просмотр приостановлен.</p>
                        <dialog id=modal><h2>Поверните изображение</h2><p>Передвиньте ползунок вправо, пока изображение не станет ровным, затем нажмите «Подтвердить».</p>
                        <svg id=picture viewBox="0 0 240 240"><rect width="240" height="240" fill="#a5dfff"/><rect y="160" width="240" height="80" fill="#55a344"/><circle cx="190" cy="38" r="22" fill="#ffd531"/><path d="M36 137 L120 54 L204 137 Z" fill="#ba3131"/><rect x="55" y="135" width="130" height="82" fill="#f5c96f"/><rect x="102" y="157" width="36" height="60" fill="#684128"/><rect x="65" y="149" width="22" height="24" fill="#3a78bb"/><rect x="154" y="149" width="22" height="24" fill="#3a78bb"/></svg>
                        <input id=slider type=range min=0 max=100 value=0 aria-label="Повернуть изображение"><p><button id=confirm>Подтвердить</button></p><p id=message></p></dialog>
                        <script>document.querySelector('#modal').showModal(); slider.oninput=()=>picture.style.transform=`rotate(${90-slider.value*1.8}deg)`;
                        document.querySelector('#confirm').onclick=()=>{if(Math.abs(90-slider.value*1.8)<=9){modal.close();document.querySelector('#status').textContent='Изображение выровнено, просмотр видео продолжается.';}else message.textContent='Изображение ещё повёрнуто, попробуйте снова.';};</script></html>
                        """)));
                return null;
            });
            var tools = new BrowserTools(browser, new HumanInput(new Random(9)), vision,
                    dir.resolve("bookmarks"), dir.resolve("gallery"), true, b.pixelCoordinates());
            var box = new Toolbox(); tools.tools().forEach(box::add);
            var history = new ArrayList<Message>();
            history.add(Message.user("Открой " + url + " и продолжи просмотр: выровняй изображение в появившемся тестовом окне ползунком и подтверди. В конце напиши результат."));
            for (int i = 1; i <= 12; i++) {
                System.out.println("[ROTATE] STEP " + i);
                var response = llm.chat(prompts.conversation(), history, box.asJson());
                if (response.toolCalls().isEmpty()) { System.out.println("[ROTATE] FINAL " + response.text()); break; }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls()) System.out.println("[ROTATE] CALL " + call.name() + " " + call.arguments());
                for (Message result : box.invoke(response.toolCalls())) { history.add(result); System.out.println("[ROTATE] RESULT " + result.content()); }
                int count = 0;
                for (int j = history.size() - 1; j >= 0; j--) if (!history.get(j).attachmentsOrEmpty().isEmpty() && ++count > 4)
                    history.set(j, history.get(j).withoutAttachments());
            }
            String actual = browser.onPage(page -> (String) page.evaluate("() => JSON.stringify({open:modal.open, value:slider.value, status:document.querySelector('#status').textContent, error:message.textContent})"));
            System.out.println("[ROTATE] ACTUAL " + actual);
            org.junit.jupiter.api.Assertions.assertTrue(actual.contains("изображение выровнено") || actual.contains("Изображение выровнено"), actual);
        }
    }
}
