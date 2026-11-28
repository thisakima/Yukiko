package ru.rainedev.raine.browser;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

/** Prints the live fingerprint the browser presents to sites. */
@Tag("integration")
class UaProbeIntegrationTest {
    @Test
    void printFingerprint() {
        var b = Config.load().browser();
        try (var browser = new Browser(b)) {
            Object info = browser.onPage(page -> {
                page.navigate("https://www.tiktok.com/login");
                return page.evaluate("""
                    JSON.stringify({
                      ua: navigator.userAgent,
                      webdriver: navigator.webdriver,
                      lang: navigator.language,
                      platform: navigator.platform,
                      screen: screen.width + 'x' + screen.height,
                      win: innerWidth + 'x' + innerHeight,
                      tz: Intl.DateTimeFormat().resolvedOptions().timeZone,
                      brands: navigator.userAgentData ? JSON.stringify(navigator.userAgentData.brands) : 'none',
                      title: document.title.substring(0, 60),
                      hasCaptcha: !!document.querySelector('iframe[src*=captcha], [class*=captcha], [data-e2e*=verify], #captcha_container, .verify-wrap'), bodyText: document.body ? document.body.innerText.substring(0,120) : ''
                    })""");
            });
            System.out.println("[UA] " + info);
        }
    }
}
