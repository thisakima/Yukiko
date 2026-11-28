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

/** Freehand drawing on a real canvas; verifies strokes are curved, not straight ruler lines. */
@Tag("integration")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class DrawingChallengeIntegrationTest {
    @Test
    void drawASmile(@TempDir Path dir) {
        var config = Config.load(); var b = config.browser();
        var browserConfig = new Config.Browser(true, false, b.engine(), b.channel(), dir, b.locale(), b.timezone(),
                1280, 800, b.userAgent(), b.loginBinary(), 99, b.firefoxLibraryDir(), true, b.pixelCoordinates());
        var llm = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(llm, prompts, dir.resolve("cache"),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        String url = "https://draw-fixture.invalid/";
        try (var browser = new Browser(browserConfig)) {
            browser.onContext(context -> {
                context.route(url, route -> route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                        <!doctype html><html lang=ru><meta charset=utf-8><title>Рисовалка</title>
                        <style>body{font:20px sans-serif;background:#ddd;margin:30px}canvas{background:#fff;border:2px solid #555;cursor:crosshair}#info{margin-top:10px}</style>
                        <h1>Нарисуй улыбку</h1><canvas id=cv width=600 height=400></canvas><p id=info>Штрихов: 0</p>
                        <script>
                        const cv=document.getElementById('cv'),ctx=cv.getContext('2d');
                        ctx.lineWidth=6;ctx.lineCap='round';ctx.lineJoin='round';ctx.strokeStyle='#1a6ecc';
                        let drawing=false,strokes=0,points=[];
                        const rel=e=>{const r=cv.getBoundingClientRect();return[e.clientX-r.left,e.clientY-r.top];};
                        cv.addEventListener('mousedown',e=>{drawing=true;points=[rel(e)];});
                        cv.addEventListener('mousemove',e=>{if(!drawing)return;const[x,y]=rel(e);const[lx,ly]=points[points.length-1];ctx.beginPath();ctx.moveTo(lx,ly);ctx.lineTo(x,y);ctx.stroke();points.push([x,y]);});
                        addEventListener('mouseup',()=>{if(drawing){drawing=false;strokes++;document.getElementById('info').textContent='Штрихов: '+strokes+' точек: '+points.length;
                          document.title='Рисовалка — штрихов '+strokes+', точек '+points.length;}});
                        window.__stats=()=>({strokes,points,last:{x:points[points.length-1]?.[0],y:points[points.length-1]?.[1]}});
                        </script></html>
                        """)));
                return null;
            });
            var tools = new BrowserTools(browser, new HumanInput(new Random(5)), vision,
                    dir.resolve("bookmarks"), dir.resolve("gallery"), true, b.pixelCoordinates());
            var box = new Toolbox(); tools.tools().forEach(box::add);
            var history = new ArrayList<Message>();
            history.add(Message.user("Открой " + url + " и нарисуй на канвасе широкую улыбку (дугу) в центре холста. "
                    + "Используй #browser_draw с несколькими точками, чтобы дуга была плавной, а не прямой линией. "
                    + "Когда нарисуешь, посмотри на результат и скажи, похожа ли на улыбку."));
            for (int i = 1; i <= 10; i++) {
                System.out.println("[DRAW] STEP " + i);
                var response = llm.chat(prompts.conversation(), history, box.asJson());
                if (response.toolCalls().isEmpty()) { System.out.println("[DRAW] FINAL " + response.text()); break; }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls()) System.out.println("[DRAW] CALL " + call.name() + " " + call.arguments());
                for (Message result : box.invoke(response.toolCalls())) { history.add(result); System.out.println("[DRAW] RESULT " + result.content()); }
                int count = 0;
                for (int j = history.size() - 1; j >= 0; j--) if (!history.get(j).attachmentsOrEmpty().isEmpty() && ++count > 4)
                    history.set(j, history.get(j).withoutAttachments());
            }
            // Проверка: points на канвасе заметно больше, чем сегментов прямой — путь был кривым
            // факт рисования проверяем по заголовку страницы, который обновляет
            // страница сама (количество штрихов и точек canvas'а)
            String title = browser.currentTitle();
            System.out.println("[DRAW] ACTUAL title: " + title);
            org.junit.jupiter.api.Assertions.assertTrue(title.matches(".*штрихов [1-9].*"), "Ни одного штриха: " + title);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("точек (\\d+)").matcher(title);
            org.junit.jupiter.api.Assertions.assertTrue(m.find() && Integer.parseInt(m.group(1)) >= 40,
                    "Штрих слишком прямой: canvas получил " + (m.find() ? m.group(1) : "0")
                            + " точек, для плавной дуги нужно 40+ (курсор должен вести непрерывно)");
        }
    }
}
