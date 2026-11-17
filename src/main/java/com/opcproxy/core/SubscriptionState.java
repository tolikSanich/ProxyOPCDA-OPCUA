package com.opcproxy.core;

/**
 * Состояние подписки/канала тега (патч P-C, ТЗ §5.3).
 *
 * <p>Отделено от {@code quality} ({@link String}): {@code quality} описывает
 * «качество данных», {@code subscriptionState} — «есть ли у тега живой источник
 * данных». Это различие принципиально:
 * <ul>
 *   <li>{@code Bad_NotConnected} — подписки НЕТ ({@link #DISCONNECTED});</li>
 *   <li>{@code Bad_Disabled}    — подписка ЕСТЬ, тег выключен оператором
 *       ({@link #CONNECTED});</li>
 *   <li>{@code Bad_NotFound}    — подписка НЕ УСТАНОВЛЕНА ({@link #ERROR}).</li>
 * </ul>
 * Без этого UI/MQTT/CALC не отличают «данных нет» от «данные плохие».
 *
 * <p>Конвертация из строки качества — единственная точка правды
 * ({@link #fromQuality(String)}); {@code TagRegistry.updateTagValue} и
 * {@code CalcEngineService} используют её, чтобы не дублировать маппинг.
 *
 * @see com.opcproxy.tags.TagValueSnapshot
 * @see com.opcproxy.tags.TagRegistry
 */
public enum SubscriptionState {

    /** Подписка активна (значение может быть {@code Good}, {@code Uncertain*},
     *  {@code Bad_Disabled} — тег выключен, но подписка есть). */
    CONNECTED,

    /** Транспортный канал отсутствует: {@code Bad_NotConnected},
     *  {@code Bad_DependencyUnavailable} (проброс вверх по CALC-цепочке). */
    DISCONNECTED,

    /** Ошибка установки/работы подписки: {@code Bad_NotFound},
     *  {@code Bad_CommunicationFailure}, {@code Bad_DataLost}. */
    ERROR,

    /** Тег зарегистрирован, первого значения ещё не было. */
    NOT_REGISTERED;

    /**
     * Конвертация из строки качества. Единственная точка правды.
     * Не бросает на неизвестных подкодах — возвращает {@link #ERROR}.
     *
     * @param quality строка качества OPC ({@code Good}, {@code Bad_NotConnected}, ...)
     * @return соответствующее состояние подписки; {@code null} → {@link #NOT_REGISTERED}
     */
    public static SubscriptionState fromQuality(final String quality) {
        if (quality == null) return NOT_REGISTERED;
        if (quality.startsWith("Good")) return CONNECTED;
        if (quality.startsWith("Uncertain")) return CONNECTED;
        if ("Bad_Disabled".equals(quality)) return CONNECTED;
        if ("Bad_NotConnected".equals(quality)) return DISCONNECTED;
        if ("Bad_DependencyUnavailable".equals(quality)) return DISCONNECTED;
        return ERROR;
    }
}