package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import it.tdlight.jni.TdApi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MessageTargetTest {
    @Test
    void replyKeepsTheActualTopicAndNeverFallsBackToAnUnrelatedChat() {
        var args = JsonNodeFactory.instance.objectNode().put("reply_to_message_id", "42");
        var message = new TdApi.Message();
        message.id = 42;
        message.chatId = -123;
        message.topicId = new TdApi.MessageTopicForum(5);
        var request = new TdApi.SendMessage();
        MessageTarget.resolve(args, -123, id -> Optional.of(message)).applyTo(request);
        assertEquals(42, assertInstanceOf(TdApi.InputMessageReplyToMessage.class, request.replyTo).messageId);
        assertEquals(5, assertInstanceOf(TdApi.MessageTopicForum.class, request.topicId).forumTopicId);
        assertThrows(IllegalArgumentException.class, () -> MessageTarget.resolve(args, -456, id -> Optional.of(message)));
        assertThrows(IllegalArgumentException.class, () -> MessageTarget.resolve(args, -123, id -> Optional.empty()));
        args.put("topic_id", 7);
        assertThrows(IllegalArgumentException.class, () -> MessageTarget.resolve(args, -123, id -> Optional.of(message)));
    }

    @Test
    void malformedMessageListDoesNotBecomeAPartialSelection() {
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.messageIds("100, typo, 200"));
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.messageIds("100, -200"));
        assertArrayEquals(new long[]{100, 200}, TelegramTools.messageIds("100, 200, 100"));
    }

    @Test
    void schedulingAndRemindersDoNotCoerceInvalidTimes() {
        var now = java.time.Instant.ofEpochSecond(1_800_000_000L);
        var args = JsonNodeFactory.instance.objectNode();
        assertEquals(0, TelegramTools.comebackMinutes(args));
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.comebackMinutes(args.put("come_back_in_minutes", -20)));
        assertEquals(20, TelegramTools.comebackMinutes(args.put("come_back_in_minutes", 20)));
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.futureScheduleDate(args.put("schedule_date", now.getEpochSecond()), now));
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.futureScheduleDate(args.put("schedule_date", 1_800_000_060_000L), now));
        assertEquals(1_800_000_060, TelegramTools.futureScheduleDate(args.put("schedule_date", 1_800_000_060), now));
    }

    @Test
    void galleryChoicesKeepFileNamesIntactAndExcludeLinksAndDirectories(@TempDir Path gallery) throws Exception {
        var first = Files.createFile(gallery.resolve("older.jpg"));
        var second = Files.createFile(gallery.resolve("recent photo, 1.png"));
        Files.setLastModifiedTime(first, FileTime.fromMillis(1000));
        Files.setLastModifiedTime(second, FileTime.fromMillis(2000));
        Files.createDirectory(gallery.resolve("folder.png"));
        Files.createSymbolicLink(gallery.resolve("linked.png"), second);
        assertEquals(List.of("recent photo, 1.png", "older.jpg"), TelegramTools.mediaNames(gallery, 20));
        assertEquals(List.of("recent photo, 1.png"), TelegramTools.mediaNames(gallery, 1));
    }
}
