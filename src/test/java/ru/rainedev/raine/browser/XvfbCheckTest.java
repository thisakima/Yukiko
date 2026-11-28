package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Проверки перед запуском Xvfb раньше могли висеть вечно: вывод процесса не
 * вычитывался (буфер пайпа переполнялся), а ожидание шло без таймаута. Из-за
 * этого однажды встал весь поток браузера, а за ним и вся жизнь.
 */
class XvfbCheckTest {

    @Test
    @Timeout(20)
    void largeOutputDoesNotDeadlock() {
        // больше буфера пайпа (64 КБ): без вычитывания процесс заблокировался бы
        assertTrue(Browser.runCheck("head -c 300000 /dev/zero | tr '\\0' 'x'"),
                "вывод должен вычитываться, иначе процесс упрётся в буфер");
    }

    @Test
    @Timeout(20)
    void hangingCommandGivesUpInsteadOfBlockingForever() {
        Instant started = Instant.now();
        assertFalse(Browser.runCheck("sleep 60"), "зависшая команда не должна считаться успехом");
        assertTrue(Duration.between(started, Instant.now()).toSeconds() < 15,
                "ожидание обязано ограничиваться таймаутом");
    }

    @Test
    @Timeout(20)
    void successfulCommandIsRecognised() {
        assertTrue(Browser.runCheck("true"));
    }

    @Test
    @Timeout(20)
    void failingCommandIsNotSuccess() {
        assertFalse(Browser.runCheck("false"));
    }
}
