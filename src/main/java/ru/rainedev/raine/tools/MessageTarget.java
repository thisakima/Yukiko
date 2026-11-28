package ru.rainedev.raine.tools;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.util.Optional;
import java.util.function.LongFunction;
import ru.rainedev.raine.core.Numbers;

/** A reply and its topic must describe the same destination. */
record MessageTarget(Long replyId, TdApi.MessageTopic topic) {
    static MessageTarget resolve(JsonNode args, long chatId, LongFunction<Optional<TdApi.Message>> lookup) {
        Integer topicId = forumTopicId(args);
        TdApi.MessageTopic explicit = topicId == null ? null : new TdApi.MessageTopicForum(topicId);
        JsonNode reply = args.path("reply_to_message_id");
        if (reply.isMissingNode() || (reply.isTextual() && reply.textValue().isBlank())) {
            return new MessageTarget(null, explicit);
        }
        long id = Numbers.longFrom(reply).filter(n -> n > 0)
                .orElseThrow(() -> new IllegalArgumentException("Use the exact reply_to_message_id from this chat, or omit it."));
        var message = lookup.apply(id).filter(m -> m.chatId == chatId && m.id == id)
                .orElseThrow(() -> new IllegalArgumentException("The reply target is not available in this chat. Refresh its history."));
        if (explicit != null && message.topicId != null && !explicit.equals(message.topicId)) {
            throw new IllegalArgumentException("The reply target is in another topic. Check the topic_id and message_id.");
        }
        return new MessageTarget(id, explicit != null ? explicit : message.topicId);
    }

    static Integer forumTopicId(JsonNode args) {
        if (!args.has("topic_id")) return null;
        return Numbers.longAt(args, "topic_id").filter(n -> n > 0 && n <= Integer.MAX_VALUE).map(Long::intValue)
                .orElseThrow(() -> new IllegalArgumentException("Use a valid forum topic_id or omit it."));
    }

    TdApi.InputMessageReplyToMessage reply() {
        return replyId == null ? null : new TdApi.InputMessageReplyToMessage(replyId, null, 0, null);
    }

    void applyTo(TdApi.SendMessage request) {
        request.replyTo = reply();
        request.topicId = topic;
    }
}
