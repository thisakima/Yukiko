package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

/**
 * В конфиге часто стоит чат-модель, а /audio/transcriptions её не знает и
 * отвечает «model unavailable». Тогда должен сработать whisper-1.
 */
class SpeechModelFallbackTest {

    private static Config.Hearing hearing(String model) {
        return new Config.Hearing(true, "http://localhost/v1", "key", model, "ru");
    }

    @Test
    void chatModelIsFollowedByWhisper() {
        var models = new SpeechToText(hearing("google/gemini-3.8-flash")).models();
        assertEquals("google/gemini-3.8-flash", models.get(0));
        assertTrue(models.contains("whisper-1"), models.toString());
    }

    @Test
    void blankModelFallsBackToWhisperOnly() {
        var models = new SpeechToText(hearing("")).models();
        assertEquals("whisper-1", models.get(0));
    }

    @Test
    void whisperIsNotDuplicated() {
        var models = new SpeechToText(hearing("whisper-1")).models();
        assertEquals(1, models.stream().filter("whisper-1"::equals).count(), models.toString());
        assertEquals("whisper-1", models.get(0));
    }
}
