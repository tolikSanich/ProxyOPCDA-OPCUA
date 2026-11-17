package com.opcproxy.calc;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.tags.TagValueSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CalcEngineServiceDependencyTest {

    private TagRegistry registry;
    private CalcDependencyValidator validator;
    private CalcEngineService service;

    @BeforeEach
    void setUp() {
        TagRepository repo = mock(TagRepository.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        registry = new TagRegistry(publisher, repo);
        validator = mock(CalcDependencyValidator.class);
        SpelCalcEngine engine = mock(SpelCalcEngine.class);
        service = new CalcEngineService(repo, registry, engine, validator);
    }

    private Tag calcTag() {
        Tag t = new Tag();
        t.setName("C");
        t.setSourceType(SourceType.CALC);
        t.setDataType(DataType.DOUBLE);
        return t;
    }

    private Tag daTag(long id, String name) {
        Tag t = new Tag();
        t.setId(id);
        t.setName(name);
        t.setSourceType(SourceType.DA);
        t.setDataType(DataType.DOUBLE);
        return t;
    }

    @Test
    void good_when_all_deps_good() {
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));
        registry.updateTagValue(1L, 10.0, "Good", Instant.now());

        assertEquals(CalcEngineService.DependencyQuality.GOOD,
                service.evaluateWorstQuality(c));
    }

    @Test
    void uncertain_when_dep_uncertain() {
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));
        registry.updateTagValue(1L, 10.0, "Uncertain_Substituted", Instant.now());

        assertEquals(CalcEngineService.DependencyQuality.UNCERTAIN,
                service.evaluateWorstQuality(c));
    }

    @Test
    void bad_when_dep_bad_configuration() {
        // Канал есть, значение недействительно → BAD (не UNAVAILABLE).
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));
        registry.updateTagValue(1L, null, "Bad_Configuration", Instant.now());

        assertEquals(CalcEngineService.DependencyQuality.BAD,
                service.evaluateWorstQuality(c));
    }

    @Test
    void bad_when_dep_disabled() {
        // Тег выключен — канал есть, значение недействительно → BAD.
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));
        registry.updateTagValue(1L, null, "Bad_Disabled", Instant.now());

        assertEquals(CalcEngineService.DependencyQuality.BAD,
                service.evaluateWorstQuality(c));
    }

    @Test
    void unavailable_when_dep_not_connected() {
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));
        registry.updateTagValue(1L, null, "Bad_NotConnected", Instant.now());

        assertEquals(CalcEngineService.DependencyQuality.UNAVAILABLE,
                service.evaluateWorstQuality(c));
    }

    @Test
    void unavailable_when_dep_not_found() {
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));
        registry.updateTagValue(1L, null, "Bad_NotFound", Instant.now());

        assertEquals(CalcEngineService.DependencyQuality.UNAVAILABLE,
                service.evaluateWorstQuality(c));
    }

    @Test
    void unavailable_when_dep_missing_from_registry() {
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("Nonexistent"));

        assertEquals(CalcEngineService.DependencyQuality.UNAVAILABLE,
                service.evaluateWorstQuality(c));
    }

    @Test
    void unavailable_when_dep_not_registered() {
        // Свежезарегистрированный тег (без первого значения) → NOT_REGISTERED → UNAVAILABLE.
        Tag c = calcTag();
        when(validator.valueDependenciesOf(c)).thenReturn(List.of("A"));

        registry.registerTag(daTag(1L, "A"));

        assertEquals(CalcEngineService.DependencyQuality.UNAVAILABLE,
                service.evaluateWorstQuality(c));
    }
}