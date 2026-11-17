package com.opcproxy.tags.chain.item;

import com.opcproxy.tags.chain.HiveServiceRegistry;

/**
 * Входное масштабирование (порт
 * {@code org.openscada.da.server.common.chain.item.ScaleInputItem}).
 *
 * <p>Ключи атрибутов — с префиксом {@code org.openscada.da.scale.input}:
 * {@code .factor}, {@code .raw}, {@code .error}.
 */
public class ScaleInputItem extends ScaleBaseItem {

    public ScaleInputItem(final HiveServiceRegistry serviceRegistry) {
        super(serviceRegistry);
    }

    @Override
    protected String getBase() {
        return "org.openscada.da.scale.input";
    }
}