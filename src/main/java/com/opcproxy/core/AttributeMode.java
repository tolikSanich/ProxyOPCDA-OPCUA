package com.opcproxy.core;

/**
 * Аналог org.openscada.da.server.common.AttributeMode.
 *
 * Режим слияния атрибутов в TagValue.updateData(value, attrs, mode):
 *  - SET    — полная замена (старые атрибуты удаляются, даже если не пришли в updates);
 *  - UPDATE — дельта-слияние (null в updates = удалить ключ; остальные — заменить).
 *
 * Контракт совпадает с AttributesHelper.mergeAttributes / AttributesHelper.set
 * (см. org.openscada.core.utils.AttributesHelper).
 */
public enum AttributeMode {
    SET,
    UPDATE
}