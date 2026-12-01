package com.opcproxy.ui.live;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Мини-график (спарклайн) как data-URI SVG.
 *
 * <p>Почему картинка, а не Vaadin Charts и не компонентная колонка:
 * <ul>
 *   <li>компонентная колонка = серверный компонент на каждую строку, и при
 *       138 строках это главный источник просадки при перерисовке;</li>
 *   <li>{@code <img src="data:image/svg+xml,...">} — одна строка атрибута,
 *       клиент догружает без round-trip, DOM не разрастается;</li>
 *   <li>Lumo-токены в SVG внутри img не работают (нет наследования custom
 *       properties), поэтому цвет передаётся явным rgb().</li>
 * </ul>
 */
public final class Sparkline {

    private Sparkline() {
    }

    /**
     * @param values значения в хронологическом порядке (>= 2 точек)
     * @param min    масштаб по оси Y
     * @param max    масштаб по оси Y
     * @param color  css-цвет линии
     */
    public static String of(double[] values, double min, double max, String color, int w, int h) {
        if (values == null || values.length < 2) {
            return null;
        }
        double span = max - min;
        if (!Double.isFinite(span) || span <= 0) {
            span = 1;
        }
        int n = values.length;
        double pad = 1.5;
        double innerH = h - 2 * pad;
        StringBuilder pts = new StringBuilder(n * 12);
        double lastX = 0;
        double lastY = h / 2.0;
        for (int i = 0; i < n; i++) {
            double x = n == 1 ? w / 2.0 : (w * i) / (n - 1);
            double y = pad + innerH - ((values[i] - min) / span) * innerH;
            pts.append(fmt(x)).append(',').append(fmt(y)).append(' ');
            lastX = x;
            lastY = y;
        }
        String svg = "<svg xmlns='http://www.w3.org/2000/svg' width='" + w + "' height='" + h
                + "' viewBox='0 0 " + w + " " + h + "'>"
                + "<polyline fill='none' stroke='" + color + "' stroke-width='1.2' "
                + "stroke-linejoin='round' stroke-linecap='round' points='" + pts.toString().trim()
                + "'/>"
                + "<circle cx='" + fmt(lastX) + "' cy='" + fmt(lastY) + "' r='1.6' fill='" + color + "'/>"
                + "</svg>";
        // "#" и кавычки в data-URI ломают разметку — кодируем целиком.
        return "data:image/svg+xml;charset=utf-8," + URLEncoder.encode(svg, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }
}
