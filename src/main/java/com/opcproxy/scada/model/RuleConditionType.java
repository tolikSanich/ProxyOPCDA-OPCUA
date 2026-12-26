package com.opcproxy.scada.model;

/**
 * Условие сработки правила.
 *
 * <p>ALARM_* читают chain-атрибуты реестра (LevelAlarmChainItem), а не UA
 * ExclusiveLimitAlarm. Цепочка подавляет младший уровень пары: при активном HH
 * атрибут H = false, поэтому ALARM_H не сработает — для «любой» есть ALARM_ANY.
 *
 * <p>QUALITY_BAD исключает Bad_Disabled/Bad_DisconnectedByUser (TG-02):
 * заморозка оператором — не авария. Для неё отдельное условие FROZEN
 * («Вывод параметра в ремонт» в легенде iFIX), для обрыва — QUALITY_LOST.
 */
public enum RuleConditionType {
    ALARM_HH, ALARM_H, ALARM_L, ALARM_LL, ALARM_ANY,
    QUALITY_BAD, QUALITY_LOST, FROZEN,
    VALUE_EQUALS, VALUE_GT, VALUE_LT,
    CATEGORY_ACTIVE
}