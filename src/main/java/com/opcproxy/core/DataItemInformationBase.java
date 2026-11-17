package com.opcproxy.core;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Аналог org.openscada.da.server.common.DataItemInformationBase.
 *
 * Отличия от оригинала:
 *  - equals/hashCode по имени (как в оригинале) — iodirection НЕ участвует.
 *    Это критично для будущего DataItem-реестра: lookupItem(new ...("id"))
 *    должен найти item, даже если iodirection отличается.
 *  - Дефолтный ctor — INPUT.
 *  - Копирующий ctor — для клонирования из DataItemInformation.
 *  - getIODirection() возвращает unmodifiable set; внутри хранится EnumSet.
 */
public class DataItemInformationBase implements DataItemInformation {

    private final String name;
    private final EnumSet<IODirection> iodirection;

    public DataItemInformationBase(final String name) {
        this(name, EnumSet.of(IODirection.INPUT));
    }

    public DataItemInformationBase(final String name, final Set<IODirection> iodirection) {
        this.name = Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("DataItem name must not be blank");
        }
        if (iodirection == null || iodirection.isEmpty()) {
            this.iodirection = EnumSet.noneOf(IODirection.class);
        } else {
            this.iodirection = EnumSet.copyOf(iodirection);
        }
    }

    /** Копирующий ctor (для клонирования). */
    public DataItemInformationBase(final DataItemInformation info) {
        this(Objects.requireNonNull(info, "info").getName(), info.getIODirection());
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Set<IODirection> getIODirection() {
        return Collections.unmodifiableSet(iodirection);
    }

    /** equals — ТОЛЬКО по имени (контракт оригинала). */
    @Override
    public boolean equals(final Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DataItemInformation)) {
            return false;
        }
        return Objects.equals(name, ((DataItemInformation) o).getName());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(name);
    }

    @Override
    public String toString() {
        return "DataItemInformationBase{name='" + name + "', iodirection=" + iodirection + "}";
    }
}