package ru.rainedev.raine.llm;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/** Запрос модели на вызов инструмента. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ToolCall(String id, String type, Function function) {

    /**
     * Аргументы хранятся как пришло: у стандарта это строка с JSON, но часть
     * шлюзов отдаёт уже готовый объект — строгий разбор падал на весь ответ.
     * Наружу (и в эхо истории) аргументы всегда уходят строкой протокола.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Function {
        public final String name;
        public final JsonNode arguments;

        /** Строковая форма из протокола и из тестов. */
        public Function(String name, String arguments) {
            this(name, arguments == null ? null
                    : com.fasterxml.jackson.databind.node.TextNode.valueOf(arguments));
        }

        /** Объектная форма от шлюзов, которые распарсили arguments сами. */
        @JsonCreator
        public Function(@JsonProperty("name") String name, @JsonProperty("arguments") JsonNode arguments) {
            this.name = name;
            this.arguments = arguments;
        }

        public String name() {
            return name;
        }

        /** Аргументы в виде строки JSON — как их ждёт invoking-слой. */
        @JsonProperty("arguments")
        public String argumentsAsText() {
            JsonNode node = arguments;
            if (node == null || node.isMissingNode() || node.isNull()) {
                return "{}";
            }
            return node.isTextual() ? node.asText() : node.toString();
        }
    }

    public String name() {
        return function == null || function.name() == null ? "" : function.name();
    }

    public String arguments() {
        return function == null ? "{}" : function.argumentsAsText();
    }
}
