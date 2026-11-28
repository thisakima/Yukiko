package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

/**
 * Снимок экрана — не текст, и в ответе инструмента ему места нет. Он едет
 * отдельным сообщением пользователя после результатов шага: так его принимают
 * все OpenAI-совместимые шлюзы, а протокол вызовов остаётся без изменений.
 */
class MessageAttachmentsTest {

    private static final byte[] SHOT = {1, 2, 3, 4};

    private static OpenAiCompatibleClient client() {
        return new OpenAiCompatibleClient(new Config.Llm("http://example.invalid", "test", "", 0),
                new Config.Embedding("http://example.invalid", "", "test"),
                request -> { throw new AssertionError("body construction must not contact the endpoint"); }, ignored -> {});
    }

    private static Message call(String id, String name, String arguments) {
        return new Message(Message.Role.ASSISTANT, null,
                List.of(new ToolCall(id, "function", new ToolCall.Function(name, arguments))), null, null);
    }

    /** Живой цикл всегда зовёт модель с инструментами — только так сохраняется протокол вызовов. */
    private static final com.fasterxml.jackson.databind.JsonNode TOOLS =
            new ru.rainedev.raine.core.Toolbox(ru.rainedev.raine.core.Tool.simple("wait", "", args -> "waited")).asJson();

    private static Message.Attachment shot() {
        return new Message.Attachment("image/jpeg", SHOT);
    }

    @Test
    void shotsFollowTheWholeStepAsOneUserMessage() {
        List<Message> history = List.of(
                Message.user("посмотри"),
                call("c1", "browser_click", "{\"x\":1,\"y\":2}"),
                Message.toolResult("c1", "Clicked (1, 2).\n<browser>…</browser>")
                        .withAttachments(List.of(new Message.Attachment("image/jpeg", SHOT, "the whole screen, 1280x800 px."))),
                Message.toolResult("c2", "Here is the screen.").withAttachments(List.of(shot())),
                Message.assistant("готово"));

        var messages = client().chatBody("Static", history, TOOLS).path("messages");

        assertEquals(7, messages.size(), messages.toString());
        assertEquals("system", messages.get(0).path("role").asText());
        assertEquals("Static", messages.get(0).path("content").asText());
        // сами реплики не изменились: текст, вызовы и их порядок как раньше
        assertEquals("assistant", messages.get(2).path("role").asText());
        assertFalse(messages.get(2).has("content"), "пустой текст ассистента уходит так же, как раньше — без поля");
        assertEquals("browser_click", messages.get(2).path("tool_calls").get(0).path("function").path("name").asText());
        assertEquals("tool", messages.get(3).path("role").asText());
        assertTrue(messages.get(3).path("content").isTextual(), "результат инструмента остаётся строкой");
        assertEquals("c1", messages.get(3).path("tool_call_id").asText());
        assertFalse(messages.get(3).toString().contains("image"), "внутрь tool-сообщения картинка не попадает");

        var images = messages.get(5);
        assertEquals("user", images.path("role").asText());
        var parts = images.path("content");
        assertEquals(5, parts.size(), parts.toString());
        String header = parts.get(0).path("text").asText();
        assertTrue(header.contains("how its coordinates are counted"), header);
        // каждая картинка идёт сразу за своей подписью: что это и какого она размера
        assertEquals("After c1 (Clicked (1, 2).). the whole screen, 1280x800 px.", parts.get(1).path("text").asText());
        assertEquals("data:image/jpeg;base64,AQIDBA==", parts.get(2).path("image_url").path("url").asText());
        assertEquals("After c2 (Here is the screen.). ", parts.get(3).path("text").asText());
        assertEquals("data:image/jpeg;base64,AQIDBA==", parts.get(4).path("image_url").path("url").asText());
        assertEquals("assistant", messages.get(6).path("role").asText());
    }

    @Test
    void shotsAtTheEndOfHistoryAreNotLost() {
        List<Message> history = List.of(call("c1", "browser_screenshot", "{}"),
                Message.toolResult("c1", "Screen.").withAttachments(List.of(shot())));
        var messages = client().chatBody("Static", history, TOOLS).path("messages");
        assertEquals(4, messages.size(), messages.toString());
        assertEquals("user", messages.get(3).path("role").asText());
        assertEquals(3, messages.get(3).path("content").size(), messages.get(3).path("content").toString());
    }

    @Test
    void plainConversationsAreUnchanged() {
        var messages = client().chatBody("Static", List.of(Message.user("привет")), TOOLS).path("messages");
        assertEquals("привет", messages.get(1).path("content").asText());
        assertEquals("Static", messages.get(0).path("content").asText());
    }

    @Test
    void providerAnswerStillReadsBack() throws Exception {
        var mapper = new ObjectMapper();
        ChatResponse parsed = mapper.readValue("""
                {"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                 "reasoning_content":"думаю",
                 "tool_calls":[{"id":"c9","type":"function","function":{"name":"browser_click","arguments":"{\\"x\\":5,\\"y\\":6}"}}]}}]}
                """, ChatResponse.class);
        Message answer = parsed.firstMessage().orElseThrow();
        assertEquals("browser_click", parsed.toolCalls().getFirst().name());
        assertEquals("думаю", answer.reasoningContent());
        assertTrue(answer.attachmentsOrEmpty().isEmpty());
    }

    @Test
    void transcriptKeepsThePlaceOfTheImageWithoutItsBytes() {
        var body = client().chatBody("Static",
                List.of(Message.toolResult("c1", "Screen.").withAttachments(List.of(shot()))), TOOLS);
        String saved = OpenAiCompatibleClient.withoutImageData(body).toString();
        assertTrue(saved.contains("[image omitted, "), saved);
        assertFalse(saved.contains("base64"), saved);
        assertTrue(body.toString().contains("base64"), "сам запрос改动 не затрагивает");
    }
}
