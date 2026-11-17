package com.opcproxy.simulation;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** P0-22 + Q6: JSON-конфигурация симуляции ({@code Tag.simulationConfig}). */
public record SimulationConfig(
        SimulationMode mode,
        String value,
        Double min,
        Double max,
        Integer periodMs,
        Double probability   // Q6: вероятность true для BOOLEAN RANDOM, % (0..100)
) {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final SimulationConfig EMPTY =
            new SimulationConfig(SimulationMode.CONSTANT, "0", null, null, 1000, null);

    /** Совместимость со старыми 5-аргументными вызовами. */
    public SimulationConfig(SimulationMode mode, String value, Double min,
                            Double max, Integer periodMs) {
        this(mode, value, min, max, periodMs, null);
    }

    public static SimulationConfig parse(String json) {
        if (json == null || json.isBlank()) return EMPTY;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> raw = MAPPER.readValue(json, Map.class);
            SimulationMode mode = SimulationMode.CONSTANT;
            Object m = raw.get("mode");
            if (m != null) try { mode = SimulationMode.valueOf(m.toString().toUpperCase()); } catch (Exception ignore) {}
            return new SimulationConfig(mode, str(raw.get("value")),
                    dbl(raw.get("min")), dbl(raw.get("max")),
                    intVal(raw.get("periodMs")), dbl(raw.get("probability")));
        } catch (Exception e) {
            return EMPTY;
        }
    }

    public String toJson() {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mode", mode.name());
            if (value != null) m.put("value", value);
            if (min != null) m.put("min", min);
            if (max != null) m.put("max", max);
            if (periodMs != null) m.put("periodMs", periodMs);
            if (probability != null) m.put("probability", probability);
            return MAPPER.writeValueAsString(m);
        } catch (Exception e) { return null; }
    }

    /** Эффективная вероятность true (дефолт 50%). */
    public double effectiveProbability() {
        return probability == null ? 50.0 : Math.clamp(probability, 0.0, 100.0);
    }

    private static String str(Object o) { return o != null ? o.toString() : null; }
    private static Double dbl(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s) try { return Double.parseDouble(s); } catch (Exception ignore) {}
        return null;
    }
    private static Integer intVal(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s) try { return Integer.parseInt(s); } catch (Exception ignore) {}
        return null;
    }
}