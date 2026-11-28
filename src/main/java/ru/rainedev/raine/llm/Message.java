package ru.rainedev.raine.llm;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Arrays;
import java.util.List;

/** Сообщение в диалоге с моделью. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record Message(
        Role role,
        String content,
        @JsonProperty("tool_calls") List<ToolCall> toolCalls,
        @JsonProperty("tool_call_id") String toolCallId,
        /* deepseek отдаёт размышления отдельным полем */
        @JsonProperty("reasoning_content") String reasoningContent,
        /* картинки к сообщению (скриншоты экрана); в JSON сообщения не входят —
           клиент раскладывает их отдельным сообщением пользователя */
        @JsonIgnore List<Attachment> attachments
) {

    public enum Role {
        @JsonProperty("system") SYSTEM,
        @JsonProperty("user") USER,
        @JsonProperty("assistant") ASSISTANT,
        @JsonProperty("tool") TOOL
    }

    /**
     * Картинка, приложенная к сообщению: тип, байты и подпись — что на ней и в
     * каких координатах. Подпись уходит модели строкой прямо перед картинкой:
     * без неё размер снимка ей приходится угадывать.
     */
    public record Attachment(String mime, byte[] data, String caption) {
        public Attachment {
            data = data == null ? new byte[0] : data.clone();
        }

        public Attachment(String mime, byte[] data) {
            this(mime, data, null);
        }

        @Override
        public byte[] data() {
            return data.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Attachment that && that.mime.equals(mime)
                    && java.util.Objects.equals(that.caption, caption) && Arrays.equals(that.data, data);
        }

        @Override
        public int hashCode() {
            return (31 * mime.hashCode() + Arrays.hashCode(data)) * 31 + (caption == null ? 0 : caption.hashCode());
        }
    }

    public Message(Role role, String content, List<ToolCall> toolCalls, String toolCallId, String reasoningContent) {
        this(role, content, toolCalls, toolCallId, reasoningContent, null);
    }

    public static Message system(String content) {
        return new Message(Role.SYSTEM, content, null, null, null);
    }

    public static Message user(String content) {
        return new Message(Role.USER, content, null, null, null);
    }

    /** Её собственная реплика — нужна, когда разговор с моделью идёт в несколько ходов. */
    public static Message assistant(String content) {
        return new Message(Role.ASSISTANT, content, null, null, null);
    }

    /** Ответ инструмента — модель связывает его с вызовом по toolCallId. */
    public static Message toolResult(String toolCallId, String content) {
        return new Message(Role.TOOL, content, null, toolCallId, null);
    }

    /** Копия с изменённым текстом — контекст правится дописыванием подсказок. */
    public Message withContent(String newContent) {
        return new Message(role, newContent, toolCalls, toolCallId, reasoningContent, attachments);
    }

    /** Та же реплика с приложенными картинками (пустой список — без картинок). */
    public Message withAttachments(List<Attachment> attached) {
        return new Message(role, content, toolCalls, toolCallId, reasoningContent,
                attached == null || attached.isEmpty() ? null : List.copyOf(attached));
    }

    /** Та же реплика без картинок: текст остаётся, байты уходят из контекста. */
    public Message withoutAttachments() {
        return attachments == null || attachments.isEmpty() ? this : withAttachments(null);
    }

    public List<ToolCall> toolCallsOrEmpty() {
        return toolCalls == null ? List.of() : toolCalls;
    }

    public List<Attachment> attachmentsOrEmpty() {
        return attachments == null ? List.of() : attachments;
    }
}
