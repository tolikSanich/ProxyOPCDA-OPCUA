package com.opcproxy.ui.components;

import com.vaadin.flow.component.html.Div;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Линейный график на чистом inline-SVG: без Vaadin Charts, без лицензии, без
 * JS-библиотек и без round-trip за дашбордом.
 *
 * <p>Почему SVG в DOM, а не {@code <img>} (как спарклайн в таблице): здесь
 * узлов один-два на экран, зато inline-SVG наследует Lumo custom properties —
 * цвета автоматически корректны и в светлой, и в тёмной теме.
 *
 * <p>Задержка отрисовки: сервер отдаёт готовую строку разметки, клиент делает
 * layout/paint одного SVG. Никаких сетевых запросов на масштабирование, ни
 * одной перерисовки таблицы при открытии графика.
 */
public final class TrendChart extends Div {

    private static final int W = 660;
    private static final int H = 210;
    private static final int PAD_L = 46;
    private static final int PAD_R = 12;
    private static final int PAD_T = 12;
    private static final int PAD_B = 22;
    private static final int MAX_POINTS = 900;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private long[] ts = new long[0];
    private double[] vs = new double[0];
    private Double highHigh;
    private Double high;
    private Double low;
    private Double lowLow;
    private String unit = "";

    public TrendChart() {
        getElement().getClassList().add("opc-chart");
        getElement().getStyle()
                .set("display", "block")
                .set("min-width", "0")
                .set("line-height", "0");
    }

    public TrendChart setUnit(String unit) {
        this.unit = unit == null ? "" : unit;
        return this;
    }

    /** Пределы Level-аларма: рисуем пунктиром, домен по оси Y их учитывает. */
    public TrendChart setThresholds(Double highHigh, Double high, Double low, Double lowLow) {
        this.highHigh = highHigh;
        this.high = high;
        this.low = low;
        this.lowLow = lowLow;
        return this;
    }

    public TrendChart setData(long[] timeMs, double[] values) {
        this.ts = timeMs == null ? new long[0] : timeMs;
        this.vs = values == null ? new double[0] : values;
        render();
        return this;
    }

    public boolean hasData() {
        return vs != null && vs.length > 1;
    }

    public double min() {
        return reduce(0);
    }

    public double max() {
        return reduce(1);
    }

    public double avg() {
        if (!hasData()) {
            return Double.NaN;
        }
        double s = 0;
        for (double v : vs) {
            s += v;
        }
        return s / vs.length;
    }

    public double last() {
        return hasData() ? vs[vs.length - 1] : Double.NaN;
    }

    // ------------------------------------------------------------------

    private double reduce(int what) {
        if (!hasData()) {
            return Double.NaN;
        }
        double best = vs[0];
        for (double v : vs) {
            if (what == 0 ? v < best : v > best) {
                best = v;
            }
        }
        return best;
    }

    private void render() {
        if (!hasData()) {
            getElement().setProperty("innerHTML",
                    "<div style=\"height:" + H + "px;display:flex;align-items:center;"
                            + "justify-content:center;color:var(--lumo-tertiary-text-color);"
                            + "font:500 12px var(--lumo-font-family)\">нет точек в выбранном окне</div>");
            return;
        }

        double dMin = min();
        double dMax = max();
        for (Double t : new Double[]{highHigh, high, low, lowLow}) {
            if (t != null) {
                dMin = Math.min(dMin, t);
                dMax = Math.max(dMax, t);
            }
        }
        if (dMax - dMin <= 1e-12) {
            double pad = Math.abs(dMax) * 0.05;
            pad = pad < 1e-9 ? 1 : pad;
            dMin -= pad;
            dMax += pad;
        }
        double pad = (dMax - dMin) * 0.08;
        dMin -= pad;
        dMax += pad;

        final int iw = W - PAD_L - PAD_R;
        final int ih = H - PAD_T - PAD_B;
        final int n = vs.length;
        int stride = Math.max(1, n / MAX_POINTS);

        StringBuilder sb = new StringBuilder(n * 14 + 512);
        sb.append("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 ").append(W).append(' ')
                .append(H).append("' ")
                .append("style='width:100%;height:auto;max-height:260px;display:block'>");
        sb.append("<defs><linearGradient id='opcFill' x1='0' y1='0' x2='0' y2='1'>")
                .append("<stop offset='0%' stop-color='var(--lumo-primary-color)' stop-opacity='.22'/>")
                .append("<stop offset='100%' stop-color='var(--lumo-primary-color)' stop-opacity='0'/>")
                .append("</linearGradient></defs>");

        // Горизонтальная сетка + подписи оси Y.
        for (int g = 0; g <= 3; g++) {
            double frac = g / 3.0;
            double yVal = dMax - frac * (dMax - dMin);
            double y = PAD_T + frac * ih;
            sb.append("<line x1='").append(PAD_L).append("' y1='").append(f(y))
                    .append("' x2='").append(W - PAD_R).append("' y2='").append(f(y))
                    .append("' stroke='var(--lumo-contrast-10pct)' stroke-width='1'/>");
            sb.append("<text x='").append(PAD_L - 6).append("' y='").append(f(y + 3.5))
                    .append("' text-anchor='end' fill='var(--lumo-tertiary-text-color)' ")
                    .append("style=\"font:500 10px var(--lumo-font-family)\">").append(num(yVal))
                    .append("</text>");
        }

        // Пределы аларма.
        threshold(sb, lowLow, dMin, dMax, ih, "LL", "var(--lumo-error-color)");
        threshold(sb, low, dMin, dMax, ih, "L", "var(--lumo-warning-color)");
        threshold(sb, high, dMin, dMax, ih, "H", "var(--lumo-warning-color)");
        threshold(sb, highHigh, dMin, dMax, ih, "HH", "var(--lumo-error-color)");

        // Area + линия.
        StringBuilder line = new StringBuilder(n * 12);
        for (int i = 0; i < n; i += stride) {
            double x = PAD_L + (n == stride ? iw / 2.0 : iw * (double) i / (n - 1));
            double y = PAD_T + ih - ((vs[i] - dMin) / (dMax - dMin)) * ih;
            line.append(f(x)).append(',').append(f(y)).append(' ');
        }
        double lastX = PAD_L + iw;
        double lastY = PAD_T + ih - ((vs[n - 1] - dMin) / (dMax - dMin)) * ih;
        line.append(f(lastX)).append(',').append(f(lastY));
        String pts = line.toString().trim();
        sb.append("<polygon fill='url(#opcFill)' points='")
                .append(f(PAD_L)).append(',').append(f(PAD_T + ih)).append(' ')
                .append(pts).append(' ')
                .append(f(lastX)).append(',').append(f(PAD_T + ih)).append("'/>");
        sb.append("<polyline fill='none' stroke='var(--lumo-primary-color)' stroke-width='1.6' ")
                .append("stroke-linejoin='round' stroke-linecap='round' points='").append(pts).append("'/>");
        sb.append("<circle cx='").append(f(lastX)).append("' cy='").append(f(lastY))
                .append("' r='3' fill='var(--lumo-primary-color)' stroke='var(--lumo-base-color)' ")
                .append("stroke-width='1.5'/>");

        // Подписи оси X.
        String t0 = ts.length > 0 ? TIME.format(Instant.ofEpochMilli(ts[0])) : "";
        String t1 = TIME.format(Instant.ofEpochMilli(ts[ts.length - 1]));
        sb.append("<text x='").append(PAD_L).append("' y='").append(H - 6)
                .append("' fill='var(--lumo-tertiary-text-color)' ")
                .append("style=\"font:500 10px var(--lumo-font-family)\">").append(esc(t0)).append("</text>");
        sb.append("<text x='").append(W - PAD_R).append("' y='").append(H - 6)
                .append("' text-anchor='end' fill='var(--lumo-tertiary-text-color)' ")
                .append("style=\"font:500 10px var(--lumo-font-family)\">").append(esc(t1)).append("</text>");
        sb.append("</svg>");
        getElement().setProperty("innerHTML", sb.toString());
    }

    private static void threshold(StringBuilder sb, Double v, double dMin, double dMax,
                                  int ih, String label, String color) {
        if (v == null || v < dMin || v > dMax) {
            return;
        }
        double y = PAD_T + ih - ((v - dMin) / (dMax - dMin)) * ih;
        sb.append("<line x1='").append(PAD_L).append("' y1='").append(f(y))
                .append("' x2='").append(W - PAD_R).append("' y2='").append(f(y))
                .append("' stroke='").append(color).append("' stroke-width='1' ")
                .append("stroke-dasharray='4 3' opacity='.85'/>");
        sb.append("<text x='").append(W - PAD_R - 2).append("' y='").append(f(y - 3))
                .append("' text-anchor='end' fill='").append(color).append("' ")
                .append("style=\"font:700 9px var(--lumo-font-family)\">").append(label).append("</text>");
    }

    private String num(double v) {
        double a = Math.abs(v);
        String s;
        if (a >= 10000) {
            s = String.format(java.util.Locale.ROOT, "%.0f", v);
        } else if (a >= 100) {
            s = String.format(java.util.Locale.ROOT, "%.1f", v);
        } else {
            s = String.format(java.util.Locale.ROOT, "%.2f", v);
        }
        return unit.isEmpty() ? s : s + " " + unit;
    }

    private static String f(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Для заголовка диалога: «12.4 · мин 10.1 · макс 15.2». */
    public String summaryText() {
        if (!hasData()) {
            return "—";
        }
        return num(last()) + "  ·  мин " + num(min()) + "  ·  макс " + num(max());
    }

    /** Для подписи «локальное время» в диалоге. */
    public String firstTimeLabel() {
        return ts.length == 0 ? ""
                : LocalTime.ofInstant(Instant.ofEpochMilli(ts[0]), ZoneId.systemDefault()).toString();
    }
}
