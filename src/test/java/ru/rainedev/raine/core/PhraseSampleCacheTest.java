package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Выборка чужих фраз держится ради кэша промпта: если она меняется на каждом
 * моменте, провайдер не может переиспользовать префикс. Новые фразы сохраняются
 * сразу, а выборка обновляется после истечения окна.
 */
class PhraseSampleCacheTest {

    @Test
    void sampleIsStableBetweenCalls(@TempDir Path dir) {
        PhraseCollector collector = new PhraseCollector(dir.resolve("phrases.txt"), 1L);
        collector.observeText("бляяя какой кринж ахахаха");
        collector.observeText("ну ты и дурак конечно");
        collector.observeText("жиза просто пиздец");

        String first = collector.sample();
        String second = collector.sample();
        assertEquals(first, second, "одна и та же выборка, пока не истекло время");
        assertTrue(first.contains("- "), first);
    }

    @Test
    void newPhraseIsSavedWithoutReshufflingUntilExpiry(@TempDir Path dir) throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        Path file = dir.resolve("phrases.txt");
        PhraseCollector collector = new PhraseCollector(file, 1L, clock::get);
        collector.observeText("жиза просто пиздец");
        String before = collector.sample();

        collector.observeText("ору с этого момента ахахах");
        String after = collector.sample();

        assertEquals(before, after, "новая фраза не должна менять кэшируемый префикс");
        assertTrue(java.nio.file.Files.readString(file).contains("ору с этого момента"));
        clock.addAndGet(15 * 60 * 1000L);
        String refreshed = collector.sample();
        assertNotEquals(before, refreshed);
        assertTrue(refreshed.contains("ору с этого момента"), refreshed);
    }

    @Test
    void firstPhraseImmediatelyReplacesEmptySample(@TempDir Path dir) {
        PhraseCollector collector = new PhraseCollector(dir.resolve("phrases.txt"), 1L);
        assertEquals("", collector.sample());
        collector.observeText("жиза просто пиздец");
        assertTrue(collector.sample().contains("жиза просто пиздец"));
    }
}
