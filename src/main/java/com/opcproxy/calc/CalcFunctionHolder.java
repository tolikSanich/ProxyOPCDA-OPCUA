package com.opcproxy.calc;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Статические методы для SpEL registerFunction(name, Method).
 * Регистрация instance-методов в SpEL 7 не работает (Function — тоже);
 * статические Method — единственный надёжный вариант.
 *
 * Динамические зависимости (TagRegistry, alias-карта A..Z) передаются через
 * статические поля + ThreadLocal — изоляция по потокам (виртуальные потоки
 * имеют свои ThreadLocal, конфликтов нет).
 */
public final class CalcFunctionHolder {

    private static volatile CalcFunctions delegate;

    private static final ThreadLocal<Map<String, String>> ALIAS =
            ThreadLocal.withInitial(HashMap::new);

    private CalcFunctionHolder() {}

    public static void setDelegate(CalcFunctions f) { delegate = f; }

    public static void setAlias(Map<String, String> aliases) {
        if (aliases == null || aliases.isEmpty()) {
            ALIAS.remove();
        } else {
            Map<String, String> m = ALIAS.get();
            m.clear();
            m.putAll(aliases);
        }
    }

    public static void clearAlias() { ALIAS.remove(); }

    private static String resolve(String name) {
        if (name == null) return null;
        return ALIAS.get().getOrDefault(name, name);
    }

    // ---- Арифметика: чистые статические методы ----
    public static double abs(double v)              { return Math.abs(v); }
    public static double min(double a, double b)    { return Math.min(a, b); }
    public static double max(double a, double b)    { return Math.max(a, b); }
    public static double round(double v)            { return Math.round(v); }
    public static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }
    public static boolean xor(boolean a, boolean b) { return a ^ b; }

    // ---- Функции качества: делегируют в CalcFunctions, с resolve алиасов ----
    public static String quality(String name) {
        return delegate != null ? delegate.quality(resolve(name)) : "Bad_NotConfigured";
    }
    public static boolean isGood(String name) {
        return delegate != null && delegate.isGood(resolve(name));
    }
    public static boolean isBad(String name) {
        return delegate != null && delegate.isBad(resolve(name));
    }
    public static boolean isUncertain(String name) {
        return delegate != null && delegate.isUncertain(resolve(name));
    }
    public static Instant timestamp(String name) {
        return delegate != null ? delegate.timestamp(resolve(name)) : Instant.EPOCH;
    }
}