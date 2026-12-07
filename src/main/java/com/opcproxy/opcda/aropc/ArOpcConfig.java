package com.opcproxy.opcda.aropc;

import java.util.List;

/**
 * Модель конфигурации arOPC после парсинга (см. ArOpcConfigParser).
 */
public record ArOpcConfig(
        List<DaServerDef> daServers,
        List<TopGroup> topGroups,
        List<Device> devices,
        List<Issue> issues
) {

    /** Определение из <opcdaservers><server …>. */
    public record DaServerDef(String name, String host, String progId, String delim, boolean syncOnly) {
    }

    /** Корневая группа из <groups><group …> (владелец устройства). */
    public record TopGroup(String name, String parent) {
    }

    /** Группа тегов устройства; идентичность — полный путь через '.'. */
    public record GroupDef(String path, String parentPath, boolean active) {
    }

    /** Тег устройства type="opcdaserver". */
    public record TagDef(
            String name,        // имя (обрезано — в файлах arOPC бывают хвостовые пробелы)
            String vtName,      // канонический VT_* по атрибуту type; null = неизвестный код (НЕ подставлять STRING, D-01)
            String groupPath,   // путь группы ('.'), null = группа не указана
            String description, // desc, &#xA;/&quot; развёрнуты; null = нет
            int periodMs,
            boolean writable,   // access="0"
            String itemId       // itemid (обрезано)
    ) {
    }

    /** Устройство type="opcdaserver". */
    public record Device(
            String name,
            String description,   // атрибут description устройства (у тегов — desc)
            boolean enabled,      // enable="-1"
            String ownerPath,     // owner="OPCDA.DKS" или null
            String opcName,
            int updateRateMs,
            String delim,         // разделитель itemid исходного DA-сервера (справочно)
            boolean syncOnly,     // synconly из определения (→ disableAsync20)
            String host,          // из opcdaservers; null, если opcname не разрешился
            String progId,        // из opcdaservers либо сам opcname
            List<GroupDef> groups,
            List<TagDef> tags
    ) {
    }

    /** Замечание парсера. */
    public record Issue(Severity severity, String source, String message) {
        public enum Severity { WARN, SKIP, ERROR }
    }
}