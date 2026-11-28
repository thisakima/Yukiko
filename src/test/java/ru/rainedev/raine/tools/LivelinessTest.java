package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

class LivelinessTest {

    private final Random random = new Random(42);

    @Test
    void typingSpeedIsHumanNotSluggish() {
        // около десяти знаков в секунду: короткая реплика набирается за пару
        // секунд, а не за десять
        TypingRhythm rhythm = new TypingRhythm(random);
        Instant now = Instant.now();
        Duration shortMessage = rhythm.delayFor(20);

        assertTrue(shortMessage.toMillis() > 800 && shortMessage.toMillis() < 3000,
                "двадцать знаков должны набираться пару секунд, вышло: " + shortMessage.toMillis() + " мс");
    }

    @Test
    void longerMessageTakesLongerToType() {
        TypingRhythm rhythm = new TypingRhythm(random);

        Duration shortText = rhythm.delayFor(10);
        Duration longText = rhythm.delayFor(200);

        assertTrue(longText.compareTo(shortText) > 0, shortText + " против " + longText);
    }

    @Test
    void delayIsTypingNotPondering() {
        TypingRhythm rhythm = new TypingRhythm(random);

        // пауза изображает набор текста, а не задумчивость
        assertTrue(rhythm.delayFor(50).compareTo(Duration.ofSeconds(7)) < 0);
    }

    @Test
    void delayIsCappedForVeryLongMessages() {
        TypingRhythm rhythm = new TypingRhythm(random);
        Instant now = Instant.now();

        rhythm.delayFor(1);

        assertTrue(rhythm.delayFor(100_000).compareTo(Duration.ofSeconds(7)) < 0);
    }

    /** Похожесть задаётся вручную: одинаковый текст — одинаковый вектор. */
    private record VectorsByText(Map<String, double[]> vectors) implements LlmClient {
    @Override public String modelName() { return "test-model"; }
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            throw new UnsupportedOperationException();
        }

        @Override
        public double[] embedding(String input) {
            return vectors.getOrDefault(input, new double[] {0, 0, 1});
        }
    }

}
