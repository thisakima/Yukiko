package ru.rainedev.raine.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.ShortRefs;

/**
 * Стикер и гифка в истории должны нести короткий номер, по которому их можно
 * отправить или сохранить. Настоящий 64-битный id модель переписывает с
 * ошибкой (в логах 5368636904419893306 превращался в 5.368e+18), поэтому
 * номер обязан вести ровно к тому же стикеру.
 */
class StickerRefRenderingTest {

    private static final Pattern REF = Pattern.compile("ref=(\\d+)");

    private static MessageFormatter.ChatView view() {
        return new MessageFormatter.ChatView(1, 0);
    }

    @Test
    void stickerRefLeadsBackToTheSameSticker() {
        long id = 5_368_636_904_419_893_306L;
        TdApi.MessageSticker content = new TdApi.MessageSticker();
        content.sticker = new TdApi.Sticker();
        content.sticker.id = id;
        content.sticker.emoji = "🤣";

        TdApi.Message message = new TdApi.Message();
        message.id = 5;
        message.date = 1_700_000_000;
        message.content = content;

        String rendered = new MessageFormatter(ignored -> "John", MessageFormatter.ReplyLookup.NONE)
                .format(message, view());

        Matcher matcher = REF.matcher(rendered);
        assertTrue(matcher.find(), "в разметке должен быть короткий номер: " + rendered);
        int ref = Integer.parseInt(matcher.group(1));
        assertEquals(OptionalLong.of(id), ShortRefs.STICKERS.idFor(ref),
                "номер должен вести к тому же стикеру: " + rendered);
    }

    @Test
    void gifRefLeadsBackToTheSameAnimation() {
        long id = 5_438_558_177_429_859_655L;
        TdApi.MessageAnimation content = new TdApi.MessageAnimation();
        content.animation = new TdApi.Animation();
        content.animation.animation = new TdApi.File();
        content.animation.animation.id = (int) id;

        TdApi.Message message = new TdApi.Message();
        message.id = 6;
        message.date = 1_700_000_000;
        message.content = content;

        String rendered = new MessageFormatter(ignored -> "John", MessageFormatter.ReplyLookup.NONE)
                .format(message, view());

        Matcher matcher = REF.matcher(rendered);
        assertTrue(matcher.find(), "в разметке должен быть короткий номер: " + rendered);
        int ref = Integer.parseInt(matcher.group(1));
        assertEquals(OptionalLong.of((int) id), ShortRefs.GIFS.idFor(ref),
                "номер должен вести к той же гифке: " + rendered);
    }
}
