package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.*;

import com.microsoft.playwright.Route;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;

@EnabledIfEnvironmentVariable(named = "RAINE_TEST_BROWSER", matches = "1")
class BrowserWatchTest {
    @Test
    void capturesAudioAndConsecutiveFramesAndResumes(@TempDir Path dir) throws Exception {
        var config = new Config.Browser(true, true, "firefox", "firefox", dir, "en-US", "UTC", 800, 600, "", "", 0);
        try (var browser = new Browser(config)) {
            browser.onContext(context -> {
                context.route("https://watch.invalid/**", route -> route.fulfill(
                        new Route.FulfillOptions().setContentType("text/html").setBody("<video controls width=400 height=250></video>")));
                return null;
            });
            browser.onPage(page -> {
                page.navigate("https://watch.invalid/");
                page.evaluate("""
                        async () => {
                          const audio = new AudioContext(), dest = audio.createMediaStreamDestination();
                          const oscillator = audio.createOscillator(); oscillator.connect(dest); oscillator.start();
                          const canvas = document.createElement('canvas'); canvas.width = 320; canvas.height = 200;
                          canvas.getContext('2d').fillRect(0, 0, 320, 200);
                          const stream = canvas.captureStream(10);
                          stream.addTrack(dest.stream.getAudioTracks()[0]);
                          const v = document.querySelector('video'); v.srcObject = stream; await v.play();
                        }
                        """);
                return null;
            });
            var first = browser.onPage(page -> BrowserWatch.capture(page, 2));
            assertFalse(first.shots().isEmpty());
            assertNotNull(first.audio(), first.status());
            assertTrue(first.audio().length > 500, first.status());
            String header = new String(first.audio(), 0, Math.min(4, first.audio().length), StandardCharsets.ISO_8859_1);
            if (first.audioType().startsWith("audio/wav")) {
                assertEquals("RIFF", header);
                assertTrue(ru.rainedev.raine.speech.Sound.wav(first.audio(), 16000).length > 1000);
            } else if (first.audioType().startsWith("audio/ogg")) {
                assertEquals("OggS", header);
            } else {
                assertEquals(0x1a, first.audio()[0] & 0xff, "WebM EBML header");
                assertEquals(0x45, first.audio()[1] & 0xff, "WebM EBML header");
            }
            assertTrue(first.to() > first.from(), first.to() + " " + first.status());
            assertEquals(Boolean.TRUE, browser.onPage(page -> page.evaluate("document.querySelector('video').paused")));
            var next = browser.onPage(page -> BrowserWatch.capture(page, 2));
            assertNotNull(next.audio(), next.status());
            assertTrue(Math.abs(next.from() - first.to()) < .3, first.to() + " -> " + next.from());
        }
    }
}
