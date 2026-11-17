package com.opcproxy.calc;

import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * P0-7: SpEL RCE — reflective chains и T(...) должны быть заблокированы
 * SimpleEvaluationContext'ом.
 */
class SpelInjectionTest {

    private SpelCalcEngine engine;

    @BeforeEach
    void setUp() {
        TagRepository repo = mock(TagRepository.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        TagRegistry registry = new TagRegistry(publisher, repo);
        CalcFunctions functions = new CalcFunctions(registry);
        // Конструктор SpelCalcEngine(TagRegistry, CalcFunctions)
        engine = new SpelCalcEngine(registry, functions);
    }

    @Test
    void getClass_chain_blocked() {
        // #A.getClass() — reflective method resolver отсутствует
        assertThrows(Exception.class, () ->
                engine.evaluate(1L,
                        "#A.getClass().forName('java.lang.Runtime')",
                        Map.of("A", 1), Map.of()));
    }

    @Test
    void T_type_locator_blocked() {
        // T(java.lang.Runtime) — type locator отсутствует
        assertThrows(Exception.class, () ->
                engine.evaluate(1L, "T(java.lang.Runtime).getRuntime()", Map.of(), Map.of()));
    }

    @Test
    void process_builder_blocked() {
        // Ещё один вектор через Runtime.exec
        assertThrows(Exception.class, () ->
                engine.evaluate(1L,
                        "#A.class.forName('java.lang.Runtime').getRuntime().exec('calc')",
                        Map.of("A", ""), Map.of()));
    }

    @Test
    void allowed_functions_still_work() {
        // #abs доступен, как и было — простой вызов проходит без исключения
        Object result = engine.evaluate(1L, "#abs(-5)", Map.of(), Map.of());
        // результат — double (CalcFunctionHolder.abs(double))
        org.junit.jupiter.api.Assertions.assertEquals(5.0,
                ((Number) result).doubleValue(), 1e-9);
    }
}