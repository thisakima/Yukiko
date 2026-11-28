package ru.rainedev.raine.tools;

import it.tdlight.jni.TdApi;
import java.time.Duration;
import ru.rainedev.raine.telegram.TelegramActions;

/**
 * Поддерживает индикатор набора, записи или загрузки в нужной теме Telegram.
 * После окончания действия снимает индикатор в той же теме.
 */
public final class TypingIndicator implements AutoCloseable {

    /** Индикатор в Telegram живёт около пяти секунд — подновляем чуть чаще. */
    private static final Duration REFRESH = Duration.ofSeconds(4);

    private boolean running = true;
    private final Runnable cancel;
    private final Thread thread;

    private TypingIndicator(Runnable ping, Runnable cancel) {
        this.cancel = cancel;
        ping.run();
        this.thread = Thread.ofVirtual().name("raine-typing").start(() -> {
            while (true) {
                try {
                    Thread.sleep(REFRESH);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                synchronized (this) {
                    if (!running) return;
                    ping.run();
                }
            }
        });
    }

    public static TypingIndicator typing(TelegramActions actions, long chatId) {
        return typing(actions, chatId, null);
    }

    public static TypingIndicator typing(TelegramActions actions, long chatId, TdApi.MessageTopic topic) {
        return new TypingIndicator(() -> actions.typing(chatId, topic), () -> actions.stopTyping(chatId, topic));
    }

    public static TypingIndicator recordingVoice(TelegramActions actions, long chatId) {
        return recordingVoice(actions, chatId, null);
    }

    public static TypingIndicator recordingVoice(TelegramActions actions, long chatId, TdApi.MessageTopic topic) {
        return new TypingIndicator(() -> actions.recordingVoice(chatId, topic), () -> actions.stopTyping(chatId, topic));
    }

    public static TypingIndicator uploadingPhoto(TelegramActions actions, long chatId) {
        return uploadingPhoto(actions, chatId, null);
    }

    public static TypingIndicator uploadingPhoto(TelegramActions actions, long chatId, TdApi.MessageTopic topic) {
        return new TypingIndicator(() -> actions.uploadingPhoto(chatId, topic), () -> actions.stopTyping(chatId, topic));
    }

    public static TypingIndicator uploadingVideo(TelegramActions actions, long chatId) {
        return uploadingVideo(actions, chatId, null);
    }

    public static TypingIndicator uploadingVideo(TelegramActions actions, long chatId, TdApi.MessageTopic topic) {
        return new TypingIndicator(() -> actions.uploadingVideo(chatId, topic), () -> actions.stopTyping(chatId, topic));
    }

    @Override
    public synchronized void close() {
        if (!running) return;
        running = false;
        thread.interrupt();
        cancel.run();
    }
}
