package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ToolCall;

class ToolboxArgumentsTest {
    @Test
    void invalidOrMissingArgumentsNeverExecuteAction() {
        AtomicInteger executed = new AtomicInteger();
        Toolbox box = new Toolbox(Tool.named("change")
                .requiredString("value", "new value")
                .build(args -> { executed.incrementAndGet(); return "ok"; }));
        for (String arguments : List.of("{", "null", "[]", "{}", "{\"value\":null}",
                "{\"value\":\"a\"} {}", "{\"value\":\"a\",\"value\":\"b\"}")) {
            var result = box.invoke(List.of(new ToolCall("id", "function", new ToolCall.Function("change", arguments))));
            assertTrue(result.getFirst().content().contains("Не получилось"));
        }
        assertEquals(0, executed.get());
        box.invoke(List.of(new ToolCall("id", "function", new ToolCall.Function("change", "{\"value\":\"\"}"))));
        assertEquals(1, executed.get());
    }

    @Test
    void scientificNotationDoesNotRoundTelegramIds() {
        Toolbox box = new Toolbox(Tool.named("lookup").requiredInteger("id", "")
                .build(args -> Long.toString(Numbers.longAt(args, "id", 0))));
        var call = new ToolCall("id", "function", new ToolCall.Function("lookup", "{\"id\":9.007199254740993e15}"));
        assertEquals("9007199254740993", box.invoke(List.of(call)).getFirst().content());
    }

    @Test
    void malformedOptionsCannotSilentlyTriggerDefaultActions() {
        var box = new Toolbox(Tool.named("change").optionalBoolean("notify", "")
                .requiredIntegerArray("ids", "")
                .build(args -> args.path("notify").asBoolean() + ":" + args.path("ids").get(0).asLong()));
        for (String invalid : List.of("{\"ids\":[1],\"notfy\":true}", "{\"ids\":[1],\"notify\":\"maybe\"}",
                "{\"ids\":[1.5]}", "{\"ids\":1}", "{\"ids\":[1],\"notify\":null}")) {
            assertTrue(box.invoke(List.of(call(invalid))).getFirst().content().contains("Не получилось"), invalid);
        }
        assertEquals("true:9007199254740993", box.invoke(List.of(
                call("{\"ids\":[9.007199254740993e15],\"notify\":\"true\"}"))).getFirst().content());
    }

    private static ToolCall call(String arguments) {
        return new ToolCall("id", "function", new ToolCall.Function("change", arguments));
    }
}
