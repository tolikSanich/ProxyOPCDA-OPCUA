package com.opcproxy.simulation;

/**
 * P0-22: как UA-клиенты видят симуляцию.
 * <ul>
 *   <li>{@link #UNCERTAIN_SUBSTITUTED} — StatusCode = Uncertain_SubstituteValue (0x40930000);
 *       фильтр Good-only отбросит; CALC-каскад пометит как Uncertain.</li>
 *   <li>{@link #GOOD_MARKER} — StatusCode = Good; факт симуляции виден только через
 *       UA property {@code Simulation=true} / MQTT {@code "simulated":true}.</li>
 * </ul>
 */
public enum SimulationQualityMode {
    UNCERTAIN_SUBSTITUTED,
    GOOD_MARKER
}