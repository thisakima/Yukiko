package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import it.tdlight.jni.TdApi;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PremiumEmojiTextTest {
    private static final long CUSTOM_ID = 5_368_636_904_419_893_306L;

    @Test
    void searchUsesCustomEmojiIdRatherThanGenericStickerId() {
        var regular = new TdApi.Sticker();
        regular.id = 10;
        regular.emoji = "🔥";
        var custom = new TdApi.Sticker();
        custom.id = 11;
        custom.emoji = "🔥";
        custom.fullType = new TdApi.StickerFullTypeCustomEmoji(CUSTOM_ID, false);
        var result = new TdApi.Stickers(new TdApi.Sticker[]{regular, custom, custom});
        assertEquals(List.of(new Telegram.EmojiChoice(CUSTOM_ID, "🔥")), Telegram.emojiChoices(result));
    }

    @Test
    void chosenEmojiHasABaseGlyphAndCorrectUtf16Offsets() {
        String token = ":custom:" + CUSTOM_ID + ":";
        var formatted = CustomEmoji.format("👩‍💻 " + token + ":custom:22: 👍🏽", Map.of(CUSTOM_ID, "🔥", 22L, "❤️"));
        assertEquals("👩‍💻 🔥❤️ 👍🏽", formatted.text);
        assertEquals(2, formatted.entities.length);
        var first = formatted.entities[0];
        var second = formatted.entities[1];
        assertEquals("👩‍💻 ".length(), first.offset);
        assertEquals("🔥", formatted.text.substring(first.offset, first.offset + first.length));
        assertEquals("❤️", formatted.text.substring(second.offset, second.offset + second.length));
        assertEquals(CUSTOM_ID, assertInstanceOf(TdApi.TextEntityTypeCustomEmoji.class, first.type).customEmojiId);
    }

    @Test
    void invalidOrUnknownIdsCannotLeakIntoOutgoingText() {
        for (String invalid : List.of(":custom:0:", ":custom:-1:", ":custom:9e15:", ":custom:123", ":custom::")) {
            assertThrows(IllegalArgumentException.class, () -> CustomEmoji.ids(invalid), invalid);
        }
        assertThrows(IllegalArgumentException.class, () -> CustomEmoji.format(":custom:123:", Map.of()));
        assertEquals("🔥 👍🏽", CustomEmoji.format("🔥 👍🏽", Map.of(CUSTOM_ID, "🔥")).text);
    }
}
