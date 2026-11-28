package ru.rainedev.raine.telegram;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The transport format needs both a custom-emoji ID and its ordinary emoji text. */
public final class CustomEmoji {
    private static final Pattern TOKEN = Pattern.compile(":custom:([^:\\s]*)(:|(?=\\s|$))");

    private CustomEmoji() {}

    public static long id(String value) {
        try {
            if (value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9')) throw new NumberFormatException();
            long id = Long.parseLong(value);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Invalid custom emoji ID. Use the ID returned by Telegram.");
    }

    static Set<Long> ids(String text) {
        Set<Long> ids = new LinkedHashSet<>();
        var match = TOKEN.matcher(text);
        while (match.find()) {
            if (match.group(2).isEmpty()) throw new IllegalArgumentException("Close the custom emoji token with ':'.");
            ids.add(id(match.group(1)));
        }
        return ids;
    }

    static TdApi.FormattedText format(String text, Map<Long, String> bases) {
        var match = TOKEN.matcher(text);
        var result = new StringBuilder();
        var entities = new ArrayList<TdApi.TextEntity>();
        int start = 0;
        while (match.find()) {
            long id = id(match.group(1));
            String base = bases.get(id);
            if (base == null || base.isBlank()) {
                throw new IllegalArgumentException("Unknown custom emoji " + id + ". Choose one from #premium_emojis.");
            }
            result.append(text, start, match.start());
            entities.add(new TdApi.TextEntity(result.length(), base.length(), new TdApi.TextEntityTypeCustomEmoji(id)));
            result.append(base);
            start = match.end();
        }
        result.append(text, start, text.length());
        return new TdApi.FormattedText(result.toString(), entities.toArray(TdApi.TextEntity[]::new));
    }
}
