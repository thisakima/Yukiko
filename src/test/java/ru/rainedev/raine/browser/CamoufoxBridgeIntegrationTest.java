package ru.rainedev.raine.browser;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;
import java.nio.file.Path;

/** Живая проверка: мост поднимается, navigate/text работают, fingerprint недетектируем. */
@Tag("integration")
class CamoufoxBridgeIntegrationTest {
    @Test
    void bridgeWorks() {
        var config = Config.load();
        var bridge = ru.rainedev.raine.browser.CamoufoxBridge.connectOrLaunch(
                Path.of("venv_calls/bin/python"), Path.of("firefox_bridge.py"), true);
        org.junit.jupiter.api.Assertions.assertNotNull(bridge, "Мост не поднялся — см. logs/camoufox-bridge.log");
        try {
            String nav = bridge.navigate("https://accounts.google.com/signin");
            System.out.println("[GOOGLE] " + nav);
            String text = bridge.text();
            org.junit.jupiter.api.Assertions.assertFalse(text.contains("небезопасн"), "Google показывает 'браузер небезопасен'");
            System.out.println("[GOOGLE TEXT] " + text.substring(0, Math.min(120, text.length())).replace('\n', ' '));
            bridge.navigate("https://www.tiktok.com/@this_akimaa");
            try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
            String tiktok = bridge.text();
            System.out.println("[TIKTOK] " + tiktok.substring(0, Math.min(200, tiktok.length())).replace('\n', ' '));
            String fp = bridge.evalJs("JSON.stringify({wd: navigator.webdriver, ua: navigator.userAgent.substring(0,50)})");
            System.out.println("[FP] " + fp);
            org.junit.jupiter.api.Assertions.assertTrue(fp.contains(":false"), "webdriver не скрыт: " + fp);
        } finally {
            bridge.close();
        }
    }
}
