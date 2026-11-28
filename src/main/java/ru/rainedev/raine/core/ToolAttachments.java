package ru.rainedev.raine.core;

import java.util.ArrayList;
import java.util.List;
import ru.rainedev.raine.llm.Message;

/**
 * Картинка, которую инструмент хочет приложить к своему результату.
 * <p>
 * Обработчик инструмента обязан ответить текстом, а скриншот экрана текстом
 * не передать. Поэтому инструмент складывает байты сюда, а {@link Toolbox},
 * вызвавший его на этом же потоке, забирает их и прикрепляет к ответу.
 * <p>
 * Ход обрабатывается на одном потоке от начала до конца — так же, как
 * {@link CurrentStep}, — поэтому список живёт рядом с потоком и не смешивается
 * с чужим. Забирать нужно после каждого вызова, даже неудачного: иначе
 * картинка проваленного действия уехала бы в ответ следующему.
 */
public final class ToolAttachments {

    private static final ThreadLocal<List<Message.Attachment>> PENDING = new ThreadLocal<>();

    private ToolAttachments() {}

    public static void image(byte[] data, String mime) {
        image(data, mime, null);
    }

    /**
     * Приложить картинку к результату инструмента, который выполняется сейчас.
     *
     * @param caption что на картинке: уйдёт модели строкой перед ней
     */
    public static void image(byte[] data, String mime, String caption) {
        if (data == null || data.length == 0) {
            return;
        }
        List<Message.Attachment> pending = PENDING.get();
        if (pending == null) {
            pending = new ArrayList<>();
            PENDING.set(pending);
        }
        pending.add(new Message.Attachment(mime == null || mime.isBlank() ? "image/jpeg" : mime, data, caption));
    }

    /** Забрать всё приложенное с прошлого раза. Вызывать только из {@link Toolbox}. */
    static List<Message.Attachment> drain() {
        List<Message.Attachment> pending = PENDING.get();
        if (pending == null) {
            return List.of();
        }
        PENDING.remove();
        return List.copyOf(pending);
    }
}
