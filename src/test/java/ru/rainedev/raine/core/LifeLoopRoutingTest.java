package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

class LifeLoopRoutingTest {
    @Test
    void sameNamedNotificationActionsSelectTheirOwnChats() {
        Toolbox tools = new Toolbox();
        var bindings = LifeLoop.attachNotificationTools(List.of(
                new Notification("first", new Toolbox(Tool.simple("open", "first", args -> "chat A"))),
                new Notification("second", new Toolbox(Tool.simple("open", "second", args -> "chat B")))), tools);

        assertFalse(tools.names().contains("open"));
        var first = call(bindings.get(0).getFirst().substring(1), "{}");
        var second = call(bindings.get(1).getFirst().substring(1), "{}");
        assertEquals(List.of("chat A", "chat B"), tools.invoke(List.of(first, second))
                .stream().map(Message::content).toList());
    }

    @Test
    void switchingToReadOnlyChatRemovesPreviousChatSendAction() {
        AtomicInteger current = new AtomicInteger(1);
        AtomicInteger sent = new AtomicInteger();
        Toolbox tools = new Toolbox(Tool.simple("open_channel", "", args -> {
            current.set(2);
            return "read-only channel";
        }));
        tools.add(Tool.simple("send", "", args -> {
            sent.incrementAndGet();
            return "sent";
        }).inScope(() -> current.get() == 1));

        assertTrue(tools.names().contains("send"));
        var results = tools.invoke(List.of(call("open_channel", "{}"), call("send", "{}")));
        assertEquals(0, sent.get());
        assertFalse(tools.names().contains("send"));
        assertTrue(results.getLast().content().contains("недоступен"));
    }

    @Test
    void batchCannotSendInAnotherChatAfterSwitchingScope() {
        AtomicInteger current = new AtomicInteger(1);
        Toolbox tools = new Toolbox(Tool.named("switch_chat").buildContextual((args, publish) -> {
            current.set(2);
            publish.accept(Tool.simple("send", "", ignored -> "sent to B").inScope(() -> current.get() == 2));
            return "B is open";
        }));
        tools.add(Tool.simple("send", "", args -> "sent to A").inScope(() -> current.get() == 1));

        var results = tools.invoke(List.of(call("switch_chat", "{}"), call("send", "{}")));
        assertTrue(results.getLast().content().contains("контекст изменился"));
        assertEquals("sent to B", tools.invoke(List.of(call("send", "{}"))).getFirst().content());
    }

    @Test
    void malformedWaitDoesNotEndMomentAndSuccessfulWaitSkipsLaterActions() throws Exception {
        AtomicInteger steps = new AtomicInteger();
        AtomicInteger actions = new AtomicInteger();
        CountDownLatch ended = new CountDownLatch(1);
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                var calls = switch (steps.incrementAndGet()) {
                    case 1 -> List.of(call("wait", "{"));
                    case 2 -> List.of(call("wait", "{\"minutes\":1.5}"));
                    default -> List.of(call("wait", "{\"minutes\":60}"), call("send", "{}"));
                };
                var message = new Message(Message.Role.ASSISTANT, null, calls, null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        LifeLoop loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, null,
                () -> new Toolbox(Tool.simple("send", "", args -> {
                    actions.incrementAndGet();
                    return "sent";
                })));
        loop.onMomentEnded(ended::countDown);
        try {
            loop.start();
            assertTrue(ended.await(3, TimeUnit.SECONDS), "moment without notifications did not finish");
            assertEquals(3, steps.get());
            assertEquals(0, actions.get());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    @Test
    void momentCleanupRunsAfterModelFailureWithoutIncomingNotifications() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        AtomicInteger openedChats = new AtomicInteger();
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                if (openedChats.get() != 0) throw new IllegalStateException("model unavailable");
                var message = new Message(Message.Role.ASSISTANT, null,
                        List.of(call("open_chat", "{}")), null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        LifeLoop loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, null,
                () -> new Toolbox(Tool.simple("open_chat", "", args -> {
                    openedChats.incrementAndGet();
                    return "opened";
                })));
        loop.onMomentEnded(() -> {
            openedChats.set(0);
            ended.countDown();
        });
        try {
            loop.start();
            assertTrue(ended.await(3, TimeUnit.SECONDS), "failed moment did not release its resources");
            assertEquals(0, openedChats.get());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    @Test
    void reminderWakesAWaitingMomentWithoutNewTelegramMessages() throws Exception {
        java.util.concurrent.atomic.AtomicLong deadline = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        CountDownLatch reminderSeen = new CountDownLatch(1);
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                if (history.stream().anyMatch(message -> message.content() != null && message.content().contains("test reminder"))) {
                    reminderSeen.countDown();
                } else deadline.compareAndSet(Long.MAX_VALUE, System.currentTimeMillis() + 100);
                var message = new Message(Message.Role.ASSISTANT, null,
                        List.of(call("wait", "{\"minutes\":60}")), null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        LifeLoop loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, null, Toolbox::new);
        loop.nextReminderMillis(() -> deadline.get() - System.currentTimeMillis());
        loop.reminders(() -> deadline.get() <= System.currentTimeMillis() && reminderSeen.getCount() != 0
                ? List.of(new Notification("test reminder")) : List.of());
        try {
            loop.start();
            assertTrue(reminderSeen.await(3, TimeUnit.SECONDS), "A one-hour wait must not delay an earlier reminder");
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    @Test
    void everyBrowserStepUsesTheMainModelAndTruncatedActionsDoNotRun() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        AtomicInteger steps = new AtomicInteger(), clicks = new AtomicInteger();
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                return switch (steps.incrementAndGet()) {
                    case 1 -> answer(call("browser_open", "{}"), "tool_calls");
                    case 2 -> answer(call("browser_click", "{}"), "length");
                    default -> answer(call("wait", "{\"minutes\":60}"), "tool_calls");
                };
            }
            private ChatResponse answer(ToolCall call, String finishReason) {
                var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, finishReason)), null);
            }
        };
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, null,
                () -> new Toolbox(Tool.simple("browser_open", "", args -> "opened"),
                        Tool.simple("browser_click", "", args -> { clicks.incrementAndGet(); return "clicked"; })));
        loop.onMomentEnded(ended::countDown);
        try {
            loop.start();
            assertTrue(ended.await(3, TimeUnit.SECONDS));
            assertEquals(3, steps.get(), "браузерные шаги должны идти в основную модель без урезания");
            assertEquals(0, clicks.get(), "обрезанный вызов не должен выполняться");
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    @Test
    void hittingContextLimitContinuesAnActivityWithoutAnIncomingMessage() throws Exception {
        CountDownLatch continued = new CountDownLatch(1);
        var saved = new java.util.concurrent.atomic.AtomicReference<List<Message>>();
        AtomicInteger steps = new AtomicInteger();
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                boolean starting = steps.getAndIncrement() == 0;
                if (!starting) {
                    assertTrue(history.stream().anyMatch(m -> m.content() != null
                            && m.content().startsWith("Recent activity") && m.content().contains("Field guide")));
                    assertFalse(history.stream().anyMatch(m -> m.role() == Message.Role.TOOL));
                    continued.countDown();
                }
                var next = starting ? call("browser_open", "{}") : call("wait", "{\"minutes\":60}");
                var message = new Message(Message.Role.ASSISTANT, null, List.of(next), null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        var loop = new LifeLoop(model, () -> "system", 200, null, null, null, null, null,
                () -> new Toolbox(Tool.simple("browser_open", "", args -> "Field guide\n" + "page text ".repeat(90))));
        loop.onContextOverflow(() -> {
            saved.set(loop.context());
            loop.clearContext();
        });
        try {
            loop.start();
            assertTrue(continued.await(3, TimeUnit.SECONDS), "A context rollover should continue without the idle delay");
            assertNotNull(saved.get(), "A few large messages must still trigger memory saving");
            assertEquals(2, saved.get().size());
            assertTrue(saved.get().getLast().content().startsWith("Field guide"));
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    private static ToolCall call(String name, String arguments) {
        return new ToolCall(name + arguments, "function", new ToolCall.Function(name, arguments));
    }
}
