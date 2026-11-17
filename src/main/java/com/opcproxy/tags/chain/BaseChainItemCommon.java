package com.opcproxy.tags.chain;

import com.opcproxy.core.DataItem;
import com.opcproxy.core.Variant;
import com.opcproxy.core.WriteAttributeResult;
import com.opcproxy.core.WriteAttributeResults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Базовый класс chain-item'а (упрощённый порт
 * {@code org.openscada.da.server.common.chain.BaseChainItemCommon}).
 *
 * <p><b>Отличия от оригинала:</b>
 * <ul>
 *   <li>Убрана persistence (`ChainStorageService`/`HiveService`) —
 *       {@code serviceRegistry} принимается, но не используется;
 *       {@link #isPersistent()} всегда {@code false}.</li>
 *   <li>{@link #dataItemChanged(DataItem)} — no-op (itemId не нужен без persistence).</li>
 *   <li>Binder'ы — только в памяти. Настройки сохраняются через
 *       {@code Tag.attributes} JSON (Этап 9, P-E).</li>
 * </ul>
 *
 * <p><b>Публичный контракт сохранён</b> — методы, которые используют
 * {@code LevelAlarmChainItem}/{@code ScaleInputItem}/{@code AutoTimestampChainItem}:
 * {@link #addBinder(String, AttributeBinder)}, {@link #setReservedAttributes(String...)},
 * {@link #addAttributes(Map)}, {@link #removeBinder(String)}.
 */
public abstract class BaseChainItemCommon implements ChainItem {

    private static final Logger log = LoggerFactory.getLogger(BaseChainItemCommon.class);

    /** Не используется (persistence нет), но оставлен как параметр для совместимости. */
    @SuppressWarnings("unused")
    protected HiveServiceRegistry serviceRegistry;

    private final Set<String> reservedAttributes = new HashSet<>();
    private final Map<String, AttributeBinder> binders = new HashMap<>();

    public BaseChainItemCommon(final HiveServiceRegistry serviceRegistry) {
        this.serviceRegistry = serviceRegistry;
    }

    /**
     * No-op в нашем порте: persistence отсутствует. Сигнатура сохранена
     * для совместимости с {@link ChainItem#dataItemChanged(DataItem)}.
     */
    @Override
    public void dataItemChanged(final DataItem item) {
        // no-op
    }

    @Override
    public WriteAttributeResults setAttributes(final Map<String, Variant> attributes) {
        final WriteAttributeResults results = new WriteAttributeResults();
        if (attributes == null) return results;

        for (final Map.Entry<String, Variant> entry : attributes.entrySet()) {
            if (reservedAttributes.contains(entry.getKey())) {
                results.put(entry.getKey(),
                        new WriteAttributeResult(new Exception("Attribute may not be set")));
            } else if (binders.containsKey(entry.getKey())) {
                try {
                    binders.get(entry.getKey()).bind(entry.getValue());
                    results.put(entry.getKey(), WriteAttributeResult.OK);
                } catch (final Throwable e) {
                    results.put(entry.getKey(), new WriteAttributeResult(e));
                }
            }
        }
        return results;
    }

    public void setReservedAttributes(final String... reservedAttributes) {
        this.reservedAttributes.addAll(Arrays.asList(reservedAttributes));
    }

    public void addBinder(final String name, final AttributeBinder binder) {
        this.binders.put(name, binder);
    }

    public void removeBinder(final String name) {
        this.binders.remove(name);
    }

    /**
     * Добавляет к {@code attributes} текущие значения всех binder'ов.
     * Вызывается chain-item'ами в конце {@link ChainItem#process} —
     * атрибуты становятся видны потребителю.
     */
    public void addAttributes(final Map<String, Variant> attributes) {
        for (final Map.Entry<String, AttributeBinder> entry : binders.entrySet()) {
            attributes.put(entry.getKey(), entry.getValue().getAttributeValue());
        }
    }

    @Override
    public boolean isPersistent() {
        return false;
    }
}