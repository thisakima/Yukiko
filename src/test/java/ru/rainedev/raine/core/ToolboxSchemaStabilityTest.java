package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Схема инструментов — часть кэшируемого префикса запроса к модели. Если она
 * меняется от шага к шагу (например, потому что открылся чат), провайдер
 * считает весь префикс новым и кэш подсказки сгорает целиком.
 */
class ToolboxSchemaStabilityTest {

    private static List<String> names(ArrayNode schema) {
        List<String> out = new ArrayList<>();
        schema.forEach(tool -> out.add(tool.path("function").path("name").asText()));
        return out;
    }

    @Test
    void unavailableChatToolsStayInTheSchema() {
        AtomicBoolean open = new AtomicBoolean(false);
        Toolbox tools = new Toolbox(Tool.simple("base", "base", args -> "ok"));
        tools.add(Tool.simple("send_telegram_message", "send", args -> "ok").inScope(open::get));

        ArrayNode schema = tools.asJson();
        assertTrue(names(schema).contains("send_telegram_message"),
                "схема должна оставаться неизменной, даже когда инструмент недоступен");
        assertFalse(tools.names().contains("send_telegram_message"),
                "но вызвать его всё равно нельзя");
    }

    @Test
    void openingAndClosingAChatDoesNotChangeTheToolOrder() {
        AtomicBoolean open = new AtomicBoolean(false);
        Toolbox tools = new Toolbox(Tool.simple("base", "base", args -> "ok"));
        tools.add(Tool.simple("alpha", "a", args -> "ok").inScope(open::get));
        tools.add(Tool.simple("beta", "b", args -> "ok").inScope(open::get));

        List<String> closed = names(tools.asJson());
        open.set(true);
        List<String> opened = names(tools.asJson());

        assertEquals(closed, opened, "открытие чата не должно переставлять инструменты");
    }

    @Test
    void replacingAPlaceholderKeepsItsPosition() {
        AtomicBoolean open = new AtomicBoolean(false);
        Toolbox tools = new Toolbox(Tool.simple("base", "base", args -> "ok"));
        tools.add(Tool.simple("alpha", "a", args -> "ok").inScope(open::get));
        tools.add(Tool.simple("beta", "b", args -> "ok").inScope(open::get));

        List<String> before = names(tools.asJson());
        open.set(true);
        tools.add(Tool.simple("alpha", "a", args -> "ok").inScope(open::get));
        tools.add(Tool.simple("beta", "b", args -> "ok").inScope(open::get));

        assertEquals(before, names(tools.asJson()));
    }

    @Test
    void unavailablePlaceholderCannotReplaceAlwaysAvailableSchema() {
        Toolbox tools = new Toolbox(Tool.named("action").describedAs("always")
                .requiredString("value", "value").build(args -> "always"));
        tools.add(Tool.named("action").describedAs("placeholder")
                .build(args -> "wrong").inScope(() -> false));
        var function = tools.asJson().get(0).path("function");
        assertEquals("always", function.path("description").asText());
        assertTrue(function.path("parameters").path("properties").has("value"));
        assertTrue(tools.names().contains("action"));
    }

    @Test
    void chatActivationDoesNotChangeAlwaysAvailableSchema() {
        AtomicBoolean open = new AtomicBoolean(false);
        Toolbox tools = new Toolbox(Tool.named("action").describedAs("always")
                .requiredString("value", "value").build(args -> "always"));
        tools.add(Tool.named("action").describedAs("chat")
                .build(args -> "chat").inScope(open::get));
        var before = tools.asJson().deepCopy();
        open.set(true);
        assertEquals(before, tools.asJson());
        var call = new ToolCall("1", "function", new ToolCall.Function("action", "{\"value\":\"ok\"}"));
        assertEquals("always", tools.invoke(List.of(call)).getFirst().content(),
                "исполнение должно совпадать с объявленной схемой даже при активном scoped-инструменте");
    }
}
