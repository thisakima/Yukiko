package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Разглядывает вложения заранее и сразу все.
 * <p>
 * По одному это выходит непозволительно долго: на снимок уходит секунд восемь,
 * и десяток картинок в истории — это полторы минуты, пока собеседник смотрит
 * на непрочитанное сообщение. Смотреть их можно одновременно: обращения идут
 * в сеть и друг друга не ждут. Описания оседают в кэше, поэтому сама разметка
 * потом собирается мгновенно.
 */
public final class MediaAhead {

    private static final Logger log = LoggerFactory.getLogger(MediaAhead.class);

    /** Больше — уже не помощь, а очередь на стороне поставщика. */
    private static final int AT_ONCE = 6;

    /** Зависший разбор одного вложения не должен вешать открытие чата. */
    private static final long PER_MESSAGE_SECONDS = 90;

    private MediaAhead() {}

    public static void look(MediaDescriber media, List<TdApi.Message> messages) {
        // прогрев нужен и одиночному вложению: без этого его describe
        // выполнялся бы синхронно при рендере — ровно те секунды молчания,
        // против которых класс и существует
        if (media == MediaDescriber.NONE || messages.isEmpty()) {
            return;
        }
        long startedAt = System.currentTimeMillis();
        try (ExecutorService pool = Executors.newFixedThreadPool(AT_ONCE,
                Thread.ofVirtual().name("raine-look-", 0).factory())) {
            List<Callable<String>> work = messages.stream()
                    .map(message -> (Callable<String>) () -> media.describe(message))
                    .toList();
            List<java.util.concurrent.Future<String>> results = pool.invokeAll(work);
            for (java.util.concurrent.Future<String> result : results) {
                try {
                    result.get(PER_MESSAGE_SECONDS, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException e) {
                    log.warn("Не удалось разобрать вложение: {}", e.getCause() == null
                            ? e.getMessage() : e.getCause().getMessage());
                } catch (java.util.concurrent.TimeoutException e) {
                    result.cancel(true);
                    log.warn("Разбор вложения не уложился в {} с — пропускаю", PER_MESSAGE_SECONDS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        log.debug("Вложения разобраны за {} мс", System.currentTimeMillis() - startedAt);
    }
}
