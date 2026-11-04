package com.opcproxy.calc;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.TypeLocator;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class SpelCalcEngine {

    private static final Set<String> ALLOWED_TYPES = Set.of(
            "java.lang.Math",
            "java.lang.Double",
            "java.lang.Integer",
            "java.lang.Long",
            "java.lang.Boolean",
            "java.lang.String",
            "java.time.Duration",
            "java.time.Instant");

    private static final int MAX_EXPRESSION_LENGTH = 2000;

    private final com.opcproxy.tags.TagRegistry tagRegistry;
    private final CalcFunctions calcFunctions;
    private final ExpressionParser parser = new SpelExpressionParser();

    private final Map<Long, Expression> compiledCache = new ConcurrentHashMap<>();
    private final Map<Long, String> cacheSources = new ConcurrentHashMap<>();

    public SpelCalcEngine(com.opcproxy.tags.TagRegistry tagRegistry,
                          CalcFunctions calcFunctions) {
        this.tagRegistry = tagRegistry;
        this.calcFunctions = calcFunctions;
        CalcFunctionHolder.setDelegate(calcFunctions);
    }

    public Expression compile(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("Формула пуста");
        }
        if (expression.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException("Формула длиннее " + MAX_EXPRESSION_LENGTH + " символов");
        }
        try {
            return parser.parseExpression(ExpressionNormalizer.normalize(expression));
        } catch (Exception e) {
            throw new IllegalArgumentException("Синтаксическая ошибка в формуле: " + e.getMessage(), e);
        }
    }

    public void invalidate(Long tagId) { compiledCache.remove(tagId); }

    /** Обратная совместимость (без алиасов). */
    public Object evaluate(Long tagId, String expression, Map<String, Object> values) {
        return evaluate(tagId, expression, values, Map.of());
    }

    /**
     * Алиасы A..Z → имя тега учитываются в функциях качества (#quality('A')
     * при {"A":"#Tank1"} вызовет quality("Tank1")).
     */
    public Object evaluate(Long tagId, String expression,
                           Map<String, Object> values,
                           Map<String, String> aliasToTag) {

        Expression expr = compiledCache.get(tagId);
        String cachedSrc = cacheSources.get(tagId);
        if (expr == null || !expression.equals(cachedSrc)) {
            expr = compile(expression);
            compiledCache.put(tagId, expr);
            cacheSources.put(tagId, expression);
        }

        StandardEvaluationContext ctx = new StandardEvaluationContext();
        values.forEach(ctx::setVariable);

        try {
            Class<CalcFunctionHolder> cls = CalcFunctionHolder.class;
            // registerFunction(name, static Method) — единственный API SpEL 7,
            // который ГАРАНТИРОВАННО вызывает функцию как #name(args).
            ctx.registerFunction("abs",         cls.getMethod("abs", double.class));
            ctx.registerFunction("min",         cls.getMethod("min", double.class, double.class));
            ctx.registerFunction("max",         cls.getMethod("max", double.class, double.class));
            ctx.registerFunction("round1",      cls.getMethod("round", double.class));
            ctx.registerFunction("round",       cls.getMethod("round", double.class, int.class));
            ctx.registerFunction("xor",         cls.getMethod("xor", boolean.class, boolean.class));
            ctx.registerFunction("quality",     cls.getMethod("quality", String.class));
            ctx.registerFunction("isGood",      cls.getMethod("isGood", String.class));
            ctx.registerFunction("isBad",       cls.getMethod("isBad", String.class));
            ctx.registerFunction("isUncertain", cls.getMethod("isUncertain", String.class));
            ctx.registerFunction("timestamp",   cls.getMethod("timestamp", String.class));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Calc functions registration failed", e);
        }

        ctx.setTypeLocator(new SpelWhitelistTypeLocator());
        ctx.setConstructorResolvers(List.of());

        try {
            CalcFunctionHolder.setAlias(aliasToTag);   // A → Tank1 для #quality('A')
            return expr.getValue(ctx);
        } finally {
            CalcFunctionHolder.clearAlias();
        }
    }

    private static String str(Object a) { return a == null ? null : a.toString(); }

    private static class SpelWhitelistTypeLocator implements TypeLocator {
        @Override
        public Class<?> findType(String typeName) {
            if (ALLOWED_TYPES.contains(typeName)) {
                try { return Class.forName(typeName); }
                catch (ClassNotFoundException e) {
                    throw new IllegalArgumentException("Класс не найден: " + typeName);
                }
            }
            throw new IllegalArgumentException(
                    "Класс '" + typeName + "' не входит в белый список формул. " +
                            "Разрешены: " + ALLOWED_TYPES);
        }
    }
}