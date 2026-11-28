package ru.rainedev.raine.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Короткие номера для длинных идентификаторов.
 * <p>
 * Telegram выдаёт 64-битные id стикеров и гифок (около 5×10^18). Модель,
 * переписывая такой id, легко ошибается: в логах реальный
 * {@code 5368636904419893306} превращался в {@code 5.368612899847677e+18} —
 * и отправка молча промахивалась. Число в две-три цифры переписать невозможно
 * неправильно, поэтому модели показывается короткий номер, а код держит связь
 * между ним и настоящим id.
 * <p>
 * Номера выдаются по первому появлению и живут до перезапуска. Старые
 * вытесняются, чтобы карта не росла бесконечно.
 */
public final class RefIndex {

    /** Сколько соответствий держать: с запасом больше, чем у неё стикеров и гифок. */
    private static final int LIMIT = 4096;

    private final Map<Long, Integer> byId = new LinkedHashMap<>();
    private final Map<Integer, Long> byRef = new LinkedHashMap<>();
    private int next = 1;

    /** @return короткий номер для id; один и тот же id всегда даёт один и тот же номер */
    public synchronized int refFor(long id) {
        Integer known = byId.get(id);
        if (known != null) {
            // освежаем порядок вытеснения: этим пользуются прямо сейчас
            byId.remove(id);
            byId.put(id, known);
            byRef.remove(known);
            byRef.put(known, id);
            return known;
        }
        int ref = next++;
        byId.put(id, ref);
        byRef.put(ref, id);
        while (byId.size() > LIMIT) {
            Map.Entry<Long, Integer> oldest = byId.entrySet().iterator().next();
            byId.remove(oldest.getKey());
            byRef.remove(oldest.getValue());
        }
        return ref;
    }

    /** @return настоящий id по короткому номеру */
    public synchronized OptionalLong idFor(int ref) {
        Long id = byRef.get(ref);
        if (id != null) {
            byId.remove(id);
            byId.put(id, ref);
        }
        return id == null ? OptionalLong.empty() : OptionalLong.of(id);
    }

    /** Уже выданный номер или пусто — чтобы не заводить новый при поиске. */
    public synchronized OptionalLong idIfKnown(int ref) {
        return idFor(ref);
    }
}
