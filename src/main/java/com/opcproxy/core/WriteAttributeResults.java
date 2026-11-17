package com.opcproxy.core;

import java.util.LinkedHashMap;

/**
 * Результаты установки набора атрибутов — {@code Map<String, WriteAttributeResult>}
 * (порт {@code org.openscada.da.core.WriteAttributeResults}).
 * Порядок вставки сохраняется ({@link LinkedHashMap}) — для детерминированных
 * ответов REST/UI.
 */
public class WriteAttributeResults extends LinkedHashMap<String, WriteAttributeResult> {
    private static final long serialVersionUID = 1L;
}