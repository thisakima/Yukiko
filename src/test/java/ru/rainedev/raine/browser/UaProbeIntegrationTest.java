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
                page.navigate("https://accounts.google.com/signin");
                return page.evaluate("""
                    (() => {
                      const r = {
                        ua: navigator.userAgent,
                        webdriver: navigator.webdriver,
                        lang: navigator.language,
                        languages: JSON.stringify(navigator.languages),
                        platform: navigator.platform,
                        screen: screen.width + 'x' + screen.height,
                        win: innerWidth + 'x' + innerHeight,
                        tz: Intl.DateTimeFormat().resolvedOptions().timeZone,
                        webglVendor: (() => { try {
                          const c = document.createElement('canvas').getContext('webgl');
                          const e = c.getExtension('WEBGL_debug_renderer_info');
                          return String(c.getParameter(e.UNMASKED_VENDOR_WEBGL)) + ' / ' + String(c.getParameter(e.UNMASKED_RENDERER_WEBGL));
                        } catch(e){ return 'ERR'; } })(),
                        plugins: navigator.plugins.length,
                        chromeWindow: !!window.chrome,
                        automationKeys: Object.keys(window).filter(k => /playwright|__pw|juggler|marionette|__nightmare|domautomation/i.test(k)).join(',') || 'none',
                        fnNative: Function.prototype.toString.call(Function.prototype.bind).includes('[native code]'),
                        notifPerm: Notification ? Notification.permission : 'n/a'
                      };
                      return JSON.stringify(r);
                    })()""");
            });
            System.out.println("[UA] " + info);
        }
    }
}
