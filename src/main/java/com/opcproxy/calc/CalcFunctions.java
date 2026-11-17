package com.opcproxy.calc;

import com.opcproxy.core.Quality;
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

    /** Качество тега как строка. Unknown/нет тега → "Bad_NotFound" (по контракту). */
    public String quality(String tagName) {
        if (tagName == null || tagName.isBlank()) return Quality.BAD_NOT_FOUND.code();
        return tagRegistry.getTagValueByName(tagName)
                .map(TagRegistry.TagValue::getQuality)
                .orElse(Quality.BAD_NOT_FOUND.code());
    }

    /** P-D: через {@link Quality} — единая точка правды. */
    public boolean isGood(String tagName) {
        if (tagName == null || tagName.isBlank()) return false;
        return Quality.of(quality(tagName)).isGood();
    }


    public boolean isBad(String tagName) {
        if (tagName == null || tagName.isBlank()) return false;
        return Quality.of(quality(tagName)).isBad();
    }

    public boolean isUncertain(String tagName) {
        if (tagName == null || tagName.isBlank()) return false;
        return Quality.of(quality(tagName)).isUncertain();
    }

    /** Timestamp последнего обновления тега. */
    public java.time.Instant timestamp(String tagName) {
        if (tagName == null || tagName.isBlank()) return Instant.EPOCH;
        return tagRegistry.getTagValueByName(tagName)
                .map(TagRegistry.TagValue::getTimestamp)
                .orElse(java.time.Instant.EPOCH);
    }

}