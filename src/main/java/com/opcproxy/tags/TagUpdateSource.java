package com.opcproxy.tags;

/**
 * P0-22: источник обновления значения — для guard'а в TagRegistry.
 * <ul>
 *   <li>DA/CALC — при {@code simulated=true} пишутся ТОЛЬКО в underlying;</li>
 *   <li>SIMULATION — видимое значение (когда simulated=true);</li>
 *   <li>SYSTEM — Bad_Disabled/Notification (всегда видимое).</li>
 * </ul>
 */
public enum TagUpdateSource {
    DA, CALC, SIMULATION, SYSTEM
}