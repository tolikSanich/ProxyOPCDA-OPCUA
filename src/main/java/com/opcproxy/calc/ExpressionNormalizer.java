package com.opcproxy.calc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Нормализация пользовательского синтаксиса (ТЗ §5.4.4).
 * <p>
 * P0-фикс: строковые литералы ('HIGH', "Level=") МАСКИРУЮТСЯ до всех замен
 * и восстанавливаются после — иначе 'HIGH' превращалось в #'HIGH' (синтаксическая
 * ошибка SpEL), а AND/OR заменялись внутри текстовых констант.
 * Плейсхолдер: \u0001<idx>\u0001 — управляющий символ не входит в \w,
 * поэтому ident-regex не трогает ни его, ни цифры индекса.
 */
public final class ExpressionNormalizer {
    private ExpressionNormalizer() {
    }

    private static final char MARK = '\u0001';

    public static String normalize(String expr) {
        if (expr == null || expr.isBlank()) return expr;

        List<String> literals = new ArrayList<>();
        String masked = maskLiterals(expr, literals);

        // 1. Ключевые слова (вне литералов — гарантировано маскировкой)
        masked = masked.replaceAll("\\bAND\\b", "and")
                .replaceAll("\\bOR\\b", "or")
                .replaceAll("\\bNOT\\b", "!")
                .replaceAll("\\bXOR\\s*\\(", "#xor(");

        // 2. round(x) с одним аргументом -> #round1(x)
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("round\\s*\\(([^(),]*)\\)").matcher(masked);
        StringBuilder sb = new StringBuilder();
        while (m.find()) m.appendReplacement(sb, "#round1(" + m.group(1) + ")");
        m.appendTail(sb);

        // 3. Голые идентификаторы -> #идентификатор (кроме ключевых слов и частей после '.')
        java.util.regex.Matcher id = java.util.regex.Pattern
                .compile("(?<![#.\\w])([A-Za-z_][A-Za-z0-9_]*)").matcher(sb.toString());
        sb = new StringBuilder();
        while (id.find()) {
            String word = id.group(1);
            String lower = word.toLowerCase(Locale.ROOT);
            boolean keyword = lower.equals("and") || lower.equals("or") || lower.equals("t")
                    || lower.equals("null") || lower.equals("true") || lower.equals("false")
                    || lower.equals("new");
            id.appendReplacement(sb, keyword ? word : "#" + word);
        }
        id.appendTail(sb);
        String afterIdent = sb.toString();

        // Унарный минус числового литерала в позиции аргумента: #abs(-5) → #abs((0-5)),
        // потому что SpEL-парсер Spring 7 не принимает "-5" первым токеном внутри ().
        // Затрагивает только случаи "-<число>" сразу после '(' или ',' — двоичный минус
        // (a - 5, 1-5) не трогается, потому что перед ним не '(' и не ','.
        afterIdent = afterIdent.replaceAll(
                "(?<=[,(])\\s*-\\s*(\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)",
                "(0-$1)");

        return unmaskLiterals(afterIdent, literals);
    }

    /**
     * Заменяет литералы '...' и "..." (включая escape-удвоение кавычек SpEL) на плейсхолдеры.
     */
    private static String maskLiterals(String s, List<String> literals) {
        StringBuilder out = new StringBuilder(s.length());
        StringBuilder cur = null;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (cur == null) {
                if (c == '\'' || c == '"') {
                    quote = c;
                    cur = new StringBuilder().append(c);
                } else out.append(c);
            } else {
                cur.append(c);
                if (c == quote) {
                    if (i + 1 < s.length() && s.charAt(i + 1) == quote) {
                        cur.append(quote);
                        i++;          // escape-удвоение ''
                    } else {
                        literals.add(cur.toString());    // литерал закрыт
                        out.append(MARK).append(literals.size() - 1).append(MARK);
                        cur = null;
                    }
                }
            }
        }
        if (cur != null) literals.add(cur.toString());   // незакрытый литерал — вернём как есть
        return out.toString();
    }

    private static String unmaskLiterals(String s, List<String> literals) {
        for (int i = 0; i < literals.size(); i++) {
            s = s.replace(MARK + String.valueOf(i) + MARK, literals.get(i));
        }
        return s;
    }
}