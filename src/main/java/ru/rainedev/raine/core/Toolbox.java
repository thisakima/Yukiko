package ru.rainedev.raine.core;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Набор инструментов, доступных прямо сейчас.
 * <p>
 * Состав меняется по ходу дела: пока чат не открыт, отправлять нечего,
 * а в канале отправка недоступна вовсе. Ограничение правами, а не просьбой
 * в промпте: инструмент, которого нет, нельзя уговорить появиться.
 */
public final class Toolbox {

    /** Ими модель завершает ход: «мне больше нечего делать». */
    public static final Set<String> FINISHING = Set.of("wait", "pause");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public static final class PartialFailure extends LowQualityException {
        private final List<ru.rainedev.raine.llm.Message> results;
        public PartialFailure(String reason, List<ru.rainedev.raine.llm.Message> results) {
            super(reason);
            this.results = List.copyOf(results);
        }
        public List<ru.rainedev.raine.llm.Message> results() { return results; }
    }

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final Map<String, Tool> scoped = new LinkedHashMap<>();

    public Toolbox(Tool... initial) {
        for (Tool tool : initial) {
            add(tool);
        }
    }

    public Toolbox add(Tool tool) {
        if (tool.scope() == null) {
            tools.put(tool.name(), tool);
        } else {
            // Недоступные scoped-инструменты не выбрасываем: их схемы держат
            // список инструментов неизменным между моментами. Иначе каждая
            // смена открытого чата меняет весь префикс запроса и убивает кэш
            // подсказки, хотя сами описания инструментов те же.
            scoped.put(tool.name(), tool);
        }
        return this;
    }

    public boolean isEmpty() {
        return visible().isEmpty();
    }

    public Set<String> names() {
        return visible().keySet();
    }

    public java.util.Collection<Tool> all() {
        return visible().values();
    }

    private Map<String, Tool> visible() {
        Map<String, Tool> visible = new LinkedHashMap<>(tools);
        scoped.forEach((name, tool) -> {
            if (tool.available()) visible.putIfAbsent(name, tool);
        });
        return visible;
    }

    /**
     * Всё, что уходит модели: доступное сейчас плюс недоступные scoped-схемы.
     * Схема инструментов — часть кэшируемого префикса, и её нельзя менять на
     * каждом шаге только потому, что чат открылся или закрылся. Вызывать
     * недоступный инструмент по-прежнему нельзя: он вернёт понятный отказ.
     */
    private Map<String, Tool> schema() {
        Map<String, Tool> schema = new LinkedHashMap<>(tools);
        // A placeholder must not replace an always-available tool with the
        // same name. Keep the advertised contract independent of chat scope.
        scoped.forEach(schema::putIfAbsent);
        return schema;
    }

    public ArrayNode asJson() {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        schema().values().forEach(tool -> array.add(tool.asJson()));
        return array;
    }

    Set<String> schemaNames() {
        return schema().keySet();
    }

    /**
     * Выполняет вызовы по порядку и возвращает ответы для контекста.
     * <p>
     * Технические ошибки не роняют ход: текст ошибки отдаётся модели, и она
     * решает, что делать дальше. {@link LowQualityException} пробрасывается —
     * его обрабатывает цикл.
     */
    public List<Message> invoke(List<ToolCall> calls) {
        return invoke(calls, this::add);
    }

    /**
     * @param appeared куда складывать инструменты, появившиеся по ходу дела.
     *                 Набор пересобирается на каждом шаге, поэтому класть их
     *                 только сюда мало: открытый чат должен оставаться открытым
     *                 до конца хода, иначе на следующем шаге вернутся инструменты
     *                 прежнего чата и сообщение уйдёт не туда
     */
    public List<Message> invoke(List<ToolCall> calls, java.util.function.Consumer<Tool> appeared) {
        return invoke(calls, appeared, () -> true);
    }

    public List<Message> invoke(List<ToolCall> calls, java.util.function.Consumer<Tool> appeared,
                                                   java.util.function.BooleanSupplier allowed) {
        return invoke(calls, appeared, allowed, () -> false);
    }

    public List<Message> invoke(List<ToolCall> calls, java.util.function.Consumer<Tool> appeared,
                                                   java.util.function.BooleanSupplier allowed,
                                                   java.util.function.BooleanSupplier finished) {
        // инструменту бывает важно знать, один ли он в этом шаге
        CurrentStep.set(calls);
        // картинка, приложенная вне цикла (прямой вызов инструмента в отладке),
        // не должна уезжать в ответ первому инструменту шага
        ToolAttachments.drain();
        try {
            // Model arguments refer to the scope shown at the start of the step.
            Map<String, Tool> initialScope = new LinkedHashMap<>();
            scoped.forEach((name, tool) -> {
                if (tool.available()) initialScope.put(name, tool);
            });
            List<Message> results = new ArrayList<>();
            for (int index = 0; index < calls.size(); index++) {
                ToolCall call = calls.get(index);
                if (finished.getAsBoolean()) {
                    results.add(Message.toolResult(call.id(),
                            "Not executed: this moment already ended."));
                    continue;
                }
                if (!allowed.getAsBoolean()) {
                    results.add(Message.toolResult(call.id(),
                            "Not executed: Telegram connectivity changed or an earlier action is unconfirmed. "
                                    + "Wait for synchronization and refresh the chat; do not replay this batch."));
                    continue;
                }
                try {
                    String result;
                    List<Message.Attachment> attached;
                    try {
                        result = invokeOne(call, appeared, initialScope);
                    } finally {
                        // забираем приложенное даже у неудачного вызова
                        attached = ToolAttachments.drain();
                    }
                    results.add(Message.toolResult(call.id(), clean(result)).withAttachments(attached));
                } catch (LowQualityException failure) {
                    if (results.isEmpty()) throw failure;
                    results.add(Message.toolResult(call.id(), "Rejected: " + failure.getMessage()));
                    for (int skipped = index + 1; skipped < calls.size(); skipped++) {
                        results.add(Message.toolResult(calls.get(skipped).id(),
                                "Not executed: previous action was rejected. Decide again."));
                    }
                    throw new PartialFailure(failure.getMessage(), results);
                }
            }
            return results;
        } finally {
            CurrentStep.clear();
        }
    }

    private String invokeOne(ToolCall call, java.util.function.Consumer<Tool> appeared, Map<String, Tool> initialScope) {
        Tool tool = tools.get(call.name());
        if (tool == null) {
            tool = scoped.get(call.name());
            if (tool != null && !tool.available()) tool = null;
            if (tool != initialScope.get(call.name())) {
                return "Инструмент '%s' в этом шаге недоступен: контекст изменился. Выбери действие заново."
                        .formatted(call.name());
            }
        }
        if (tool == null) {
            if (visible().containsKey("available_tools")) {
                return "Инструмент '%s' сейчас недоступен. Открой нужный контекст или вызови #available_tools."
                        .formatted(call.name());
            }
            return "Инструмент '%s' сейчас недоступен. Доступны: %s".formatted(call.name(), String.join(", ", names()));
        }
        try {
            // инструменты, появившиеся по ходу дела, живут в этом же наборе
            // и исчезнут вместе с ним
            ObjectNode arguments = parse(call.arguments());
            for (JsonNode required : tool.parameters().path("required")) {
                String name = required.asText();
                if (!arguments.hasNonNull(name)) {
                    return "Не получилось: отсутствует обязательный параметр '" + name + "'.";
                }
            }
            var properties = tool.parameters().path("properties");
            for (var field : arguments.properties()) {
                JsonNode schema = properties.path(field.getKey());
                if (schema.isMissingNode() && !tool.parameters().path("additionalProperties").asBoolean(true)) {
                    return "Не получилось: неизвестный параметр '" + field.getKey() + "'. Проверь описание инструмента.";
                }
                JsonNode normalized = normalizeArgument(field.getKey(), field.getValue(), schema);
                if (normalized != field.getValue()) field.setValue(normalized);
            }
            return tool.handler().call(arguments, appeared);
        } catch (LowQualityException e) {
            throw e;
        } catch (RuntimeException e) {
            if (Fatal.check(e)) {
                throw e;
            }
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return "Не получилось: " + reason;
        }
    }

    /**
     * Управляющие символы в результате инструмента модели ни к чему: они приходят
     * из чужих текстов и имён файлов, а в контексте выглядят как мусор.
     */
    private static String clean(String result) {
        if (result == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(result.length());
        result.codePoints().forEach(c -> {
            if (c == '\n' || c == '\t' || c >= 0x20) {
                out.appendCodePoint(c);
            }
        });
        return out.toString();
    }

    private static JsonNode normalizeArgument(String name, JsonNode value, JsonNode schema) {
        String type = schema.path("type").asText();
        if (type.isEmpty()) return value;
        switch (type) {
            case "string" -> {
                if (value.isTextual()) return value;
                // Older schemas use strings for exact IDs and comma-separated ID lists.
                if ((name.endsWith("_id") || name.endsWith("_ids")) && value.isNumber()) {
                    var id = Numbers.longFrom(value);
                    if (id.isPresent()) return JsonNodeFactory.instance.textNode(id.get().toString());
                }
            }
            case "integer" -> {
                var number = Numbers.longFrom(value);
                if (number.isPresent()) return JsonNodeFactory.instance.numberNode(number.get());
            }
            case "boolean" -> {
                if (value.isBoolean()) return value;
                if (value.isTextual()) {
                    String text = value.textValue().strip();
                    if ("true".equalsIgnoreCase(text)) return JsonNodeFactory.instance.booleanNode(true);
                    if ("false".equalsIgnoreCase(text)) return JsonNodeFactory.instance.booleanNode(false);
                }
            }
            case "array" -> {
                if (value.isArray()) {
                    var array = JsonNodeFactory.instance.arrayNode();
                    for (int i = 0; i < value.size(); i++) {
                        array.add(normalizeArgument(name + "[" + i + "]", value.get(i), schema.path("items")));
                    }
                    return array;
                }
            }
            default -> { return value; }
        }
        throw new IllegalArgumentException("параметр '%s' должен иметь тип %s".formatted(name, type));
    }

    private static ObjectNode parse(String arguments) {
        try {
            JsonNode parsed = MAPPER.readTree(arguments);
            if (parsed == null || !parsed.isObject()) {
                throw new IllegalArgumentException("аргументы инструмента должны быть JSON-объектом");
            }
            return (ObjectNode) parsed;
        } catch (Exception e) {
            throw new IllegalArgumentException("некорректные аргументы инструмента: нужен JSON-объект", e);
        }
    }
}
