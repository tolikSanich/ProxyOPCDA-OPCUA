package com.opcproxy.tags.chain;

import com.opcproxy.core.AttributeMode;
import com.opcproxy.core.DataItem;
import com.opcproxy.core.Variant;
import com.opcproxy.core.utils.AttributesHelper;

import java.util.HashMap;
import java.util.Map;

/**
 * Менеджер вторичных атрибутов (порт
 * {@code org.openscada.da.server.common.AttributeManager}).
 *
 * <p>Хранит «вторичные» атрибуты (после цепочки) и уведомляет
 * {@link DataItem#notifyData} при реальном изменении.
 *
 * <p><b>Отличие от оригинала:</b> принимает {@link DataItem} (интерфейс),
 * а не {@code DataItemBase} — упрощает интеграцию с {@code TagValue} (Этап 9).
 *
 * <p>Будет использоваться на Этапе 9 (P-E) для публикации атрибутов
 * в {@code TagValueSnapshot.attributes}. На Этапах 7–8 — класс готов,
 * но не задействован.
 */
public class AttributeManager {

    private final DataItem item;
    private final Map<String, Variant> attributes = new HashMap<>();

    public AttributeManager(final DataItem item) {
        this.item = item;
    }

    public Map<String, Variant> getCopy() {
        return new HashMap<>(attributes);
    }

    public Map<String, Variant> get() {
        return attributes;
    }

    public void update(final Variant value, final Map<String, Variant> updates,
                       AttributeMode mode) {
        if (mode == null) mode = AttributeMode.UPDATE;
        switch (mode) {
            case SET -> set(value, updates);
            case UPDATE -> update(value, updates);
        }
    }

    public void update(final Variant value, final Map<String, Variant> updates) {
        Map<String, Variant> diff = new HashMap<>();
        synchronized (attributes) {
            AttributesHelper.mergeAttributes(attributes, updates, diff);
            if (value != null || !diff.isEmpty()) {
                if (diff.isEmpty()) diff = null;
                item.notifyData(value, diff);
            }
        }
    }

    public void set(final Variant value, final Map<String, Variant> values) {
        Map<String, Variant> diff = new HashMap<>();
        synchronized (attributes) {
            AttributesHelper.set(attributes, values, diff);
            if (value != null || !diff.isEmpty()) {
                if (diff.isEmpty()) diff = null;
                item.notifyData(value, diff);
            }
        }
    }

    public void update(final String name, final Variant value) {
        final Map<String, Variant> updates = new HashMap<>();
        updates.put(name, value);
        update(null, updates);
    }
}