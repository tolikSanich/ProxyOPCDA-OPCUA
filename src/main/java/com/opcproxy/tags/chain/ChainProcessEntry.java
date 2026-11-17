package com.opcproxy.tags.chain;

import com.opcproxy.core.IODirection;

import java.util.EnumSet;

/**
 * Пара «когда × что» в цепочке обработки (порт
 * {@code org.openscada.da.server.common.chain.ChainProcessEntry}).
 *
 * <p>Равенство — по {@link #getWhat()} (как в оригинале): один и тот же
 * chain-item не может быть дважды в цепочке, даже с разными направлениями.
 * При необходимости разных направлений — два экземпляра item'а.
 */
public class ChainProcessEntry {

    private EnumSet<IODirection> when = EnumSet.noneOf(IODirection.class);
    private ChainItem what = null;

    public ChainProcessEntry() {
    }

    public ChainProcessEntry(final EnumSet<IODirection> when, final ChainItem what) {
        this.when = when;
        this.what = what;
    }

    public ChainItem getWhat() {
        return what;
    }

    public void setWhat(final ChainItem what) {
        this.what = what;
    }

    public EnumSet<IODirection> getWhen() {
        return when;
    }

    public void setWhen(final EnumSet<IODirection> when) {
        this.when = when;
    }

    @Override
    public int hashCode() {
        return 31 + (what == null ? 0 : what.hashCode());
    }

    @Override
    public boolean equals(final Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final ChainProcessEntry other = (ChainProcessEntry) obj;
        return what == null ? other.what == null : what.equals(other.what);
    }
}