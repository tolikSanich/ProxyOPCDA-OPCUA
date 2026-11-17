package com.opcproxy.core.utils;

import com.opcproxy.core.Variant;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Порт {@code org.openscada.core.utils.AttributesHelper}.
 *
 * <p>Семантика полностью сохранена:
 * <ul>
 *   <li>{@link #mergeAttributes(Map, Map, Map)} — delta-merge с {@code null}/{@code Variant.NULL} = удалить ключ;</li>
 *   <li>{@link #mergeAttributes(Map, Map, boolean)} — при {@code initial=true} сначала {@code clear()};</li>
 *   <li>{@link #set(Map, Map, Map)} — полная замена по новому набору;</li>
 *   <li>{@link #diff(Map, Map)} — реальные изменения между source и target.</li>
 * </ul>
 */
public final class AttributesHelper {

    private AttributesHelper() {
    }

    public static void mergeAttributes(final Map<String, Variant> target,
                                       final Map<String, Variant> change,
                                       final Map<String, Variant> diff) {
        if (change == null) return;
        for (final Map.Entry<String, Variant> entry : change.entrySet()) {
            if (entry.getKey() == null) continue;
            if (entry.getValue() == null || entry.getValue().isNull()) {
                if (target.containsKey(entry.getKey())) {
                    target.remove(entry.getKey());
                    if (diff != null) diff.put(entry.getKey(), null);
                }
            } else {
                if (diff != null && !target.containsKey(entry.getKey())) {
                    diff.put(entry.getKey(), entry.getValue());
                } else if (diff != null && !target.get(entry.getKey()).equals(entry.getValue())) {
                    diff.put(entry.getKey(), entry.getValue());
                }
                target.put(entry.getKey(), entry.getValue());
            }
        }
    }

    public static void mergeAttributes(final Map<String, Variant> target,
                                       final Map<String, Variant> change) {
        mergeAttributes(target, change, null);
    }

    public static void mergeAttributes(final Map<String, Variant> target,
                                       final Map<String, Variant> diff,
                                       final boolean initial) {
        if (initial) target.clear();
        mergeAttributes(target, diff);
    }

    public static void set(final Map<String, Variant> target,
                           Map<String, Variant> attributes,
                           final Map<String, Variant> diff) {
        if (attributes == null) attributes = Collections.emptyMap();
        final Set<String> initialSet = new HashSet<>(target.keySet());
        for (final Map.Entry<String, Variant> entry : attributes.entrySet()) {
            if (target.containsKey(entry.getKey())) {
                if (entry.getValue() == null || entry.getValue().isNull()) {
                    target.remove(entry.getKey());
                    diff.put(entry.getKey(), null);
                } else if (!target.get(entry.getKey()).equals(entry.getValue())) {
                    diff.put(entry.getKey(), entry.getValue());
                    target.put(entry.getKey(), entry.getValue());
                }
                initialSet.remove(entry.getKey());
            } else if (entry.getValue() != null && !entry.getValue().isNull()) {
                diff.put(entry.getKey(), entry.getValue());
                target.put(entry.getKey(), entry.getValue());
            }
        }
        for (final String key : initialSet) {
            target.remove(key);
            diff.put(key, null);
        }
    }

    public static Map<String, Variant> diff(Map<String, Variant> source,
                                            final Map<String, Variant> target) {
        final Map<String, Variant> result;
        if (target != null) result = new HashMap<>(target);
        else result = Collections.emptyMap();
        if (source == null) source = Collections.emptyMap();

        final Set<String> removeSet = new HashSet<>();
        for (final Map.Entry<String, Variant> entry : source.entrySet()) {
            final Variant value = result.get(entry.getKey());
            if (value == null) {
                result.put(entry.getKey(), null);
            } else if (value.equals(entry.getValue())) {
                removeSet.add(entry.getKey());
            }
        }
        for (final String key : removeSet) result.remove(key);
        return result;
    }
}