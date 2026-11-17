package com.opcproxy.core;

/**
 * Аналог org.openscada.core.NullValueException.
 * Бросается при попытке привести Variant.NULL к конкретному типу.
 */
public class NullValueException extends Exception {
    private static final long serialVersionUID = 1L;

    public NullValueException() {
        super("Null value");
    }
}