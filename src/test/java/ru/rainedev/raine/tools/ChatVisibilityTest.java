package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.*;

import it.tdlight.jni.TdApi;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.telegram.TelegramActions;

class ChatVisibilityTest {
    @Test
    void forumReplyStartsTypingBeforeSendingAndClearsTheSameTopic() {
        var reply = message(-100, 500, false);
        reply.topicId = new TdApi.MessageTopicForum(27);
        var arguments = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("reply_to_message_id", "500");
        var topic = MessageTarget.resolve(arguments, -100, id -> java.util.Optional.of(reply)).topic();
        assertEquals(27, assertInstanceOf(TdApi.MessageTopicForum.class, topic).forumTopicId);
        List<String> events = new ArrayList<>();
        long[] startedAt = {0};
        var actions = fake((proxy, method, args) -> {
            assertEquals(-100L, args[0]);
            if (method.getName().equals("sendTextInTopic")) {
                assertSame(topic, args[3]);
                assertEquals(500L, args[2]);
                assertTrue(System.nanoTime() - startedAt[0] >= Duration.ofMillis(500).toNanos());
                events.add("send");
                return 600L;
            }
            assertSame(topic, args[1]);
            if (method.getName().equals("typing")) {
                if (startedAt[0] == 0) startedAt[0] = System.nanoTime();
                events.add("typing");
            } else if (method.getName().equals("stopTyping")) {
                events.add("cancel");
            } else fail(method.getName());
            return null;
        });
        assertEquals(600L, TelegramTools.sendWithTyping(actions, new TypingRhythm(new Random(1)),
                -100, topic, "ок", 500L));
        assertEquals("typing", events.getFirst());
        assertEquals(List.of("send", "cancel"), events.subList(events.size() - 2, events.size()));
    }

    @Test
    void interruptedTypingDoesNotSendAndCancelsStatus() {
        List<String> events = new ArrayList<>();
        var actions = fake((proxy, method, args) -> {
            events.add(method.getName());
            return null;
        });
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> TelegramTools.sendWithTyping(actions,
                    new TypingRhythm(new Random(1)), 42, null, "ок", null));
            assertEquals(List.of("typing", "stopTyping"), events);
        } finally {
            Thread.interrupted();
        }
    }

    private static TelegramActions fake(InvocationHandler handler) {
        return (TelegramActions) Proxy.newProxyInstance(TelegramActions.class.getClassLoader(),
                new Class<?>[]{TelegramActions.class}, handler);
    }

    private static TdApi.Message message(long chatId, long id, boolean outgoing) {
        var message = new TdApi.Message();
        message.chatId = chatId;
        message.id = id;
        message.isOutgoing = outgoing;
        return message;
    }
}
