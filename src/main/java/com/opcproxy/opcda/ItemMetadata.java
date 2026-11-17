package com.opcproxy.opcda;

/**
 * Метаданные OPC DA-item'а (результат {@code IOPCItemProperties::GetItemProperties}).
 *
 * <p>Заполняется {@link OpcDaClient#readItemMetadata} из свойств
 * {@code OPC_PROPERTY_*} (ID 1,2,3,4,6,100,101). Все поля nullable —
 * конкретный DA-сервер может не поддерживать часть свойств.
 *
 * <p>Используется в {@code AutoImportDialog} для:
 * <ul>
 *   <li>заполнения {@code Tag.description} реальным описанием (вместо «Автоимпорт: itemId»);</li>
 *   <li>заполнения {@code Tag.attributes} пресетами {@code highPreset/lowPreset}
 *       из {@code HIGH_EU/LOW_EU} (цепочка {@code LevelAlarmChainItem});</li>
 *   <li>уточнения {@code Tag.dataType} через {@code canonicalType} (если сервер его отдаёт).</li>
 * </ul>
 *
 * @param description          описание тега (ID 1) — например, «Уровень топлива в баке, %»
 * @param canonicalVariantType canonical data type (ID 2) — {@code VT_*} short (например, 5=VT_R8)
 * @param scanRateMs           «быстрейший» scan rate сервера (ID 4)
 * @param accessRights         битовая маска (ID 3): 1=readable, 2=writable
 * @param euUnits              инженерные единицы (ID 6) — «°C», «бар», «%»
 * @param highEU               верхняя граница EU (ID 100)
 * @param lowEU                нижняя граница EU (ID 101)
 */
public record ItemMetadata(
        String description,
        Short canonicalVariantType,
        Long scanRateMs,
        Integer accessRights,
        String euUnits,
        Double highEU,
        Double lowEU
) {

    public static final ItemMetadata EMPTY =
            new ItemMetadata(null, null, null, null, null, null, null);

    /** Описание задано (не пустое). */
    public boolean hasDescription() {
        return description != null && !description.isBlank();
    }

    /** EU-диапазон задан (обе границы). */
    public boolean hasEURange() {
        return highEU != null && lowEU != null;
    }

    /** Readable (бит 0 маски accessRights). */
    public boolean isReadable() {
        return accessRights != null && (accessRights & 0x01) != 0;
    }

    /** Writable (бит 1 маски accessRights). */
    public boolean isWritable() {
        return accessRights != null && (accessRights & 0x02) != 0;
    }
}