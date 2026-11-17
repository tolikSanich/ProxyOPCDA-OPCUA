package com.opcproxy.calc;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.DataBindingPropertyAccessor;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class SpelCalcEngine {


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

        // P0-7: SimpleEvaluationContext без reflective method resolver / type locator —
// устраняет RCE (#A.getClass().forName('java.lang.Runtime')...).
// Breaking change: T(java.lang.Math).abs(...) больше не работает — используйте #abs(...).
        SimpleEvaluationContext ctx = SimpleEvaluationContext
                .forPropertyAccessors(DataBindingPropertyAccessor.forReadOnlyAccess())
                .build();

        values.forEach(ctx::setVariable);

        try {
            Class<CalcFunctionHolder> cls = CalcFunctionHolder.class;
            // Функции регистрируем как переменные с Method — SpEL вызовет их как #abs(...).
            ctx.setVariable("abs", cls.getMethod("abs", double.class));
            ctx.setVariable("min", cls.getMethod("min", double.class, double.class));
            ctx.setVariable("max", cls.getMethod("max", double.class, double.class));
            ctx.setVariable("round1", cls.getMethod("round", double.class));
            ctx.setVariable("round", cls.getMethod("round", double.class, int.class));
            ctx.setVariable("xor", cls.getMethod("xor", boolean.class, boolean.class));
            ctx.setVariable("quality", cls.getMethod("quality", String.class));
            ctx.setVariable("isGood", cls.getMethod("isGood", String.class));
            ctx.setVariable("isBad", cls.getMethod("isBad", String.class));
            ctx.setVariable("isUncertain", cls.getMethod("isUncertain", String.class));
            ctx.setVariable("timestamp", cls.getMethod("timestamp", String.class));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Calc functions registration failed", e);
        }

        try {
            CalcFunctionHolder.setAlias(aliasToTag);
            return expr.getValue(ctx);
        } finally {
            CalcFunctionHolder.clearAlias();
        }
    }


}