package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import it.tdlight.jni.TdApi;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PremiumReactionTest {
    private static final long CUSTOM_ID = 5_368_636_904_419_893_306L;

    @Test
    void premiumAccountUsesExactAllowedIdInsteadOfReplacingAPlainReaction() {
        var options = Telegram.reactionOptions(reactions(), true);
        assertTrue(options.select("🔥").isEmpty());
        assertTrue(options.select("custom:42").isEmpty());
        String chosen = options.select("custom:" + CUSTOM_ID).orElseThrow();
        var request = Telegram.reactionRequest(-123, 500L, chosen);
        assertEquals(-123, request.chatId);
        assertEquals(500, request.messageId);
        assertEquals(CUSTOM_ID, assertInstanceOf(TdApi.ReactionTypeCustomEmoji.class, request.reactionType).customEmojiId);
    }

    @Test
    void nonPremiumUsesOnlyAllowedOrdinaryReactionSpelling() {
        var options = Telegram.reactionOptions(reactions(), false);
        assertEquals(List.of("❤️"), options.plain());
        assertEquals(Optional.of("❤️"), options.select("❤"));
        assertTrue(options.select("🔥").isEmpty());
        assertTrue(options.select("custom:" + CUSTOM_ID).isEmpty());
    }

    @Test
    void disabledReactionsAndSavedMessageTagsDoNotBecomeARealReaction() {
        var raw = reactions();
        raw.allowCustomEmoji = true;
        assertTrue(Telegram.reactionOptions(raw, true).allowsCustom(42));
        raw.unavailabilityReason = new TdApi.ReactionUnavailabilityReasonGuest();
        assertTrue(Telegram.reactionOptions(raw, true).select("custom:42").isEmpty());
        raw.unavailabilityReason = null;
        raw.areTags = true;
        assertTrue(Telegram.reactionOptions(raw, true).select("custom:" + CUSTOM_ID).isEmpty());
    }

    private static TdApi.AvailableReactions reactions() {
        var result = new TdApi.AvailableReactions();
        result.topReactions = new TdApi.AvailableReaction[]{
                new TdApi.AvailableReaction(new TdApi.ReactionTypeEmoji("❤️"), false),
                new TdApi.AvailableReaction(new TdApi.ReactionTypeEmoji("🔥"), true),
                new TdApi.AvailableReaction(new TdApi.ReactionTypeCustomEmoji(CUSTOM_ID), true)};
        return result;
    }
}
