package com.opcproxy.calc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class CalcVariables {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // CalcVariables.java
    public static final Set<String> FUNCTION_NAMES = Set.of(
            "abs", "min", "max", "round", "round1", "xor",
            "quality", "isGood", "isBad", "isUncertain", "timestamp"  // ← НОВОЕ
    );

    private CalcVariables() {}

    public static Map<String, String> parse(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Map<String, String> raw = MAPPER.readValue(json,
                    new TypeReference<LinkedHashMap<String, String>>() {});
            Map<String, String> out = new LinkedHashMap<>();
            raw.forEach((k, v) -> out.put(k.trim().toUpperCase(Locale.ROOT), v.trim()));
            return out;
        } catch (Exception e) {
            return Map.of();
        }
    }

    public static boolean isValidKey(String key) {
        return key != null && key.matches("[A-Z]");
    }

    public static boolean isTagRef(String rawValue) {
        return rawValue != null && rawValue.startsWith("#") && rawValue.length() > 1;
    }

    public static String tagNameOf(String rawValue) {
        return isTagRef(rawValue) ? rawValue.substring(1).trim() : null;
    }

    public static boolean isFunction(String ref) {
        return FUNCTION_NAMES.contains(ref);
    }
}