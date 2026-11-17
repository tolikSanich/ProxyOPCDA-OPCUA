package com.opcproxy.core;

import java.util.Map;

/**
 * Минимальный интерфейс «элемента данных» для chain-инфраструктуры
 * (порт {@code org.openscada.da.server.common.DataItem}, урезанный до
 * необходимого нам подмножества).
 *
 * <p>Нужен только для:
 * <ul>
 *   <li>{@link com.opcproxy.tags.chain.ChainItem#dataItemChanged(DataItem)} — chain-item'ы
 *       получают ссылку на item, чтобы вытащить {@code getInformation().getName()}
 *       (у нас persistence нет — метод de facto no-op, но сигнатура сохраняется);</li>
 *   <li>{@link com.opcproxy.tags.chain.AttributeManager} — вызывает
 *       {@link #notifyData(Variant, Map)} при изменении атрибутов.</li>
 * </ul>
 *
 * <p>Полная версия OpenSCADA содержит {@code readValue()/startWriteValue()/
 * startSetAttributes()} с {@code NotifyFuture} — мы их <b>не портируем</b>
 * (заменяем на {@code CompletableFuture} при необходимости на Этапе 9).
 */
public interface DataItem {

    /** Имя/идентификатор элемента данных (у нас — {@code Tag.getName()}). */
    DataItemInformation getInformation();

    /** Текущий снимок атрибутов (immutable для потребителя — копия). */
    Map<String, Variant> getAttributes();

    /**
     * Уведомление подписчиков об изменении значения и/или атрибутов.
     *
     * @param value новое значение или {@code null}, если изменились только атрибуты
     * @param diff  delta-атрибуты ({@code null} = удалить ключ)
     */
    void notifyData(Variant value, Map<String, Variant> diff);
}