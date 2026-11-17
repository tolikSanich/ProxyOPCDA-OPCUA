package com.opcproxy.core;

/**
 * Аналог org.openscada.core.NotConvertableException.
 */
public class NotConvertableException extends Exception {
    private static final long serialVersionUID = 1L;

    public NotConvertableException(final Object value) {
        super(String.format("Value (%s) not convertable", value));
    }
}