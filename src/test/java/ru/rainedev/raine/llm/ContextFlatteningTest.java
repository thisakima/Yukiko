package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Вспомогательные вызовы (память, дневник, пересказ) идут без описания
 * инструментов. Если отправить туда разговор как есть, вместе с assistant
 * tool_calls и tool-результатами, шлюз отвечает 400 «некорректный запрос».
 * Поэтому такой разговор разворачивается в обычный текст.
 */
class ContextFlatteningTest {

    private static Message assistantCall() {
        return new Message(Message.Role.ASSISTANT, "",
                List.of(new ToolCall("call_1", "function", new ToolCall.Function("open", "{}"))), null, null);
    }

    @Test
    void toolProtocolBecomesPlainText() {
        List<Message> history = List.of(
                Message.user("тебе написали"),
                assistantCall(),
                Message.toolResult("call_1", "You switched to the chat \"X\""),
                Message.user("ещё одно"),
                assistantCall(),
                Message.toolResult("call_1", "Message sent."));

        List<Message> flat = OpenAiCompatibleClient.flatten(history);

        assertTrue(flat.stream().noneMatch(m -> m.role() == Message.Role.TOOL),
                "tool-сообщений быть не должно");
        assertTrue(flat.stream().noneMatch(m -> !m.toolCallsOrEmpty().isEmpty()),
                "вызовов инструментов быть не должно");
        String all = String.join("\n", flat.stream().map(Message::content).toList());
        assertTrue(all.contains("You switched to the chat"), all);
        assertTrue(all.contains("Message sent."), all);
        assertTrue(all.contains("тебе написали"), all);
    }

    @Test
    void emptyAssistantThoughtsAreDropped() {
        List<Message> flat = OpenAiCompatibleClient.flatten(List.of(
                Message.assistant(""),
                Message.user("привет")));
        assertEquals(1, flat.size());
        assertEquals(Message.Role.USER, flat.getFirst().role());
        assertFalse(flat.getFirst().content().isBlank());
    }

    @Test
    void consecutiveUserMessagesAreMerged() {
        List<Message> flat = OpenAiCompatibleClient.flatten(List.of(
                Message.user("первое"),
                assistantCall(),
                Message.toolResult("call_1", "второе")));
        assertEquals(1, flat.size(), "подряд идущие реплики пользователя склеиваются");
        assertTrue(flat.getFirst().content().contains("первое"));
        assertTrue(flat.getFirst().content().contains("второе"));
    }

    @Test
    void assistantTextSurvives() {
        List<Message> flat = OpenAiCompatibleClient.flatten(List.of(
                Message.assistant("подумала"),
                Message.user("ок")));
        assertEquals(Message.Role.ASSISTANT, flat.getFirst().role());
        assertEquals("подумала", flat.getFirst().content());
    }
}
