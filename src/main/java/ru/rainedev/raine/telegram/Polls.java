package ru.rainedev.raine.telegram;

import it.tdlight.jni.TdApi;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Function;

/** Validates a poll or vote before sending the corresponding TDLib operation. */
public final class Polls {
    private Polls() {}

    public record Draft(String question, List<String> options, boolean anonymous,
                        boolean multiple, boolean revoting) {
        public Draft {
            question = question.strip();
            options = options.stream().map(String::strip).toList();
            if (question.isBlank()) throw new IllegalArgumentException("The poll needs a question.");
            if (options.size() < 2 || options.stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("Provide at least two nonempty options.");
            }
            if (options.stream().distinct().count() != options.size()) {
                throw new IllegalArgumentException("Poll options must be distinct.");
            }
        }
    }

    static TdApi.SendMessage createRequest(long chatId, Integer topicId, Draft draft,
                                          Function<String, TdApi.FormattedText> format) {
        var content = new TdApi.InputMessagePoll();
        content.question = format.apply(draft.question());
        checkLength(content.question.text, 255, "Poll question");
        content.options = draft.options().stream().map(text -> {
            var label = format.apply(text);
            checkLength(label.text, 100, "Each poll option");
            return new TdApi.InputPollOption(label, null);
        }).toArray(TdApi.InputPollOption[]::new);
        content.isAnonymous = draft.anonymous();
        content.allowsMultipleAnswers = draft.multiple();
        content.allowsRevoting = draft.revoting();
        content.countryCodes = new String[0];
        content.type = new TdApi.InputPollTypeRegular(false);
        var request = new TdApi.SendMessage();
        request.chatId = chatId;
        request.topicId = TelegramActions.forumTopic(topicId);
        request.inputMessageContent = content;
        return request;
    }

    private static void checkLength(String text, int max, String field) {
        if (text.codePointCount(0, text.length()) > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
    }

    /** TDLib expects indices into options, not the order the options appear on screen. */
    public static int[] displayOrder(TdApi.Poll poll) {
        int size = poll.options == null ? 0 : poll.options.length;
        int[] order = poll.optionOrder;
        if (order != null && order.length == size && Arrays.stream(order).distinct().count() == size
                && Arrays.stream(order).allMatch(i -> i >= 0 && i < size)) return order.clone();
        return java.util.stream.IntStream.range(0, size).toArray();
    }

    /** Empty Optional means no change; an empty array means explicitly withdrawing the vote. */
    public static java.util.Optional<int[]> vote(TdApi.Poll poll, List<Integer> options) {
        if (poll.isClosed || poll.voteRestrictionReason != null) {
            throw new IllegalArgumentException("Telegram doesn't allow voting in this poll right now.");
        }
        if (poll.options == null || poll.options.length == 0) throw new IllegalArgumentException("Poll options are unavailable.");
        if (Arrays.stream(poll.options).anyMatch(option -> option != null && option.isBeingChosen)) {
            throw new IllegalArgumentException("A vote is still being processed. Check #inspect_poll before changing it.");
        }
        var selected = new TreeSet<Integer>();
        for (int index : options) {
            if (index < 0 || index >= poll.options.length || poll.options[index] == null) {
                throw new IllegalArgumentException("Unknown option " + index + ". Check #inspect_poll.");
            }
            if (!selected.add(index)) throw new IllegalArgumentException("Choose each option at most once.");
        }
        if (selected.size() > 1 && !poll.allowsMultipleAnswers) {
            throw new IllegalArgumentException("This poll only accepts one option.");
        }
        int[] requested = selected.stream().mapToInt(Integer::intValue).toArray();
        int[] previous = java.util.stream.IntStream.range(0, poll.options.length)
                .filter(i -> poll.options[i] != null && poll.options[i].isChosen).toArray();
        if (Arrays.equals(requested, previous)) return java.util.Optional.empty();
        if (previous.length > 0 && !poll.allowsRevoting) {
            throw new IllegalArgumentException("This poll doesn't allow changing your vote.");
        }
        return java.util.Optional.of(requested);
    }
}
