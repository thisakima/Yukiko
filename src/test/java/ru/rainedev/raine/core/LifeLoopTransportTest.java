package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

class LifeLoopTransportTest {
    @Test
    void resumedTransportReconsidersInterruptedNoticeWithoutReplayingStaleAction() throws Exception {
        AtomicBoolean ready = new AtomicBoolean(true);
        AtomicLong generation = new AtomicLong(1);
        AtomicInteger staleActions = new AtomicInteger(), handled = new AtomicInteger();
        CountDownLatch offlineDecision = new CountDownLatch(1), handledAfterReconnect = new CountDownLatch(1);
        var notice = new Notification("<notification chat_id=\"1\">\nAn incoming message");
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[] {1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                boolean hasNotice = history.stream().anyMatch(m -> m.content() != null && m.content().contains(notice.text()));
                if (generation.get() == 1) {
                    assertTrue(hasNotice);
                    ready.set(false);
                    generation.incrementAndGet();
                    return answer("stale", "{}");
                }
                if (!ready.get()) {
                    assertFalse(hasNotice);
                    offlineDecision.countDown();
                    return answer("wait", "{\"minutes\":60}");
                }
                assertTrue(hasNotice);
                return answer("wait", "{\"minutes\":60}");
            }
        };
        var loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, null,
                () -> new Toolbox(Tool.simple("stale", "", args -> { staleActions.incrementAndGet(); return "ran"; })));
        loop.transport(ready::get, generation::get, ignored -> {}, () -> "", () -> {});
        loop.onNotificationHandled(n -> {
            handled.incrementAndGet();
            if (ready.get()) handledAfterReconnect.countDown();
        });
        loop.submit(notice);
        try {
            loop.start();
            assertTrue(offlineDecision.await(3, TimeUnit.SECONDS));
            assertEquals(0, handled.get());
            generation.incrementAndGet();
            ready.set(true);
            assertTrue(handledAfterReconnect.await(3, TimeUnit.SECONDS), "Reconnect should end a long wait");
            assertEquals(1, handled.get());
            assertEquals(0, staleActions.get());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    private static ChatResponse answer(String tool, String args) {
        var call = new ToolCall("1", "function", new ToolCall.Function(tool, args));
        var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
        return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
    }

    @Test
    void offlineToolsWorkAndReconnectRunsAfterTransportBecomesReady() throws Exception {
        CountDownLatch offlineAction = new CountDownLatch(1);
        CountDownLatch reconnected = new CountDownLatch(1);
        AtomicBoolean ready = new AtomicBoolean(false);
        AtomicLong generation = new AtomicLong(1);
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[] {1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                var call = new ToolCall("1", "function", new ToolCall.Function("local", "{}"));
                var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        LifeLoop loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, null,
                () -> new Toolbox(Tool.simple("local", "", args -> { offlineAction.countDown(); return "ok"; })));
        loop.transport(ready::get, generation::get, ignored -> {}, () -> "", reconnected::countDown);
        try {
            loop.start();
            assertTrue(offlineAction.await(3, TimeUnit.SECONDS), "offline local tool did not run");
            ready.set(true);
            loop.submit(new Notification("wake", new Toolbox()));
            assertTrue(reconnected.await(3, TimeUnit.SECONDS), "reconnect was skipped");
        } finally {
            loop.stop();
            loop.awaitStopped(Duration.ofSeconds(3));
        }
    }
}
