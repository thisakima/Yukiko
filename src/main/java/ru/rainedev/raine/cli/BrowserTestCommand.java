package ru.rainedev.raine.cli;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import java.nio.file.Path;
import java.util.Scanner;
import java.util.random.RandomGenerator;
import ru.rainedev.raine.browser.Browser;
import ru.rainedev.raine.browser.BrowserTools;
import ru.rainedev.raine.browser.HumanInput;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Tool;

/**
 * Проверить её браузер руками — без бота и без модели. Тот же профиль, те же
 * инструменты, тот же живой ввод: удобно убедиться, что браузер открывается,
 * и разобрать, почему сайт себя ведёт не так.
 *
 * Команды повторяют её инструменты по одному; результат — ровно тот текст,
 * который увидела бы она.
 *
 * Run: {@code ./gradlew run --args="browser-test [url]"}
 */
public final class BrowserTestCommand {

    private static final String DEFAULT_URL = "https://example.org/";

    private BrowserTestCommand() {}

    public static void run(Config config, String url) {
        Config.Browser b = config.browser();
        String target = url == null || url.isBlank() ? DEFAULT_URL : url.strip();

        System.out.println("=== Yuki Browser Test ===");
        System.out.println("Profile: " + b.profileFor().toAbsolutePath());
        System.out.println("Engine: " + b.engineName() + " (" + b.channel() + ")");
        System.out.println("Headless: " + b.headless());
        System.out.println("Viewport: " + b.viewportWidth() + "x" + b.viewportHeight());
        System.out.println("Target: " + target);
        System.out.println();

        try (Browser browser = new Browser(b)) {
            var humanInput = new HumanInput(RandomGenerator.getDefault());
            // человеку за консолью привычнее пиксели, поэтому здесь список и ввод — в них
            var tools = new BrowserTools(browser, humanInput, null,
                    Path.of("data/browser/bookmarks.md"), config.camera().gallery(), false, true);

            String seen = browser.onPage(page -> {
                page.navigate(target, new Page.NavigateOptions()
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                        .setTimeout(60_000));
                return page.url() + " — «" + page.title() + "»";
            });
            System.out.println("Browser started. Opened: " + seen);
            printHelp();

            Scanner scanner = new Scanner(System.in);
            while (scanner.hasNextLine()) {
                System.out.print("> ");
                String line = scanner.nextLine().trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\s+", 2);
                String cmd = parts[0].toLowerCase();
                String rest = parts.length > 1 ? parts[1].trim() : "";
                try {
                    if (cmd.equals("quit") || cmd.equals("q") || cmd.equals("exit") || cmd.equals("close")) {
                        return;
                    }
                    System.out.println(run(tools, cmd, rest));
                } catch (Exception e) {
                    System.out.println("Error: " + BrowserLoginCommand.rootMessage(e));
                }
            }
        } catch (RuntimeException e) {
            System.out.println("Browser error: " + BrowserLoginCommand.rootMessage(e));
        }
    }

    private static String run(BrowserTools tools, String cmd, String rest) {
        ObjectNode args = JsonNodeFactory.instance.objectNode();
        String[] words = rest.isEmpty() ? new String[0] : rest.split("\\s+", 2);
        switch (cmd) {
            case "help", "h" -> {
                printHelp();
                return "";
            }
            case "look", "snap", "s" -> { return call(tools, "browser_screenshot", args); }
            case "click", "c" -> {
                if (rest.isEmpty()) return "Usage: click <x> <y> | click ref <n>";
                if (words[0].equals("ref")) return call(tools, "browser_click", args.put("ref", Integer.parseInt(words[1])));
                String[] xy = rest.split("\\s+");
                return call(tools, "browser_click", args.put("x", Integer.parseInt(xy[0])).put("y", Integer.parseInt(xy[1])));
            }
            case "rclick" -> {
                String[] xy = rest.split("\\s+");
                return call(tools, "browser_click", args.put("x", Integer.parseInt(xy[0])).put("y", Integer.parseInt(xy[1])).put("button", "right"));
            }
            case "dbl" -> {
                String[] xy = rest.split("\\s+");
                return call(tools, "browser_click", args.put("x", Integer.parseInt(xy[0])).put("y", Integer.parseInt(xy[1])).put("double", true));
            }
            case "type", "t" -> { return call(tools, "browser_type", args.put("text", rest)); }
            case "key", "k" -> { return call(tools, "browser_key", args.put("key", rest)); }
            case "scroll" -> {
                String direction = words.length > 0 ? words[0] : "down";
                int amount = words.length > 1 ? Integer.parseInt(words[1]) : 600;
                return call(tools, "browser_scroll", args.put("direction", direction).put("amount", amount));
            }
            case "open", "o" -> { return call(tools, "browser_open", args.put("url", rest)); }
            case "back" -> { return call(tools, "browser_go", args.put("where", "back")); }
            case "forward" -> { return call(tools, "browser_go", args.put("where", "forward")); }
            case "reload" -> { return call(tools, "browser_go", args.put("where", "reload")); }
            case "tabs" -> { return call(tools, "browser_tabs", args); }
            case "tab" -> { return call(tools, "browser_tabs", args.put("action", "switch").put("tab", Integer.parseInt(rest))); }
            case "newtab", "nt" -> { return call(tools, "browser_tabs", args.put("action", "new").put("url", rest)); }
            case "closetab" -> { return call(tools, "browser_tabs", args.put("action", "close").put("tab", Integer.parseInt(rest))); }
            case "drag" -> {
                String[] n = rest.split("\\s+");
                return call(tools, "browser_drag", args.put("start_x", Integer.parseInt(n[0])).put("start_y", Integer.parseInt(n[1]))
                        .put("end_x", Integer.parseInt(n[2])).put("end_y", Integer.parseInt(n[3])));
            }
            case "hover" -> {
                String[] xy = rest.split("\\s+");
                return call(tools, "browser_hover", args.put("x", Integer.parseInt(xy[0])).put("y", Integer.parseInt(xy[1])));
            }
            case "find", "f" -> { return call(tools, "browser_find", args.put("text", rest)); }
            case "download", "dl" -> {
                String[] xy = rest.split("\\s+");
                return call(tools, "browser_download", args.put("x", Integer.parseInt(xy[0])).put("y", Integer.parseInt(xy[1])));
            }
            case "upload" -> {
                String[] n = rest.split("\\s+");
                args.put("filename", n[0]);
                if (n.length > 2) args.put("x", Integer.parseInt(n[1])).put("y", Integer.parseInt(n[2]));
                return call(tools, "browser_upload", args);
            }
            case "save", "shot" -> { return call(tools, "browser_save_screenshot", args); }
            case "info" -> { return call(tools, "browser_page_info", args); }
            case "wait" -> { return call(tools, "browser_wait", args.put("seconds", words.length > 0 ? Integer.parseInt(words[0]) : 3)); }
            case "bookmarks" -> { return call(tools, "browser_bookmarks", args); }
            default -> { return "Unknown command: " + cmd + ". Type 'help'."; }
        }
    }

    private static String call(BrowserTools tools, String name, ObjectNode args) {
        Tool tool = tools.tools().stream().filter(candidate -> candidate.name().equals(name)).findFirst().orElseThrow();
        return tool.call(args);
    }

    private static void printHelp() {
        System.out.println("Commands:");
        System.out.println("  look                       - look at the screen (what she sees)");
        System.out.println("  click <x> <y> | click ref <n> - click at a point or on a control");
        System.out.println("  rclick <x> <y> / dbl <x> <y>  - right click / double click");
        System.out.println("  type <text> / key <key>    - type text / press a key (Enter, ctrl+a)");
        System.out.println("  scroll [down|up] [px]      - scroll the page");
        System.out.println("  drag <sx> <sy> <ex> <ey>   - drag with the mouse");
        System.out.println("  open <url or query>        - address bar: an address or a search");
        System.out.println("  back / forward / reload    - browser arrows");
        System.out.println("  tabs / tab <n> / newtab [url] / closetab <n> - tabs");
        System.out.println("  find <text>                - find on page (Ctrl+F)");
        System.out.println("  download <x> <y> / upload <file> [x y] - files");
        System.out.println("  save                       - save a screenshot to the gallery");
        System.out.println("  info                       - console errors, failed requests, media");
        System.out.println("  wait [s]                   - wait and look again");
        System.out.println("  bookmarks                  - your bookmarks");
        System.out.println("  quit                       - exit");
    }
}
