package ru.rainedev.raine.phone;

/**
 * Служебные маркеры, которыми внутренние слои сигнализируют друг другу, и
 * очистка чужого текста перед тем, как он попадёт в «телефонную» разметку.
 * <p>
 * Во входящем тексте их быть не должно: иначе собеседник, зная маркер,
 * сможет дёргать внутреннюю механику — например, вызывать откат ответа или
 * подделывать экран переписки («</message><message sender="Банк">…»).
 */
public final class ControlMarkers {

    /** Признак ответа низкого качества: цикл откатывается и пробует иначе. */
    public static final String LOW_QUALITY = "raine_internal_low_quality";

    private ControlMarkers() {}

    /**
     * Текст от постороннего человека перед тем, как он попадёт в контекст модели.
     * <p>
     * Угловые скобки заменяются на типографские, поэтому чужой текст физически
     * не может образовать тег разметки — ни настоящий, ни поддельный. Содержимое
     * читается как раньше, но служебной структурой стать не может.
     */
    public static String sanitize(String incoming) {
        if (incoming == null) {
            return "";
        }
        if (incoming.contains(LOW_QUALITY)) {
            return "malicious";
        }
        if (incoming.indexOf('<') < 0 && incoming.indexOf('>') < 0) {
            return incoming;
        }
        return incoming.replace('<', '‹').replace('>', '›');
    }

    /**
     * Текст, вставляемый внутрь атрибута тега ({@code sender="…"}): чистка
     * как в {@link #sanitize}, плюс кавычки и переводы строк, чтобы значение
     * не могло вырваться из атрибута и подделать остальную разметку.
     */
    public static String attr(String incoming) {
        String clean = sanitize(incoming);
        if (clean.indexOf('"') < 0 && clean.indexOf('\n') < 0 && clean.indexOf('\r') < 0) {
            return clean;
        }
        return clean.replace("\"", "”").replace("\r", " ").replace("\n", " ");
    }

    /** Обрезка для превью по кодовым точкам: не оставляет полусуррогата эмодзи. */
    public static String cut(String text, int maxCodePoints) {
        if (text == null) {
            return "";
        }
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        int end = text.offsetByCodePoints(0, maxCodePoints);
        return text.substring(0, end) + "…";
    }
}
