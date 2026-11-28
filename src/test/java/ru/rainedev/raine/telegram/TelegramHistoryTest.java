package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;

import it.tdlight.jni.TdApi;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TelegramHistoryTest {
    @Test
    void overlappingPagesDoNotHideMessagesOrLoopOnTheOldestOne() {
        AtomicInteger calls = new AtomicInteger();
        var messages = Telegram.collectHistory(30, (from, size) -> switch (calls.incrementAndGet()) {
            case 1 -> {
                assertEquals(0L, from);
                yield new TdApi.Message[]{message(30), message(20)};
            }
            case 2 -> {
                assertEquals(20L, from);
                yield new TdApi.Message[]{message(20), message(10)};
            }
            case 3 -> {
                assertEquals(10L, from);
                yield new TdApi.Message[]{message(10)};
            }
            default -> throw new AssertionError("History cursor stopped progressing");
        });
        assertEquals(List.of(10L, 20L, 30L), messages.stream().map(m -> m.id).toList());
        assertEquals(3, calls.get());
    }

    private static TdApi.Message message(long id) {
        var message = new TdApi.Message();
        message.id = id;
        return message;
    }
}
