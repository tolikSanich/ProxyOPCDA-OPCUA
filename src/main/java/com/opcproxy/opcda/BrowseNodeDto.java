package com.opcproxy.opcda;

import java.util.List;

/**
 * Узел пространства имён OPC DA-сервера (ТЗ §5.2.6): имя, ItemID (только у
 * листа), признак ветки, дочерние узлы.
 *
 * P2-12: перенесён из rest.dto.RestDtos — зависимость opcda -> rest.dto была
 * инверсией слоёв (ТЗ §4). Доменная модель принадлежит слою opcda; REST и UI
 * её потребляют. Структура записи (имена полей JSON) НЕ изменилась —
 * REST-контракт /api/v1/connections/{id}/browse совместим на 100%.
 */
public record BrowseNodeDto(
        String name,
        String itemId,
        boolean isBranch,
        List<BrowseNodeDto> children
) {}