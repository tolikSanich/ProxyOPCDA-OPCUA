package com.opcproxy.core;

/**
 * Результат установки одного атрибута (порт {@code org.openscada.da.core.WriteAttributeResult}).
 * Используется {@link com.opcproxy.tags.chain.BaseChainItemCommon#setAttributes}.
 */
public class WriteAttributeResult {

    /** Успешная установка (singleton). */
    public static final WriteAttributeResult OK = new WriteAttributeResult(null);

    private final Throwable error;

    public WriteAttributeResult(final Throwable error) {
        this.error = error;
    }

    public boolean isError() {
        return error != null;
    }

    public Throwable getError() {
        return error;
    }

    @Override
    public String toString() {
        return isError() ? "ERROR(" + error.getMessage() + ")" : "OK";
    }
}