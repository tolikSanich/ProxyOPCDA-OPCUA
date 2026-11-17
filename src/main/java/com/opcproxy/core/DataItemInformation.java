package com.opcproxy.core;

import java.util.Set;

/**
 * Аналог org.openscada.da.core.DataItemInformation.
 *
 * Идентификатор + направление «элемента данных». Используется chain-item'ами
 * (через BaseChainItemCommon.dataItemChanged) и TagValueSnapshot (имя + IODirection).
 *
 * ВАЖНО: методы getName()/getIODirection() — как в оригинале. Метод getName()
 * исторически возвращает id (это видно в javadoc оригинала). У нас это
 * Tag.getName(), который уникален в БД.
 *
 * equals/hashCode контракт: РАВНЫ, если равны имена. IODirection НЕ участвует —
 * это позволяет искать по одному имени в мапах без полного описания
 * (см. DataItemInformationBase.equals).
 */
public interface DataItemInformation {

    /** Имя (id) элемента данных. Уникально в рамках шлюза. */
    String getName();

    /**
     * Набор направлений. Никогда не null; для read-only — {INPUT};
     * для write-only — {OUTPUT}; для read-write — {INPUT, OUTPUT}.
     * Возвращённый set — unmodifiable в реализациях.
     */
    Set<IODirection> getIODirection();
}