package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.core.Toolbox;

/**
 * Кэш префикса ломается, если системный промпт повторяется в запросе дважды
 * или если его начало меняется от вызова к вызову. Повтор был настоящей
 * ошибкой: LifeLoop уже кладёт system первым, а клиент добавлял его ещё раз.
 */
class PromptCachingTest {

    @Test
    void systemPromptIsSentExactlyOnce() {
        List<Message> messages = OpenAiCompatibleClient.buildMessages(
                "БОЛЬШОЙ СТАБИЛЬНЫЙ ХАРАКТЕР",
                List.of(Message.system("БОЛЬШОЙ СТАБИЛЬНЫЙ ХАРАКТЕР"),
                        Message.system("БОЛЬШОЙ СТАБИЛЬНЫЙ ХАРАКТЕР"), Message.user("привет")),
                true);

        long systems = messages.stream()
                .filter(message -> message.role() == Message.Role.SYSTEM)
                .count();
        assertEquals(1, systems, "системный промпт должен уходить ровно один раз: " + messages);
        assertEquals(Message.Role.SYSTEM, messages.getFirst().role());
        assertEquals("БОЛЬШОЙ СТАБИЛЬНЫЙ ХАРАКТЕР", messages.getFirst().content());
    }

    @Test
    void separatesMissingMetricsFromMissesAndRecognizesProviderAliases() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertTrue(mapper.readValue("{}", ChatResponse.Usage.class).cachedInputTokens().isEmpty());
        assertEquals(0L, mapper.readValue("{\"cached_tokens\":0}", ChatResponse.Usage.class).cachedInputTokens().orElseThrow());
        assertEquals(4096L, mapper.readValue("""
                {"prompt_tokens":4350,"prompt_cache_hit_tokens":4096,"prompt_tokens_details":{"cached_tokens":4096}}
                """, ChatResponse.Usage.class).cachedInputTokens().orElseThrow());
    }

    @Test
    void systemIsPrependedWhenHistoryHasNone() {
        List<Message> messages = OpenAiCompatibleClient.buildMessages(
                "ХАРАКТЕР", List.of(Message.user("привет")), false);

        assertEquals(Message.Role.SYSTEM, messages.getFirst().role());
        assertEquals("ХАРАКТЕР", messages.getFirst().content());
        assertEquals(2, messages.size());
    }

    @Test
    void stablePrefixIsIdenticalAcrossCalls() {
        List<Message> first = OpenAiCompatibleClient.buildMessages(
                "СТАБИЛЬНЫЙ", List.of(Message.system("СТАБИЛЬНЫЙ"), Message.user("раз")), true);
        List<Message> second = OpenAiCompatibleClient.buildMessages(
                "СТАБИЛЬНЫЙ", List.of(Message.system("СТАБИЛЬНЫЙ"), Message.user("два")), true);

        assertEquals(first.getFirst(), second.getFirst(),
                "префикс не должен меняться между запросами");
        assertTrue(first.getFirst().content().startsWith("СТАБИЛЬНЫЙ"));
    }

    @Test
    void changingChatContextDoesNotChangeTheSerializedSystemPrefixOrSession() {
        var client = new OpenAiCompatibleClient(new Config.Llm("http://example.invalid", "test", "", 0),
                new Config.Embedding("http://example.invalid", "", "test"),
                request -> { throw new AssertionError("body construction must not contact the endpoint"); }, ignored -> {});
        var tools = new Toolbox(Tool.simple("wait", "", args -> "waited")).asJson();
        var first = client.chatBody("Static instructions", List.of(Message.user("first context")), tools);
        var second = client.chatBody("Static instructions",
                List.of(Message.system("Static instructions"), Message.user("second context")), tools);
        assertEquals(first.path("messages").get(0).toString(), second.path("messages").get(0).toString());
        assertEquals(first.path("session_id"), second.path("session_id"));
        assertEquals(first.path("tools"), second.path("tools"));
        assertEquals(2, second.path("messages").size());
        assertEquals("second context", second.path("messages").get(1).path("content").asText());
    }
}
