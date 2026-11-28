package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Руки и глаза в настоящем Firefox: клик по номеру и по координатам, печать,
 * вкладки, перетаскивание, файлы, поиск по странице. Всё через живой ввод
 * {@link HumanInput}, на страницах-фиксурах — без сети.
 */
@EnabledIfEnvironmentVariable(named = "RAINE_TEST_BROWSER", matches = "1")
class BrowserNavigationTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String ORIGIN = "https://browser-test.invalid";

    @Test
    void coveredControlIsNotAccidentallyClicked(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/overlay", """
                    <button id=under style="position:absolute;left:100px;top:100px;width:200px;height:70px"
                        onclick="document.title='under clicked'">Underlying</button>
                    <div id=cover hidden style="position:absolute;left:90px;top:90px;width:240px;height:100px;background:red"
                        onclick="document.title='overlay clicked'"></div>
                    """);
            var tools = tools(browser, dir, true);
            String first = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/overlay"));
            int ref = ref(first, "Underlying");
            browser.onPage(page -> page.evaluate("document.querySelector('#cover').hidden=false"));
            String result = tools.click().call(JSON.objectNode().put("ref", ref));
            assertTrue(result.contains("covered") && result.contains("no click was sent"), result);
            assertNotEquals("overlay clicked", browser.onPage(page -> page.title()));
        }
    }

    @Test
    void reportsLabelsFocusAndFormState(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/form-state", """
                    <form aria-label="Settings"><span id=lbl>Contact preference</span>
                    <select aria-labelledby=lbl><option>Mail</option><option selected>Phone</option></select>
                    <input aria-label="Message" value="private value" required>
                    <button disabled>Submit</button></form>
                    """);
            var tools = tools(browser, dir, true);
            String opened = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/form-state"));
            assertTrue(opened.contains("Contact preference") && opened.contains("selected=Phone"), opened);
            assertTrue(opened.contains("required") && opened.contains("disabled") && opened.contains("form: Settings"), opened);
            assertFalse(opened.contains("private value"), opened);
            String clicked = tools.click().call(JSON.objectNode().put("ref", ref(opened, "Message")));
            assertTrue(clicked.contains("focused"), clicked);
        }
    }

    @Test
    void reportsVisibleControlStateWithoutExposingTypedText(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/states", """
                    <input type=range aria-label="Level" min=0 max=100 value=30>
                    <input type=checkbox aria-label="Choice">
                    <input aria-label="Secret" value="private text">
                    <button aria-label="Tile" aria-pressed="false">Tile</button>
                    <script>document.querySelector('button').onclick = e => e.target.setAttribute('aria-pressed','true')</script>
                    """);
            var tools = tools(browser, dir, true);
            String first = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/states"));
            assertTrue(first.contains("value=30 min=0 max=100"), first);
            assertTrue(first.contains("unchecked"), first);
            assertTrue(first.contains("pressed=false"), first);
            assertFalse(first.contains("private text"), first);
            tools.click().call(JSON.objectNode().put("ref", ref(first, "Choice")));
            String clicked = tools.click().call(JSON.objectNode().put("ref", ref(first, "Tile")));
            assertTrue(clicked.contains("checked"), clicked);
            assertTrue(clicked.contains("pressed=true"), clicked);
            assertFalse(clicked.contains("private text"), clicked);
        }
    }

    @Test
    void followsControlsByRefAndRejectsChangedTargets(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/nav", """
                    <title>Navigation fixture</title>
                    <input aria-label="Поиск" value="initial-private-value">
                    <button id="show" onclick="document.querySelector('#result').hidden = false">Показать</button>
                    <button hidden id="result" onclick="document.title = 'Unexpected click'">Результат</button>
                    """);
            var tools = tools(browser, dir, true);
            String opened = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/nav"));
            assertTrue(opened.contains("Opened " + ORIGIN + "/nav"), opened);
            assertTrue(opened.contains("screen=\"1280x800\""), opened);
            int field = ref(opened, "Поиск");
            int show = ref(opened, "Показать");
            assertFalse(opened.contains("initial-private-value"), "содержимое поля — не текст на экране: " + opened);

            String text = "длинный запрос 👩‍💻 ".repeat(4);
            String typed = tools.type().call(JSON.objectNode().put("ref", field).put("text", text));
            assertEquals(text, browser.onPage(page -> page.locator("input").inputValue()));
            assertEquals(show, ref(typed, "Показать"));

            tools.type().call(JSON.objectNode().put("ref", field).put("text", "коротко").put("replace", true));
            assertEquals("коротко", browser.onPage(page -> page.locator("input").inputValue()), "поле по ref печатается заново, а не вдогонку");
            tools.type().call(JSON.objectNode().put("ref", field).put("text", text).put("replace", true));
            assertEquals(text, browser.onPage(page -> page.locator("input").inputValue()));

            String clicked = tools.click().call(JSON.objectNode().put("ref", show));
            int result = ref(clicked, "Результат");
            browser.onPage(page -> page.evaluate("document.querySelector('#result').textContent = 'Другая кнопка'"));
            String rejected = tools.click().call(JSON.objectNode().put("ref", result));
            assertTrue(rejected.contains("no longer on the screen"), rejected);
            assertTrue(rejected.contains("nothing was sent"), rejected);
            assertNotEquals(result, ref(rejected, "Другая кнопка"));
            assertEquals("Navigation fixture", browser.onPage(page -> page.title()));

            String look = tools.look().call(JSON.objectNode());
            assertTrue(look.contains("Vision is off"), look);
            assertEquals(show, ref(look, "Показать"));

        }
    }

    @Test
    void screenshotTravelsToTheModelAsAnImage(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/shot", "<title>Shot fixture</title><p>Текст на экране</p>");
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/shot"));

            var box = new Toolbox(tools.screenshot(), tools.click());
            List<Message> results = box.invoke(List.of(
                    call("c1", "browser_click", "{\"x\":640,\"y\":400}"),
                    call("c2", "browser_screenshot", "{}")));

            assertEquals(2, results.size());
            for (Message result : results) {
                assertEquals(1, result.attachmentsOrEmpty().size(), result.content());
                byte[] image = result.attachmentsOrEmpty().getFirst().data();
                assertEquals("image/jpeg", result.attachmentsOrEmpty().getFirst().mime());
                assertTrue(image.length > 2000, "настоящий снимок, а не заглушка: " + image.length);
                assertEquals(0xFF, image[0] & 0xFF);
                assertEquals(0xD8, image[1] & 0xFF);
                assertTrue(result.content().contains("Текст на экране"), result.content());
            }

            var silent = new BrowserTools(browser, new HumanInput(new Random(1)), null, dir.resolve("b"), dir, false);
            List<Message> textOnly = new Toolbox(silent.screenshot()).invoke(List.of(call("c3", "browser_screenshot", "{}")));
            assertTrue(textOnly.getFirst().attachmentsOrEmpty().isEmpty(), "без снимка — только разметка словами");
            assertTrue(textOnly.getFirst().content().contains("Текст на экране"));
        }
    }

    @Test
    void findsHelpInAnotherTabAndReturnsToTheUnsubmittedForm(@TempDir Path dir) {
        String source = ORIGIN + "/editor";
        String error = "Синхронизация: ERR-42 + повтор";
        try (var browser = browser(dir)) {
            browser.onContext(context -> {
                context.route(source, route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html; charset=utf-8").setBody("""
                                <title>Editor fixture</title>
                                <input id="draft" aria-label="Draft">
                                <span>%s</span>
                                <div role="alert" hidden>Old hidden warning</div>
                                <div role="status" style="position:absolute;top:900px">Offscreen status</div>
                                <dialog style="position:fixed;bottom:1rem;top:auto" id="problem">
                                  <p role="alert">%s</p>
                                  <button onclick="this.closest('dialog').close(); document.title = 'Synced'">Retry sync</button>
                                </dialog>
                                <script>document.querySelector('#problem').showModal()</script>
                                """.formatted("Background text ".repeat(160), error))));
                context.route("https://duckduckgo.com/html/?q=*", route -> {
                    if (route.request().url().endsWith("unavailable")) {
                        route.abort();
                        return;
                    }
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <title>Support search</title>
                            <a href="https://browser-test.invalid/help">Sync help</a>
                            """));
                });
                context.route(ORIGIN + "/help", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html; charset=utf-8")
                        .setBody("<title>Sync help</title><p>Use Retry sync to reconnect.</p>")));
                return null;
            });
            var tools = tools(browser, dir, true);
            String opened = tools.open().call(JSON.objectNode().put("url", source));
            String notices = opened.substring(0, opened.indexOf("Controls on screen"));
            assertTrue(notices.contains(error), opened);
            assertFalse(notices.contains("Old hidden warning"), notices);
            int retry = ref(opened, "Retry sync");
            browser.onPage(page -> page.evaluate("document.querySelector('#draft').value = 'unsaved text'"));

            String failed = tools.tabs().call(JSON.objectNode().put("action", "new").put("url", "unavailable"));
            assertTrue(failed.contains("Couldn't do that with tabs"), failed);
            assertEquals(1, browser.onContext(context -> context.pages().size()).intValue());
            assertEquals(source, browser.onPage(page -> page.url()));

            String results = tools.tabs().call(JSON.objectNode().put("url", error));
            assertTrue(results.contains("Opened a new tab"), results);
            assertTrue(results.contains("Support search"), results);
            String query = URI.create(browser.onPage(page -> page.url())).getRawQuery();
            assertEquals("q=" + error, URLDecoder.decode(query, StandardCharsets.UTF_8));
            String help = tools.click().call(JSON.objectNode().put("ref", ref(results, "Sync help")));
            assertTrue(help.contains("Use Retry sync to reconnect"), help);
            String tabs = tools.tabs().call(JSON.objectNode());
            assertTrue(tabs.contains("0: Editor fixture — " + source), tabs);
            assertTrue(tabs.contains("* 1: Sync help"), tabs);
            assertFalse(tabs.contains("<browser"), "список вкладок — без снимка и разметки: " + tabs);

            String returned = tools.tabs().call(JSON.objectNode().put("action", "switch").put("tab", 0));
            assertTrue(returned.contains("Editor fixture"), returned);
            assertEquals(retry, ref(returned, "Retry sync"));
            String recovered = tools.click().call(JSON.objectNode().put("ref", retry));
            assertTrue(recovered.contains("Synced"), recovered);
            assertEquals("unsaved text", browser.onPage(page -> page.locator("#draft").inputValue()));

            String closed = tools.tabs().call(JSON.objectNode().put("action", "close").put("tab", 0));
            assertTrue(closed.contains("Closed tab 0"), closed);
            assertTrue(closed.contains("Sync help"), closed);
            assertTrue(tools.close().call(JSON.objectNode()).contains("Browser closed"));
        }
    }

    @Test
    void dragsSliderByCoordinates(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/drag", """
                    <div id="track" style="position:absolute;left:100px;top:100px;width:300px;height:80px">
                      <div id="handle" style="width:40px;height:40px;background:blue"></div>
                    </div>
                     <script>
                       let start = null;
                       window.dragMoves = [];
                       document.querySelector('#handle').addEventListener('mousedown', e => { start = e.clientX; });
                       document.addEventListener('mousemove', e => {
                         if (e.buttons === 1) window.dragMoves.push([e.clientX, e.clientY]);
                       });
                       document.addEventListener('mouseup', e => {
                        if (start !== null && e.clientX - start > 100) document.title = 'dragged';
                       });
                     </script>
                    """);
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/drag"));
            String result = tools.drag().call(JSON.objectNode().put("start_x", nx(120)).put("start_y", ny(120))
                    .put("end_x", nx(300)).put("end_y", ny(120)));
            assertTrue(result.contains("Sent a drag from (" + nx(120) + ", " + ny(120) + ") to (" + nx(300) + ", " + ny(120) + ")"), result);
            assertTrue(result.contains("not whether the page accepted it"), result);
            assertEquals("dragged", browser.onPage(page -> page.title()));
            assertEquals(Boolean.TRUE, browser.onPage(page -> page.evaluate("""
                    dragMoves.length > 1 && dragMoves.every((point, i) =>
                      point[1] === 120 && (i === 0 || point[0] >= dragMoves[i - 1][0]))
                    """)));
            String outside = tools.drag().call(JSON.objectNode().put("start_x", nx(120)).put("start_y", ny(120))
                    .put("end_x", nx(1400)).put("end_y", ny(120)));
            assertTrue(outside.contains("must be on the screen"), outside);
        }
    }

    @Test
    void clicksAtCoordinatesTypesAndUsesMouseButtons(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/at", """
                    <title>Coordinate fixture</title>
                     <input id="field" style="position:absolute;left:100px;top:100px;width:300px;height:40px;font-size:24px">
                     <div id="pad" style="position:absolute;left:600px;top:300px;width:200px;height:100px;background:#eee">pad</div>
                     <script>
                       window.mouseEvents = [];
                       for (const type of ['mousemove', 'mousedown', 'mouseup', 'contextmenu', 'dblclick']) {
                         document.addEventListener(type, event => mouseEvents.push(event.type));
                       }
                       const pad = document.querySelector('#pad');
                       pad.addEventListener('contextmenu', event => { event.preventDefault(); pad.dataset.menu = 'open'; });
                       pad.addEventListener('dblclick', () => { pad.dataset.twice = 'yes'; });
                     </script>
                    """);
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/at"));
            String result = tools.click().call(JSON.objectNode().put("x", nx(250)).put("y", ny(120)));
            assertTrue(result.contains("Clicked (" + nx(250) + ", " + ny(120) + ")"), result);
            assertEquals(Boolean.TRUE, browser.onPage(page -> page.evaluate("""
                    mouseEvents.filter(type => type === 'mousemove').length > 1 &&
                    mouseEvents.slice(-2).join(',') === 'mousedown,mouseup'
                    """)), "курсор дошёл до цели и только потом кликнул");
            tools.type().call(JSON.objectNode().put("text", "coordinate input"));
            assertEquals("coordinate input", browser.onPage(page -> page.locator("#field").inputValue()));
            tools.key().call(JSON.objectNode().put("key", "ctrl+a"));
            tools.type().call(JSON.objectNode().put("text", "z"));
            assertEquals("z", browser.onPage(page -> page.locator("#field").inputValue()));

            tools.click().call(JSON.objectNode().put("x", nx(700)).put("y", ny(350)).put("button", "right"));
            assertEquals("open", browser.onPage(page -> page.locator("#pad").getAttribute("data-menu")));
            tools.click().call(JSON.objectNode().put("x", nx(700)).put("y", ny(350)).put("double", true));
            assertEquals("yes", browser.onPage(page -> page.locator("#pad").getAttribute("data-twice")));

            String edge = tools.click().call(JSON.objectNode().put("x", 1000).put("y", ny(120)));
            assertTrue(edge.contains("Clicked (1000,"), edge);
            Object eventCount = browser.onPage(page -> page.evaluate("mouseEvents.length"));
            String rejected = tools.click().call(JSON.objectNode().put("x", 1001).put("y", ny(120)));
            assertTrue(rejected.contains("outside the screen"), rejected);
            assertEquals(eventCount, browser.onPage(page -> page.evaluate("mouseEvents.length")));
            assertTrue(tools.click().call(JSON.objectNode()).contains("Say where"));
            assertTrue(tools.click().call(JSON.objectNode().put("x", nx(10))).contains("Give both x and y"), "одной координаты мало");
            assertTrue(tools.click().call(JSON.objectNode().put("x", nx(10)).put("y", ny(10)).put("button", "thumb"))
                    .contains("left, right or middle"));
            assertTrue(tools.key().call(JSON.objectNode().put("key", " ")).contains("didn't say which key"));
            assertTrue(tools.key().call(JSON.objectNode().put("key", "esc")).startsWith("Pressed Escape."));

            String hovered = tools.hover().call(JSON.objectNode().put("x", nx(700)).put("y", ny(350)));
            assertTrue(hovered.contains("Moved the mouse over (" + nx(700) + ", " + ny(350) + ")"), hovered);
        }
    }

    @Test
    void scrollsThePageAndPanelsUnderTheMouse(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/scroll", """
                    <title>Scroll fixture</title>
                    <div id="panel" style="position:absolute;left:800px;top:100px;width:300px;height:200px;overflow:auto">
                      <div style="height:3000px">panel content</div>
                    </div>
                    <div style="height:6000px"></div>
                    <p id="bottom" style="position:absolute;top:5900px">Самый низ страницы</p>
                    """);
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/scroll"));
            assertEquals(0, scrollY(browser));
            assertFalse(tools.screenshot().call(JSON.objectNode()).contains("Самый низ страницы"), "низ ещё не в поле зрения");

            String panel = tools.scroll().call(JSON.objectNode().put("direction", "down").put("amount", 500)
                    .put("x", nx(950)).put("y", ny(200)));
            assertTrue(panel.contains("Scrolled down about 500px at (" + nx(950) + ", " + ny(200) + ")"), panel);
            assertEquals(0, scrollY(browser), "крутилась панель, а не страница: " + scrollY(browser));
            assertTrue(panelScroll(browser) > 100, "панель под курсором прокрутилась: " + panelScroll(browser));

            tools.hover().call(JSON.objectNode().put("x", nx(100)).put("y", ny(600)));
            long panelBefore = panelScroll(browser);
            tools.scroll().call(JSON.objectNode().put("direction", "down"));
            assertTrue(scrollY(browser) > 300, "scrollY=" + scrollY(browser));
            assertEquals(panelBefore, panelScroll(browser), "страница крутилась, а панель осталась");

            String bottom = tools.scroll().call(JSON.objectNode().put("to", "bottom"));
            assertTrue(bottom.contains("Scrolled to the bottom"), bottom);
            assertTrue(bottom.contains("Самый низ страницы"), "то, что в поле зрения, — в тексте экрана: " + bottom);
            tools.scroll().call(JSON.objectNode().put("to", "top"));
            assertEquals(0, scrollY(browser));
            assertTrue(tools.scroll().call(JSON.objectNode().put("direction", "sideways")).contains("Use up, down, left or right"));
        }
    }

    @Test
    void findsTextAndBringsItOnScreen(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/find", """
                    <title>Find fixture</title>
                    <div style="height:4000px"></div>
                    <p id="needle">Цена <b>под фото</b> — 1490 рублей</p>
                    <p>И ещё раз: 1490 рублей в другом месте</p>
                    """);
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/find"));
            assertEquals(0, scrollY(browser));

            String found = tools.find().call(JSON.objectNode().put("text", "под фото"));
            assertTrue(found.contains("Found 1 match for \"под фото\""), found);
            assertTrue(scrollY(browser) > 2000, "scrollY=" + scrollY(browser));
            String coordinates = group(found, "The first is at \\((\\d+, \\d+)\\), highlighted");
            int scaledX = Integer.parseInt(coordinates.substring(0, coordinates.indexOf(',')));
            int scaledY = Integer.parseInt(coordinates.substring(coordinates.indexOf(',') + 1).strip());
            int x = (int) Math.floor(scaledX / 1000.0 * 1280 + 0.5);
            int y = (int) Math.floor(scaledY / 1000.0 * 800 + 0.5);
            assertEquals(Boolean.TRUE, browser.onPage(page -> page.evaluate(
                    "([x, y]) => document.elementFromPoint(x, y).closest('#needle') !== null", List.of(x, y))),
                    "координаты указывают прямо на найденный текст");

            assertTrue(tools.find().call(JSON.objectNode().put("text", "1490")).contains("Found 2 matches"));
            assertTrue(tools.find().call(JSON.objectNode().put("text", "такого слова нет")).contains("No \"такого слова нет\" on the page"));
            assertTrue(tools.find().call(JSON.objectNode().put("text", " ")).contains("didn't say what to find"));
        }
    }

    @Test
    void downloadsAndUploadsFiles(@TempDir Path dir) throws Exception {
        try (var browser = browser(dir)) {
            browser.onContext(context -> {
                context.route(ORIGIN + "/files", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html; charset=utf-8").setBody("""
                                <title>Files fixture</title>
                                <a id="file" href="/report.txt" style="position:absolute;left:40px;top:40px">Download report</a>
                                <input type="file" id="pick" style="position:absolute;left:900px;top:10px"
                                       onchange="document.querySelector('#picked').textContent = this.files[0] ? this.files[0].name : 'none'">
                                <button id="upload" style="position:absolute;left:100px;top:300px;width:200px;height:60px"
                                        onclick="document.querySelector('#pick').click()">Upload</button>
                                <p id="picked">none</p>
                                """)));
                context.route(ORIGIN + "/report.txt", route -> route.fulfill(new Route.FulfillOptions()
                        .setStatus(200).setContentType("text/plain")
                        .setHeaders(Map.of("Content-Disposition", "attachment; filename=\"report.txt\""))
                        .setBody("отчёт")));
                return null;
            });
            var tools = tools(browser, dir, true);
            Path gallery = dir.resolve("gallery");
            Files.createDirectories(gallery);
            Files.writeString(gallery.resolve("note.txt"), "записка");
            String screen = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/files"));

            String chosen = tools.upload().call(JSON.objectNode().put("filename", "note.txt").put("x", nx(200)).put("y", ny(330)));
            assertTrue(chosen.contains("Chose note.txt in the file dialog"), chosen);
            assertEquals("note.txt", browser.onPage(page -> page.locator("#picked").textContent()), chosen);

            browser.onPage(page -> page.evaluate("document.querySelector('#picked').textContent = 'none'"));
            String field = tools.upload().call(JSON.objectNode().put("filename", "note.txt"));
            assertTrue(field.contains("Put note.txt into the page's file field"), field);
            assertEquals("note.txt", browser.onPage(page -> page.locator("#picked").textContent()), field);
            assertTrue(tools.upload().call(JSON.objectNode().put("filename", "missing.txt")).contains("There's no file named missing.txt"));
            assertTrue(tools.upload().call(JSON.objectNode().put("filename", "../secret.txt")).contains("doesn't look right"));

            String linkRef = group(screen, "\\[(\\d+)] at \\d+,\\d+ [^\\n]*\"Download report\"");
            String downloaded = tools.download().call(JSON.objectNode().put("ref", Integer.parseInt(linkRef)));
            String saved = group(downloaded, "Download finished: (\\S+)");
            assertEquals("отчёт", Files.readString(gallery.resolve("downloads").resolve(saved)));
            assertTrue(downloaded.contains("Clicked the download link control " + linkRef + "."), downloaded);
            assertTrue(tools.download().call(JSON.objectNode()).contains("Say what to download"));

            // загрузка, начатая обычным кликом, тоже сохраняется — как в браузере человека
            browser.onPage(page -> {
                page.reload();
                return null;
            });
            String reloaded = tools.screenshot().call(JSON.objectNode());
            String plain = tools.click().call(JSON.objectNode()
                    .put("ref", Integer.parseInt(group(reloaded, "\\[(\\d+)] at \\d+,\\d+ [^\\n]*\"Download report\""))));
            String savedAgain = group(plain, "Download finished: (\\S+)");
            assertNotEquals(saved, savedAgain);
            assertEquals("отчёт", Files.readString(gallery.resolve("downloads").resolve(savedAgain)));
            assertTrue(tools.screenshot().call(JSON.objectNode()).lines().noneMatch(line -> line.contains("Download finished")),
                    "о той же загрузке не сообщаем дважды");
        }
    }

    @Test
    void savesPicturesAndReportsWhatIsUnderTheHood(@TempDir Path dir) throws Exception {
        try (var browser = browser(dir)) {
            browser.onContext(context -> {
                context.route(ORIGIN + "/info", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html; charset=utf-8").setBody("""
                                <title>Info fixture</title>
                                <video src="/clip.mp4" width="320" height="240"></video>
                                <iframe src="/frame" title="embedded"></iframe>
                                <script>
                                  console.error('boom happened');
                                  fetch('/missing.json').catch(() => {});
                                </script>
                                """)));
                context.route(ORIGIN + "/frame", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("text/html").setBody("<p>frame</p>")));
                return null;
            });
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/info"));
            browser.onPage(page -> {
                page.waitForTimeout(300);
                return null;
            });

            String info = tools.pageInfo().call(JSON.objectNode());
            assertTrue(info.contains("boom happened"), info);
            assertTrue(info.contains("missing.json"), info);
            assertTrue(info.contains("video not loaded yet"), info);
            assertTrue(info.contains(ORIGIN + "/clip.mp4"), info);
            assertTrue(info.contains(ORIGIN + "/frame"), info);
            assertFalse(info.contains("<browser"), "нутро страницы — только текст: " + info);

            String shot = tools.saveScreenshot().call(JSON.objectNode().put("x", nx(0)).put("y", ny(0)).put("width", nx(320)).put("height", ny(240)));
            String name = group(shot, "Screenshot saved as (\\S+)\\. ");
            byte[] png = Files.readAllBytes(dir.resolve("gallery").resolve(name));
            assertTrue(name.startsWith("browser_") && name.endsWith(".png"), name);
            assertEquals(0x89, png[0] & 0xFF);
            assertEquals('P', png[1]);
            assertTrue(shot.contains("photo_filename=\"" + name + "\""), shot);
            assertTrue(shot.contains("post_story"), shot);
            assertTrue(tools.saveScreenshot().call(JSON.objectNode().put("full_page", true)).contains("Screenshot saved as browser_"));
            assertTrue(tools.saveScreenshot().call(JSON.objectNode().put("x", nx(5))).contains("give all four"));
        }
    }

    @Test
    void usesTheBrowserArrowsAndWaits(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/first", "<title>First page</title><p>Первая</p>");
            route(browser, "/second", "<title>Second page</title><p>Вторая</p>");
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/first"));
            assertTrue(tools.go().call(JSON.objectNode().put("where", "back")).contains("There's no page to go back to"));
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/second"));
            assertTrue(tools.go().call(JSON.objectNode().put("where", "back")).contains("Первая"));
            assertTrue(tools.go().call(JSON.objectNode().put("where", "forward")).contains("Вторая"));
            String reloaded = tools.go().call(JSON.objectNode().put("where", "reload"));
            assertTrue(reloaded.contains("Reloaded the page"), reloaded);
            assertTrue(reloaded.contains("Вторая"), reloaded);
            assertTrue(tools.go().call(JSON.objectNode().put("where", "sideways")).contains("Use back, forward or reload"));

            String waited = tools.pause().call(JSON.objectNode().put("seconds", 1));
            assertTrue(waited.contains("Waited 1 s"), waited);
            assertTrue(waited.contains("Вторая"), waited);

            String kept = tools.bookmarks().call(JSON.objectNode().put("action", "save").put("note", "смотреть потом"));
            assertTrue(kept.contains("Kept " + ORIGIN + "/second with your note"), kept);
            assertTrue(tools.bookmarks().call(JSON.objectNode()).contains("смотреть потом"));
            assertTrue(tools.start(List.of()).call(JSON.objectNode()).contains("Your browser is open"));
            assertTrue(tools.tabs().call(JSON.objectNode().put("action", "switch").put("tab", 9)).contains("There is no tab 9"));
        }
    }

    /**
     * Страница спросила — страница ждёт. Человек видит окно с вопросом и жмёт
     * «ОК» или «Отмену»; она отвечает отдельным инструментом, а клик, который
     * вызвал вопрос, продолжается после ответа.
     */
    @Test
    void answersTheQuestionsAPageAsks(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/ask", """
                    <title>Dialog fixture</title>
                    <button id="ask" style="position:absolute;left:100px;top:100px;width:200px;height:60px"
                            onclick="document.querySelector('#out').textContent = confirm('Удалить запись?') ? 'deleted' : 'kept'">Удалить</button>
                    <button id="say" style="position:absolute;left:400px;top:100px;width:200px;height:60px"
                            onclick="alert('Готово'); document.querySelector('#out').textContent = 'alerted'">Готово</button>
                    <button id="name" style="position:absolute;left:700px;top:100px;width:200px;height:60px"
                            onclick="document.querySelector('#out').textContent = 'hi ' + prompt('Как тебя зовут?', 'Аня')">Спросить</button>
                    <p id="out"></p>
                    """);
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/ask"));

            String asked = tools.click().call(JSON.objectNode().put("x", nx(200)).put("y", ny(130)));
            assertTrue(asked.contains("The page asks: [confirm] \"Удалить запись?\""), asked);
            assertTrue(asked.contains("waiting for your answer"), asked);
            assertFalse(asked.contains("<browser"), "страница стоит — снимка и разметки нет: " + asked);

            String blocked = tools.screenshot().call(JSON.objectNode());
            assertTrue(blocked.startsWith("Nothing was done:"), blocked);
            assertTrue(blocked.contains("Удалить запись?"), blocked);
            assertTrue(tools.tabs().call(JSON.objectNode()).contains("#browser_dialog"), "вкладки не трогаем, пока страница ждёт");
            assertTrue(tools.dialog().call(JSON.objectNode()).startsWith("The page is waiting for your answer."));

            String accepted = tools.dialog().call(JSON.objectNode().put("action", "accept"));
            assertTrue(accepted.startsWith("You answered the page's question with OK."), accepted);
            assertTrue(accepted.contains("Clicked (" + nx(200) + ", " + ny(130) + ")."), "клик, вызвавший вопрос, доиграл до конца: " + accepted);
            assertTrue(accepted.contains("<browser"), "после ответа она снова видит экран: " + accepted);
            assertEquals("deleted", browser.onPage(page -> (String) page.evaluate("document.querySelector('#out').textContent")));

            tools.click().call(JSON.objectNode().put("x", nx(500)).put("y", ny(130)));
            tools.dialog().call(JSON.objectNode().put("action", "accept"));
            assertEquals("alerted", browser.onPage(page -> (String) page.evaluate("document.querySelector('#out').textContent")));

            String prompt = tools.click().call(JSON.objectNode().put("x", nx(800)).put("y", ny(130)));
            assertTrue(prompt.contains("[prompt] \"Как тебя зовут?\" (it suggests: \"Аня\")"), prompt);
            tools.dialog().call(JSON.objectNode().put("action", "accept").put("text", "Юки"));
            assertEquals("hi Юки", browser.onPage(page -> (String) page.evaluate("document.querySelector('#out').textContent")));

            tools.click().call(JSON.objectNode().put("x", nx(200)).put("y", ny(130)));
            String dismissed = tools.dialog().call(JSON.objectNode().put("action", "dismiss"));
            assertTrue(dismissed.startsWith("You answered the page's question with Cancel."), dismissed);
            assertEquals("kept", browser.onPage(page -> (String) page.evaluate("document.querySelector('#out').textContent")));
            assertEquals("kept", browser.onPage(page -> (String) page.evaluate("document.querySelector('#out').textContent")),
                    "после «Отмены» клик не повторяется");

            assertTrue(tools.dialog().call(JSON.objectNode()).startsWith("The page isn't asking anything right now."));
            assertTrue(tools.dialog().call(JSON.objectNode().put("action", "maybe")).contains("Use accept or dismiss."));
        }
    }

    /** Ссылка, открывшаяся в новой вкладке, не теряется: она видит, что вкладка открылась. */
    @Test
    void noticesANewTabOpenedByAClick(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/start", """
                    <title>Start fixture</title>
                    <a id="new" href="/opened" target="_blank"
                       style="position:absolute;left:50px;top:50px;width:300px;height:60px;display:block;background:#ddd">Открыть в новой вкладке</a>
                    """);
            route(browser, "/opened", "<title>Opened fixture</title><p>Это другая вкладка</p>");
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/start"));

            String clicked = tools.click().call(JSON.objectNode().put("x", nx(200)).put("y", ny(80)));
            assertTrue(clicked.contains("A new tab opened"), clicked);
            assertTrue(clicked.contains("Start fixture"), "активной остаётся прежняя вкладка: " + clicked);

            String list = tools.tabs().call(JSON.objectNode());
            assertTrue(list.contains("* 0: Start fixture"), list);
            assertTrue(list.contains("1: Opened fixture"), list);
            assertTrue(tools.tabs().call(JSON.objectNode().put("action", "switch").put("tab", 1)).contains("Это другая вкладка"));
        }
    }

    /** Присмотреться: часть экрана приходит увеличенной, а координаты остаются экраными. */
    @Test
    void leansInOnAPartOfTheScreen(@TempDir Path dir) throws Exception {
        try (var browser = browser(dir)) {
            route(browser, "/small", """
                    <title>Small fixture</title>
                    <p style="position:absolute;left:20px;top:20px;font-size:9px">Код: 7Q4X</p>
                    <p style="position:absolute;left:20px;top:700px;font-size:9px">Внизу: ZZ9</p>
                    """);
            var tools = tools(browser, dir, true);
            tools.open().call(JSON.objectNode().put("url", ORIGIN + "/small"));
            var box = new Toolbox(tools.screenshot());

            Message zoomed = box.invoke(List.of(call("z1", "browser_screenshot",
                    "{\"x\":0,\"y\":0,\"width\":" + nx(320) + ",\"height\":" + ny(200) + "}"))).getFirst();
            assertTrue(zoomed.content().startsWith("Zoomed into the screen region (0, 0, " + nx(320) + "x" + ny(200) + ")"), zoomed.content());
            assertTrue(zoomed.content().contains("Coordinates for clicking stay those of the whole screen."), zoomed.content());
            assertTrue(zoomed.content().contains("Внизу: ZZ9"), "текст всего экрана остаётся при ней: " + zoomed.content());
            var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(zoomed.attachmentsOrEmpty().getFirst().data()));
            assertEquals(1280, image.getWidth());
            assertEquals(800, image.getHeight());

            assertTrue(tools.screenshot().call(JSON.objectNode().put("x", nx(5))).contains("give all four"));
            assertTrue(tools.look().call(JSON.objectNode().put("y", ny(5))).contains("give all four"));
            assertTrue(tools.look().call(JSON.objectNode().put("x", nx(0)).put("y", ny(0)).put("width", nx(320)).put("height", ny(200)))
                    .startsWith("Vision is off"));
        }
    }

    /**
     * Один кадр после клика не должен показывать прежнюю страницу там, куда
     * уже ушла новая: если сайт отвечает медленно, шаг ждёт перехода, как
     * человек, который нажал на ссылку и смотрит на экран.
     */
    @Test
    void waitsForASlowNavigationInsteadOfShowingTheOldPage(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/from", """
                    <title>From fixture</title>
                    <a id="slow" href="/slow" style="position:absolute;left:40px;top:40px;width:300px;height:60px;display:block;background:#ddd">Дальше</a>
                    """);
            browser.onContext(context -> {
                context.route(ORIGIN + "/slow", route -> {
                    try {
                        Thread.sleep(2500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<title>Slow fixture</title><p>Медленная страница доехала</p>"));
                });
                return null;
            });
            var tools = tools(browser, dir, true);
            String opened = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/from"));

            String clicked = tools.click().call(JSON.objectNode().put("ref", ref(opened, "Дальше")));

            assertTrue(clicked.contains("Медленная страница доехала"), "после клика она должна увидеть новую страницу: " + clicked);
            assertEquals(ORIGIN + "/slow", browser.onPage(Page::url));
        }
    }

    /** Сайт, который рисуется скриптами, после загрузки ещё пустой — шаг даёт ему нарисоваться. */
    @Test
    void letsAScriptDrawnPageAppearBeforeLooking(@TempDir Path dir) {
        try (var browser = browser(dir)) {
            route(browser, "/drawn", """
                    <title>Drawn fixture</title>
                    <div id="app"></div>
                    <script>
                      setTimeout(() => { document.querySelector('#app').innerHTML = '<p>Нарисовалось скриптом</p><button>Готово</button>'; }, 1500);
                    </script>
                    """);
            var tools = tools(browser, dir, true);

            String opened = tools.open().call(JSON.objectNode().put("url", ORIGIN + "/drawn"));

            assertTrue(opened.contains("Нарисовалось скриптом"), opened);
            assertTrue(ref(opened, "Готово") > 0, "кнопка появилась на экране: " + opened);
        }
    }

    /** Шкала модели: 0..1000 по ширине и высоте экрана 1280x800; в тесте задана точка в пикселях фикстуры. */
    private static int nx(double px) {
        return (int) Math.floor(px / 1280 * 1000 + 0.5);
    }

    private static int ny(double px) {
        return (int) Math.floor(px / 800 * 1000 + 0.5);
    }

    private static long scrollY(Browser browser) {
        return browser.onPage(page -> ((Number) page.evaluate("window.scrollY")).longValue());
    }

    private static long panelScroll(Browser browser) {
        return browser.onPage(page -> ((Number) page.locator("#panel").evaluate("el => el.scrollTop")).longValue());
    }

    /** Первая группа регулярного выражения — по всему тексту, а не только по одной строке. */
    private static String group(String text, String regex) {
        var match = Pattern.compile(regex, Pattern.DOTALL).matcher(text);
        assertTrue(match.find(), text);
        return match.group(1);
    }

    private static ToolCall call(String id, String name, String arguments) {
        return new ToolCall(id, "function", new ToolCall.Function(name, arguments));
    }

    private static Browser browser(Path dir) {
        return new Browser(new Config.Browser(true, true, "firefox", "firefox", dir, "ru-RU",
                "Europe/Moscow", 1280, 800, "", "", 0));
    }

    private static BrowserTools tools(Browser browser, Path dir, boolean screenshots) {
        return new BrowserTools(browser, new HumanInput(new Random(1)), null,
                dir.resolve("bookmarks.md"), dir.resolve("gallery"), screenshots);
    }

    private static void route(Browser browser, String path, String html) {
        browser.onContext(context -> {
            context.route(ORIGIN + path, route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("text/html; charset=utf-8").setBody(html)));
            return null;
        });
    }

    private static int ref(String result, String label) {
        return Integer.parseInt(group(result, "\\[(\\d+)] at \\d+,\\d+ [^\\n]*\"" + Pattern.quote(label) + "\""));
    }
}
