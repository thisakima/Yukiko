package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * Итог звонка становится событием её дня: с кем, сколько, о чём.
 * Текст — факт, а не приказ; проверяем, что расшифровка и участники на месте.
 */
class CallTranscriptTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void transcriptNamesBothSidesAndMentionsDuration() throws Exception {
        var turns = mapper.readTree("""
                [{"who":"caller","text":"привет, ты чего трубку не берёшь?"},
                 {"who":"raine","text":"да взяла я, руки заняты были"}]
                """);
        String text = RaineApp.callTranscriptNotification("Акима", 180, turns);

        assertTrue(text.contains("phone call with Акима"), text);
        assertTrue(text.contains("3 min"), text);
        assertTrue(text.contains("Акима: привет"), text);
        assertTrue(text.contains("you: да взяла я"), text);
        assertTrue(text.contains("This is part of your day"), text);
    }

    @Test
    void emptyCallIsStillAnEvent() throws Exception {
        String text = RaineApp.callTranscriptNotification("Акима", 5, mapper.readTree("[]"));
        assertTrue(text.contains("short and nothing much"), text);
        assertFalse(text.contains("Here is what was said"), text);
    }

    @Test
    void veryLongCallIsTrimmed() throws Exception {
        String longLine = "очень длинная реплика ".repeat(400);
        var turns = mapper.readTree(mapper.createArrayNode()
                .add(mapper.createObjectNode().put("who", "caller").put("text", longLine))
                .toString());
        String text = RaineApp.callTranscriptNotification("Акима", 3600, turns);
        assertTrue(text.length() < 6000, "расшифровка не должна раздувать контекст: " + text.length());
        assertTrue(text.contains("…"), text);
    }
}
