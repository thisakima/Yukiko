package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import it.tdlight.jni.TdApi;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.phone.MessageContent;

class PollsTest {
    @Test
    void createsRegularPollInRequestedTopicWithoutDroppingOptions() {
        List<String> labels = List.of("А", "Б", "В", "Г", "Д", "Е", "Другое | напишу в чат");
        var draft = new Polls.Draft("Что выбираем?", labels, true, true, false);
        var request = Polls.createRequest(-42, 27, draft, PollsTest::text);

        assertEquals(-42L, request.chatId);
        assertEquals(27, assertInstanceOf(TdApi.MessageTopicForum.class, request.topicId).forumTopicId);
        var content = assertInstanceOf(TdApi.InputMessagePoll.class, request.inputMessageContent);
        assertInstanceOf(TdApi.InputPollTypeRegular.class, content.type);
        assertEquals("Что выбираем?", content.question.text);
        assertEquals(labels, Arrays.stream(content.options).map(option -> option.text.text).toList());
        assertTrue(content.isAnonymous);
        assertTrue(content.allowsMultipleAnswers);
        assertFalse(content.allowsRevoting);
    }

    @Test
    void displayedOrderKeepsExactOptionIdsAndDoesNotExposeHiddenResults() {
        var poll = poll();
        poll.optionOrder = new int[]{2, 0, 1};
        poll.options[2].voterCount = 7;
        poll.options[2].votePercentage = 75;
        poll.options[2].isChosen = true;
        var message = new TdApi.MessagePoll();
        message.poll = poll;
        String view = MessageContent.describe(message);
        assertTrue(view.indexOf("option_id=2: чай") < view.indexOf("option_id=0: кофе"), view);
        assertTrue(view.contains("option_id=2: чай [ТВОЙ ГОЛОС]"), view);
        assertFalse(view.contains("75%"), view);
        poll.canSeeResults = true;
        assertTrue(MessageContent.describe(message).contains("7 (75%)"));
    }

    @Test
    void rejectsInvalidVotesAndDistinguishesWithdrawalFromNoChange() {
        var poll = poll();
        assertThrows(IllegalArgumentException.class, () -> Polls.vote(poll, List.of(0, 2)));
        assertThrows(IllegalArgumentException.class, () -> Polls.vote(poll, List.of(4)));
        assertThrows(IllegalArgumentException.class, () -> Polls.vote(poll, List.of(1, 1)));
        assertTrue(Polls.vote(poll, List.of()).isEmpty());
        poll.options[1].isChosen = true;
        assertTrue(Polls.vote(poll, List.of(1)).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Polls.vote(poll, List.of()));
        poll.allowsRevoting = true;
        assertArrayEquals(new int[0], Polls.vote(poll, List.of()).orElseThrow());
        poll.allowsMultipleAnswers = true;
        assertArrayEquals(new int[]{0, 2}, Polls.vote(poll, List.of(2, 0)).orElseThrow());
        poll.options[1].isBeingChosen = true;
        assertThrows(IllegalArgumentException.class, () -> Polls.vote(poll, List.of(2)));
        poll.options[1].isBeingChosen = false;
        poll.isClosed = true;
        assertThrows(IllegalArgumentException.class, () -> Polls.vote(poll, List.of(2)));
    }

    private static TdApi.Poll poll() {
        var poll = new TdApi.Poll();
        poll.question = text("Что пьём?");
        poll.options = List.of("кофе", "вода", "чай").stream().map(label -> {
            var option = new TdApi.PollOption();
            option.text = text(label);
            return option;
        }).toArray(TdApi.PollOption[]::new);
        return poll;
    }

    private static TdApi.FormattedText text(String raw) {
        return new TdApi.FormattedText(raw, new TdApi.TextEntity[0]);
    }
}
