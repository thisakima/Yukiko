package ru.rainedev.raine.browser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import ru.rainedev.raine.config.Config;

/**
 * Окно настоящего браузера для ручного входа — без автоматизации и без сборки
 * Playwright.
 * <p>
 * Почему не тем браузером, которым она пользуется: Playwright водит патченую
 * сборку Firefox, у которой в {@code application.ini} стоит
 * {@code CodeName=Nightly}. Google на ней отвечает «браузер может быть
 * небезопасным, войдите в другом». Системный Firefox — релизная сборка.
 * <p>
 * Профиль для входа отдельный ({@link Config.Browser#loginProfile()}): он не
 * совместим с её рабочим по версии, и трогать личный профиль человека тоже
 * нельзя. Поэтому вход переносится в её профиль куками — см. {@link CookieBridge}.
 */
public final class ManualWindow {

    /**
     * Семейство Firefox: у них куки лежат в открытой базе {@code cookies.sqlite},
     * которую можно прочитать. У Chrome и его форков база шифруется ключом из
     * связки ключей, и перенести вход оттуда заметно труднее.
     */
    private static final List<String> LOGIN_BROWSERS = List.of(
            "firefox", "firefox-esr", "librewolf", "waterfox", "floorp");

    private ManualWindow() {}

    /**
     * Открывает окно настоящего браузера на {@code url} и возвращает процесс.
     * Профиль — отдельный, для входа; окно видно на дисплее.
     */
    public static Process open(Config.Browser config, String url) throws IOException {
        Path binary = loginBinary(config);
        Path profile = config.loginProfile().toAbsolutePath();
        Files.createDirectories(profile);

        List<String> command = new ArrayList<>();
        command.add(binary.toString());
        if (isFirefox(binary)) {
            // -no-remote обязателен: иначе Firefox передаст адрес уже открытому
            // окну с чужим профилем, и вход сохранится «не туда»
            command.add("-no-remote");
            command.add("-profile");
            command.add(profile.toString());
        } else {
            command.add("--user-data-dir=" + profile);
            command.add("--no-first-run");
            command.add("--no-default-browser-check");
        }
        // URL приходит из модели: значение, начинающееся с «-», Firefox/Chrome
        // разберут как свои флаги (argv-инъекция). Разрешены только web-адреса
        String target = url == null ? "" : url.strip();
        String low = target.toLowerCase(java.util.Locale.ROOT);
        if (!low.startsWith("http://") && !low.startsWith("https://")) {
            throw new IllegalArgumentException("Only http/https URLs can be opened here: " + target);
        }
        command.add(target);
        return new ProcessBuilder(command).inheritIO().start();
    }

    /**
     * Чем открывать окно входа: браузер из настройки, иначе найденный в системе
     * Firefox, и только если его вовсе нет — тот, которым управляет Playwright
     * (с ним вход на некоторые сайты может не пройти).
     */
    public static Path loginBinary(Config.Browser config) {
        String configured = config.loginBinary();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.strip());
        }
        Path found = Programs.firstOf(LOGIN_BROWSERS);
        if (found != null) {
            return found;
        }
        return Browser.engineBinary(config);
    }

    /** Тот ли это браузер, с которого вход можно перенести куками. */
    public static boolean transfersCookies(Config.Browser config) {
        return isFirefox(loginBinary(config));
    }

    private static boolean isFirefox(Path binary) {
        String name = binary.getFileName().toString().toLowerCase();
        return name.contains("firefox") || name.contains("librewolf")
                || name.contains("waterfox") || name.contains("floorp");
    }
}
