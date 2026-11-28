package ru.rainedev.raine.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Optional;

/** Ответ OpenAI-совместимого эндпоинта. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChatResponse(String id, String model, List<Choice> choices, Usage usage) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Choice(int index, Message message, @JsonProperty("finish_reason") String finishReason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Usage(
            @JsonProperty("prompt_tokens") long promptTokens,
            @JsonProperty("completion_tokens") long completionTokens,
            @JsonProperty("total_tokens") long totalTokens,
            @JsonProperty("prompt_tokens_details") PromptDetails promptDetails,
            @JsonProperty("cached_tokens") Long cachedTokens,
            @JsonProperty("prompt_cache_hit_tokens") Long promptCacheHitTokens,
            @JsonProperty("cache_read_input_tokens") Long cacheReadInputTokens,
            @JsonProperty("cache_write_tokens") Long cacheWriteTokens) {

        public static final Usage EMPTY = new Usage(0, 0, 0);

        public Usage(long promptTokens, long completionTokens, long totalTokens) {
            this(promptTokens, completionTokens, totalTokens, null, null, null, null, null);
        }

        /** A missing counter is not a cache miss. Counters may be aliases for the same tokens. */
        public Optional<Long> cachedInputTokens() {
            return java.util.stream.Stream.of(cachedTokens, promptCacheHitTokens, cacheReadInputTokens,
                            promptDetails == null ? null : promptDetails.cachedTokens(),
                            promptDetails == null ? null : promptDetails.cacheReadInputTokens())
                    .filter(n -> n != null && n >= 0).max(Long::compare);
        }
    }

    /**
     * Подробности про подсказку. Интересно ровно одно: попала ли она в кэш.
     * Если посредник перестал кэшировать, каждый шаг оплачивается как первый,
     * и заметить это иначе можно только по счёту в конце месяца.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PromptDetails(
            @JsonProperty("cached_tokens") Long cachedTokens,
            @JsonProperty("cache_read_input_tokens") Long cacheReadInputTokens,
            @JsonProperty("cache_write_tokens") Long cacheWriteTokens) {
    }

    public Optional<Message> firstMessage() {
        return choices == null || choices.isEmpty()
                ? Optional.empty()
                : Optional.ofNullable(choices.getFirst().message());
    }

    /** Инструменты, которые модель просит вызвать. Пустой список — она не сделала ничего. */
    public List<ToolCall> toolCalls() {
        return firstMessage().map(Message::toolCallsOrEmpty).orElseGet(List::of);
    }

    public String text() {
        return firstMessage().map(Message::content).orElse("");
    }

    public boolean truncated() {
        return choices != null && !choices.isEmpty() && "length".equals(choices.getFirst().finishReason());
    }

    public long totalTokens() {
        return usage == null ? 0 : usage.totalTokens();
    }
}
