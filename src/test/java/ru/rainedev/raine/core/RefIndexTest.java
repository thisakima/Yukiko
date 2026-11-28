package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Короткие номера: модель не должна переписывать 64-битные id.
 * Главное свойство — один id всегда даёт один и тот же номер, а номер
 * возвращает ровно тот id, для которого его выдали.
 */
class RefIndexTest {

    @Test
    void sameIdAlwaysGetsSameRef() {
        RefIndex index = new RefIndex();
        int first = index.refFor(5_368_636_904_419_893_306L);
        int again = index.refFor(5_368_636_904_419_893_306L);
        assertEquals(first, again);
        assertEquals(OptionalLong.of(5_368_636_904_419_893_306L), index.idFor(first));
    }

    @Test
    void differentIdsGetDifferentRefs() {
        RefIndex index = new RefIndex();
        int a = index.refFor(5_438_558_177_429_859_655L);
        int b = index.refFor(5_368_636_904_419_893_306L);
        assertTrue(a != b);
        assertEquals(OptionalLong.of(5_438_558_177_429_859_655L), index.idFor(a));
        assertEquals(OptionalLong.of(5_368_636_904_419_893_306L), index.idFor(b));
    }

    @Test
    void unknownRefIsEmpty() {
        RefIndex index = new RefIndex();
        index.refFor(1L);
        assertTrue(index.idFor(999).isEmpty());
    }

    @Test
    void refsStayStableWhenTheMapIsRefreshed() {
        RefIndex index = new RefIndex();
        int ref = index.refFor(42L);
        index.refFor(43L);
        index.refFor(42L);
        assertEquals(OptionalLong.of(42L), index.idFor(ref));
    }

    @Test
    void recentlyUsedRefsSurviveEviction() {
        RefIndex index = new RefIndex();
        int first = index.refFor(1);
        int second = index.refFor(2);
        for (int id = 3; id <= 4096; id++) index.refFor(id);
        index.idFor(first);
        index.refFor(4097);
        assertEquals(OptionalLong.of(1), index.idFor(first));
        assertTrue(index.idFor(second).isEmpty());
    }
}
