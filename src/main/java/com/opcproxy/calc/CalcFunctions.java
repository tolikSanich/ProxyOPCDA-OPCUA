package com.opcproxy.calc;

import com.opcproxy.tags.TagRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Статические функции, доступные в формулах как #abs(..), #min(..), #max(..), #round(..), #xor(..).
 */
@Component
@RequiredArgsConstructor
public class CalcFunctions {
    // --- Функции работы с качеством тегов (Приоритет 1) ---
    private final TagRegistry tagRegistry;

    public double abs(double v) {
        return Math.abs(v);
    }

    public double min(double a, double b) {
        return Math.min(a, b);
    }

    public double max(double a, double b) {
        return Math.max(a, b);
    }

    public  double round(double v) {
        return Math.round(v);
    }

    public  double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    public  boolean xor(boolean a, boolean b) {
        return a ^ b;
    }

    /** Качество тега как строка: "Good", "Bad_DependencyBad", и т.д. */
    public String quality(String tagName) {
        if (tagName == null || tagName.isBlank()) return "Bad_NotFound";
        return tagRegistry.getTagValueByName(tagName)
                .map(TagRegistry.TagValue::getQuality)
                .orElse("Bad_NotFound");
    }

    /** true если качество тега начинается с "Good". */
    public boolean isGood(String tagName) {
        if (tagName == null || tagName.isBlank()) return false;
        return quality(tagName).startsWith("Good");
    }

    /** true если качество тега начинается с "Bad". */
    public boolean isBad(String tagName) {
        if (tagName == null || tagName.isBlank()) return false;
        return quality(tagName).startsWith("Bad");
    }

    /** true если качество тега начинается с "Uncertain". */
    public boolean isUncertain(String tagName) {
        if (tagName == null || tagName.isBlank()) return false;
        return quality(tagName).startsWith("Uncertain");
    }

    /** Timestamp последнего обновления тега. */
    public java.time.Instant timestamp(String tagName) {
        if (tagName == null || tagName.isBlank()) return Instant.EPOCH;
        return tagRegistry.getTagValueByName(tagName)
                .map(TagRegistry.TagValue::getTimestamp)
                .orElse(java.time.Instant.EPOCH);
    }

}