package ru.rainedev.raine.core;

/**
 * Общие короткие номера для стикеров и гифок.
 * <p>
 * Один и тот же стикер показывается и в истории чата, и в списке стикеров —
 * значит номер должен приходить из одного места, иначе модель увидит два
 * разных номера для одного и того же. Индексы живут всё время работы.
 */
public final class ShortRefs {

    public static final RefIndex STICKERS = new RefIndex();
    public static final RefIndex GIFS = new RefIndex();

    private ShortRefs() {}
}
