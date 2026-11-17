package com.opcproxy.tags.chain;

import com.opcproxy.core.DataItem;
import com.opcproxy.core.Variant;
import com.opcproxy.core.WriteAttributeResults;

import java.util.Map;

/**
 * Элемент цепочки обработки (порт {@code org.openscada.da.server.common.chain.ChainItem}).
 *
 * <p>Один экземпляр может быть добавлен только к одному {@link DataItem}
 * (в нашем случае — к {@code TagValue} на Этапе 9).
 *
 * <p>Семантика {@link #process(Variant, Map)}:
 * <ul>
 *   <li>возвращает {@code null} — «значение не меняю, только атрибуты»;</li>
 *   <li>возвращает {@code Variant} — «значение заменено» (последующие chain-item'ы
 *       получают новое значение).</li>
 * </ul>
 */
public interface ChainItem {

    /** Установить набор атрибутов (обычно — через {@link AttributeBinder}). */
    WriteAttributeResults setAttributes(Map<String, Variant> attributes);

    /**
     * Обработать значение (и, возможно, атрибуты).
     *
     * @param value      текущее значение (может быть {@code Variant.NULL})
     * @param attributes текущие атрибуты (in/out — chain-item может их менять)
     * @return новое значение или {@code null} — «не менять»
     */
    Variant process(Variant value, Map<String, Variant> attributes);

    /**
     * Вызывается при назначении/снятии chain-item с data item.
     *
     * @param item data item или {@code null} при снятии
     */
    void dataItemChanged(DataItem item);

    /** Если true — binders персистентны (в нашем порте всегда {@code false}). */
    boolean isPersistent();
}