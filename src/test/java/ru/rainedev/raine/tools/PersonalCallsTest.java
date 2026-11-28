package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class PersonalCallsTest {
    @Test
    void toolsDispatchExactUserAndCallIds() {
        var tools = new TelegramTools(null, null, null, null, null);
        AtomicLong user = new AtomicLong(), call = new AtomicLong();
        tools.personalCalls(new TelegramTools.PersonalCalls() {
            @Override public String call(long id) { user.set(id); return "ringing"; }
            @Override public String hangUp(int id) { call.set(id); return "ended"; }
            @Override public String status() { return "call_id=42"; }
        });
        var json = JsonNodeFactory.instance;
        assertEquals("ringing", tools.callUser().call(json.objectNode().put("user_id", 123456789L)));
        assertEquals(123456789L, user.get());
        assertEquals("ended", tools.hangUpCall().call(json.objectNode().put("call_id", 42)));
        assertEquals(42, call.get());
        assertEquals("call_id=42", tools.personalCallStatus().call(json.objectNode()));
        assertTrue(tools.hangUpCall().call(json.objectNode().put("call_id", -1)).contains("valid"));
    }
}
