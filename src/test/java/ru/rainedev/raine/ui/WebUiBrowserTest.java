package ru.rainedev.raine.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.core.Mood;
import ru.rainedev.raine.core.Surroundings;

@EnabledIfEnvironmentVariable(named = "RAINE_TEST_BROWSER", matches = "1")
class WebUiBrowserTest {
    @Test
    void loadsAllTabsAndShowsUpdatedProfileInChromium(@TempDir Path temp) throws Exception {
        Instant now = Instant.parse("2026-11-24T10:20:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var around = new Surroundings(true, 0, 0);
        around.reportScene("библиотека", "читает", now.minusSeconds(30), Duration.ofMinutes(60));
        Path log = temp.resolve("raine.log");
        Files.writeString(log, "2026-11-24 10:18:00 INFO  Runner - Цикл запущен\n"
                + "2026-11-24 10:19:00 WARN  Network - Повтор подключения\n"
                + "2026-11-24 10:20:00 ERROR Runner - Сбой запроса\n\tat Runner.run(Runner.java:42)\n");
        AtomicReference<Path> avatar = new AtomicReference<>(image(temp, "first.png", 0xff8aad));
        Path nextAvatar = image(temp, "second.png", 0x8aadff);
        try (WebUi ui = WebUi.localPreview(log, temp, clock).surroundings(around)
                .mood(new Mood(new java.util.Random(1))).avatar(() -> Optional.ofNullable(avatar.get()));
             Playwright playwright = Playwright.create(); Browser browser = playwright.chromium().launch()) {
            Page page = browser.newPage(new Browser.NewPageOptions().setViewportSize(1280, 900));
            page.setDefaultTimeout(5000);
            var jsErrors = new ArrayList<String>();
            page.onPageError(jsErrors::add);
            page.onConsoleMessage(message -> { if (message.type().equals("error")) jsErrors.add(message.text()); });
            page.navigate("http://127.0.0.1:" + ui.port());
            assertThat(page.locator("#hero-context")).containsText("читает");
            assertThat(page.locator("#avatar")).isVisible();
            page.waitForFunction("document.querySelector('#avatar').naturalWidth > 0");
            String initial = page.locator("#avatar").getAttribute("src");
            screenshot(page, "home");

            page.locator("nav a[href='/dashboard']").click();
            assertThat(page.locator("#context")).containsText("библиотека");
            assertThat(page.locator(".schedule-list .current")).containsText("09:00–15:30");
            screenshot(page, "state");
            page.locator("nav a[href='/thoughts']").click();
            assertThat(page.locator("#working-memory")).containsText("пока нет записей");
            page.locator("nav a[href='/relationships']").click();
            assertThat(page.locator("#people")).containsText("пока нет");
            page.locator("nav a[href='/stats']").click();
            assertThat(page.locator("#activity-total")).containsText("Всего:");
            assertFalse(page.locator("nav").innerText().contains("Токены"));
            page.locator("nav a[href='/logs']").click();
            assertThat(page.locator("#logs .log-row")).hasCount(3);
            screenshot(page, "logs");
            page.locator("#log-level").selectOption("ERROR");
            assertThat(page.locator("#logs .log-row")).hasCount(1);
            page.locator(".log-row summary").click();
            assertThat(page.locator(".log-row pre")).containsText("Runner.java:42");
            page.locator("#log-query").fill("не найдено");
            assertThat(page.locator("#logs")).containsText("Нет записей по этим фильтрам");

            avatar.set(nextAvatar);
            page.locator("nav a[href='/']").click();
            assertThat(page.locator("#avatar")).not().hasAttribute("src", initial);
            page.waitForFunction("document.querySelector('#avatar').naturalWidth > 0");
            page.setViewportSize(390, 844);
            screenshot(page, "mobile");
            assertTrue((Boolean) page.evaluate("document.documentElement.scrollWidth <= innerWidth"));
            assertTrue(jsErrors.isEmpty(), jsErrors.toString());
        }
    }

    private static Path image(Path temp, String name, int color) throws Exception {
        var image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(new java.awt.Color(0x322746));
            graphics.fillRect(0, 0, 256, 256);
            graphics.setColor(new java.awt.Color(color));
            graphics.fillOval(47, 47, 162, 162);
        } finally { graphics.dispose(); }
        Path output = temp.resolve(name);
        ImageIO.write(image, "png", output.toFile());
        return output;
    }

    private static void screenshot(Page page, String name) {
        String directory = System.getenv("RAINE_TEST_SCREENSHOTS");
        if (directory != null) page.screenshot(new Page.ScreenshotOptions().setPath(Path.of(directory, "raine-" + name + ".png")));
    }
}
