package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.Message;

class ContextCompressionTest {

    @Test
    void keepsLastFourToolResultsWholeAndTrimsOlder() {
        List<Message> snapshot = new ArrayList<>();
        snapshot.add(Message.system("system"));
        for (int i = 0; i < 8; i++) {
            snapshot.add(Message.assistant("step " + i));
            snapshot.add(Message.toolResult("id" + i, "x".repeat(5000)));
        }

        LifeLoop.compressOldToolResults(snapshot);

        List<Message> tools = snapshot.stream()
                .filter(m -> m.role() == Message.Role.TOOL).toList();
        for (int i = 0; i < tools.size(); i++) {
            boolean recent = i >= tools.size() - 4;
            if (recent) {
                assertEquals(5000, tools.get(i).content().length(),
                        "последние результаты должны остаться целыми");
            } else {
                assertTrue(tools.get(i).content().length() < 1400,
                        "старые результаты должны быть сокращены: " + tools.get(i).content().length());
                assertTrue(tools.get(i).content().contains("сокращён"));
            }
        }
    }

    @Test
    void smallResultsAreUntouched() {
        List<Message> snapshot = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            snapshot.add(Message.toolResult("id" + i, "short " + i));
        }
        LifeLoop.compressOldToolResults(snapshot);
        assertEquals("short 0", snapshot.get(0).content());
    }

    @Test
    void repeatedCompressionPreservesTheCachedPrefix() {
        List<Message> snapshot = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            snapshot.add(Message.toolResult("id" + i, "x".repeat(5000)));
        }
        LifeLoop.compressOldToolResults(snapshot);
        List<Message> once = List.copyOf(snapshot);
        LifeLoop.compressOldToolResults(snapshot);
        assertEquals(once, snapshot, "повторное сокращение не должно менять старый префикс");
    }

    private static Message withShot(int step) {
        return Message.toolResult("id" + step, "screen " + step)
                .withAttachments(List.of(new Message.Attachment("image/jpeg", new byte[] {(byte) step})));
    }

    /** Снимки экрана тяжёлые: с картинкой остаются только последние, старые — текстом. */
    @Test
    void onlyTheLatestScreenshotsKeepTheirImage() {
        List<Message> snapshot = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            snapshot.add(withShot(i));
        }

        LifeLoop.evictOldScreenshots(snapshot);

        for (int i = 0; i < 8; i++) {
            boolean recent = i >= 4;
            assertEquals(recent ? 1 : 0, snapshot.get(i).attachmentsOrEmpty().size(), "снимок " + i);
            assertEquals("screen " + i, snapshot.get(i).content(), "текст остаётся на месте");
        }
        List<Message> once = List.copyOf(snapshot);
        LifeLoop.evictOldScreenshots(snapshot);
        assertEquals(once, snapshot, "повторная уборка ничего не трогает");
    }

    @Test
    void imagesAreCountedInTokensButNotInCompression() {
        List<Message> plain = new ArrayList<>();
        plain.add(Message.toolResult("a", "коротко"));
        List<Message> withImages = new ArrayList<>(plain);
        withImages.add(withShot(1));

        assertEquals(2, LifeLoop.textTokens(plain));
        assertEquals(LifeLoop.textTokens(withImages) + LifeLoop.IMAGE_TOKENS, LifeLoop.estimatedTokens(withImages));
    }
}
