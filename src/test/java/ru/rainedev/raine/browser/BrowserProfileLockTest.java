package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Лок упавшего браузера — частая причина «запустила и зависла»: Firefox видит
 * ссылку на мёртвый PID и ждёт. Мёртвый лок снимаем, живой — честно называем.
 */
class BrowserProfileLockTest {

    @Test
    void removesLockPointingAtDeadProcess() throws Exception {
        Path profile = Files.createTempDirectory("raine-profile-stale");
        Path lock = profile.resolve("lock");
        Path parent = profile.resolve(".parentlock");
        Files.createSymbolicLink(lock, Path.of("127.0.1.1:+999999999"));
        Files.createFile(parent);

        Browser.prepareProfile(profile);

        assertFalse(Files.exists(lock), "мёртвый лок должен быть снят");
        assertFalse(Files.exists(parent), "parentlock мёртвого браузера тоже");
    }

    @Test
    void refusesProfileHeldByLiveProcess() throws Exception {
        Path profile = Files.createTempDirectory("raine-profile-live");
        long pid = ProcessHandle.current().pid();
        Files.createSymbolicLink(profile.resolve("lock"), Path.of("127.0.1.1:+" + pid));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> Browser.prepareProfile(profile));
        assertTrue(error.getMessage().contains(String.valueOf(pid)), error.getMessage());
    }

    @Test
    void leavesRegularFilesAlone() throws Exception {
        Path profile = Files.createTempDirectory("raine-profile-regular");
        Path lock = profile.resolve("lock");
        Files.writeString(lock, "not a symlink");

        Browser.prepareProfile(profile);

        assertTrue(Files.exists(lock), "обычный файл не трогаем — он может быть чужим");
    }

    @Test
    void removesStaleChromiumSingletonLock() throws Exception {
        Path profile = Files.createTempDirectory("raine-profile-chromium");
        Path lock = profile.resolve("SingletonLock");
        Files.createSymbolicLink(lock, Path.of("hostname-999999999"));

        Browser.prepareProfile(profile);

        assertFalse(Files.exists(lock), "мёртвый SingletonLock должен быть снят");
    }
}
