package com.opcproxy.scada.service;

import com.opcproxy.scada.model.RuleConditionType;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeBindingRuleDto;
import com.opcproxy.scada.model.ShapeType;
import com.opcproxy.scada.model.ShapeVisualState;
import com.opcproxy.scada.model.SoundType;
import com.opcproxy.scada.model.TargetPart;
import com.opcproxy.ui.live.TagLiveStateStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Тесты ядра SCADA без Spring и без браузера: evaluator — чистая функция.
 * Фейк TagAccess подменяет реестр/кэш, поэтому проверки детерминированы.
 */
class ScadaStateEvaluatorTest {

    private static final long FIRE = 101L;
    private static final long AUTO = 102L;
    private static final long GONE = 999L;

    /** Фейк доступа: состояния и сырые значения задаются вручную. */
    private static final class Fake implements ScadaStateEvaluator.TagAccess {
        final Map<Long, TagLiveStateStore.State> states = new HashMap<>();
        final Map<Long, Object> raws = new HashMap<>();
        final Map<Long, Set<Long>> subtrees = new HashMap<>();
        final Set<Long> existing = new java.util.HashSet<>();

        Fake put(long id, TagLiveStateStore.State st, Object raw) {
            existing.add(id);
            states.put(id, st);
            raws.put(id, raw);
            return this;
        }

        @Override public boolean exists(long tagId) { return existing.contains(tagId); }
        @Override public TagLiveStateStore.State state(long tagId) { return states.get(tagId); }
        @Override public Object raw(long tagId) { return raws.get(tagId); }
        @Override public Set<Long> subtreeTags(long nodeId) {
            return subtrees.getOrDefault(nodeId, Set.of());
        }
    }

    private static TagLiveStateStore.State st(int rank, String hint, String alarm, String value) {
        return new TagLiveStateStore.State(1L, value, "Bad", hint, "#000", "#fff",
                rank, "", alarm, "#e53935", "12:00:00", null);
    }

    private static ShapeBindingRuleDto rule(int priority, Long tagId,
                                            RuleConditionType cond, String cmp,
                                            TargetPart target, String color,
                                            boolean blink, SoundType sound) {
        return new ShapeBindingRuleDto(priority, tagId, null, null, cond, cmp,
                target, color, blink, blink ? "#FFFFFF" : null, sound);
    }

    private static ScadaShapeDto shape(Long primary, List<ShapeBindingRuleDto> rules) {
        // locked=false: evaluator не читает признак фиксации (это флаг
        // прямого манипулирования на клиенте), но канонический конструктор
        // record позиционный — компонент обязан быть передан.
        return new ScadaShapeDto("s1", ShapeType.RECT, 0, 0, 100, 100, null,
                "T-1", "Тест", true, primary, "#00A000", "#101010", 2, 10, null, rules,
                false);
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("FILL и BORDER резолвятся независимо: зелёная заливка + синяя мигающая рамка")
    void fillAndBorderAreIndependent() {
        Fake tags = new Fake()
                .put(FIRE, st(TagLiveStateStore.RANK_GOOD, "Good", "норма", "42"), 42.0)
                .put(AUTO, st(TagLiveStateStore.RANK_GOOD, "Good", null, "false"), Boolean.FALSE);

        ScadaShapeDto s = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.ALARM_HH, null,
                        TargetPart.FILL, "#FF0000", true, SoundType.SIREN_FIRE),
                rule(2, AUTO, RuleConditionType.VALUE_EQUALS, "false",
                        TargetPart.BORDER, "#0000FF", true, SoundType.NONE)));

        ShapeVisualState v = ScadaStateEvaluator.evaluate(s, tags, Set.of());

        assertEquals("#00A000", v.fillColor(), "пожара нет — заливка базовая");
        assertFalse(v.fillBlink());
        assertEquals("#0000FF", v.strokeColor(), "автоматика отключена — рамка синяя");
        assertTrue(v.strokeBlink());
        assertEquals(SoundType.NONE, v.activeSound());
        assertFalse(v.orphan());
    }

    @Test
    @DisplayName("Пожар красит заливку, рамка от другого правила продолжает мигать")
    void fireOverridesFillOnly() {
        Fake tags = new Fake()
                .put(FIRE, st(TagLiveStateStore.RANK_GOOD, "Good", "HH", "95"), 95.0)
                .put(AUTO, st(TagLiveStateStore.RANK_GOOD, "Good", null, "false"), Boolean.FALSE);

        ScadaShapeDto s = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.ALARM_HH, null,
                        TargetPart.FILL, "#FF0000", true, SoundType.SIREN_FIRE),
                rule(2, AUTO, RuleConditionType.VALUE_EQUALS, "false",
                        TargetPart.BORDER, "#0000FF", true, SoundType.NONE)));

        ShapeVisualState v = ScadaStateEvaluator.evaluate(s, tags, Set.of());

        assertEquals("#FF0000", v.fillColor());
        assertTrue(v.fillBlink());
        assertEquals("#0000FF", v.strokeColor());
        assertTrue(v.strokeBlink());
        assertEquals(SoundType.SIREN_FIRE, v.activeSound());
        assertEquals(1, v.soundPriority());
    }

    @Test
    @DisplayName("Звук берётся у активного правила со звуком, даже если заливку выиграло правило без звука")
    void soundNotMutedBySilentHigherPriorityRule() {
        Fake tags = new Fake()
                .put(FIRE, st(TagLiveStateStore.RANK_GOOD, "Good", "HH", "95"), 95.0);

        ScadaShapeDto s = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.ALARM_HH, null,
                        TargetPart.FILL, "#FF0000", false, SoundType.NONE),
                rule(2, FIRE, RuleConditionType.ALARM_ANY, null,
                        TargetPart.FILL, "#FF5722", false, SoundType.SIREN_FIRE)));

        ShapeVisualState v = ScadaStateEvaluator.evaluate(s, tags, Set.of());

        assertEquals("#FF0000", v.fillColor(), "заливку выиграло priority=1");
        assertEquals(SoundType.SIREN_FIRE, v.activeSound(), "сирена не заглушена");
        assertEquals(2, v.soundPriority());
    }

    @Test
    @DisplayName("Orphan: тег удалён — штриховка, нет данных, звук подавлен")
    void orphanIsFailClosed() {
        Fake tags = new Fake();   // GONE не зарегистрирован

        ScadaShapeDto s = shape(GONE, List.of(
                rule(1, GONE, RuleConditionType.ALARM_ANY, null,
                        TargetPart.FILL, "#FF0000", true, SoundType.SIREN_FIRE)));

        ShapeVisualState v = ScadaStateEvaluator.evaluate(s, tags, Set.of());

        assertTrue(v.orphan());
        assertEquals("тег #" + GONE + " удалён", v.orphanReason());
        assertEquals("нет данных", v.liveText());
        assertEquals(SoundType.NONE, v.activeSound());
        assertEquals("#00A000", v.fillColor(), "цвет не «залипает» на последнем аварийном");
    }

    @Test
    @DisplayName("QUALITY_BAD не считает заморозку оператором аварией (TG-02)")
    void qualityBadIgnoresDisabled() {
        Fake frozen = new Fake().put(FIRE,
                st(TagLiveStateStore.RANK_BAD, "Bad_Disabled", null, "—"), null);
        Fake broken = new Fake().put(FIRE,
                st(TagLiveStateStore.RANK_BAD, "Bad_DeviceFailure", null, "—"), null);

        ScadaShapeDto s = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.QUALITY_BAD, null,
                        TargetPart.FILL, "#FF00FF", false, SoundType.BEEP_FAULT)));

        assertEquals("#00A000", ScadaStateEvaluator.evaluate(s, frozen, Set.of()).fillColor());
        assertEquals("#FF00FF", ScadaStateEvaluator.evaluate(s, broken, Set.of()).fillColor());
    }

    @Test
    @DisplayName("QUALITY_LOST ловит обрыв канала и отсутствие данных")
    void qualityLostOnCommLossAndNoData() {
        Fake lost = new Fake().put(FIRE,
                st(TagLiveStateStore.RANK_BAD, "Bad_NotConnected", null, "—"), null);
        Fake none = new Fake();
        none.existing.add(FIRE);   // тег есть, состояния ещё нет

        ScadaShapeDto s = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.QUALITY_LOST, null,
                        TargetPart.BORDER, "#0000FF", true, SoundType.NONE)));

        assertTrue(ScadaStateEvaluator.evaluate(s, lost, Set.of()).strokeBlink());
        assertTrue(ScadaStateEvaluator.evaluate(s, none, Set.of()).strokeBlink());
    }

    @Test
    @DisplayName("CATEGORY_ACTIVE срабатывает по коду категории из иерархии")
    void categoryActive() {
        Fake tags = new Fake();
        ShapeBindingRuleDto r = new ShapeBindingRuleDto(1, null, null, "fire",
                RuleConditionType.CATEGORY_ACTIVE, null, TargetPart.FILL,
                "#FF0000", true, "#300000", SoundType.SIREN_FIRE);
        ScadaShapeDto s = shape(null, List.of(r));

        assertEquals("#00A000", ScadaStateEvaluator.evaluate(s, tags, Set.of()).fillColor());
        ShapeVisualState v = ScadaStateEvaluator.evaluate(s, tags, Set.of("fire"));
        assertEquals("#FF0000", v.fillColor());
        assertEquals(SoundType.SIREN_FIRE, v.activeSound());
    }

    @Test
    @DisplayName("Правило на объект структуры срабатывает, если задет любой тег поддерева")
    void hierarchyRuleAnyTagInSubtree() {
        Fake tags = new Fake()
                .put(FIRE, st(TagLiveStateStore.RANK_GOOD, "Good", "норма", "10"), 10.0)
                .put(AUTO, st(TagLiveStateStore.RANK_GOOD, "Good", "HH", "99"), 99.0);
        tags.subtrees.put(500L, Set.of(FIRE, AUTO));

        ShapeBindingRuleDto r = new ShapeBindingRuleDto(1, null, 500L, null,
                RuleConditionType.ALARM_ANY, null, TargetPart.FILL,
                "#FF0000", false, null, SoundType.BEEP_GAS);
        ScadaShapeDto s = shape(null, List.of(r));

        assertEquals("#FF0000", ScadaStateEvaluator.evaluate(s, tags, Set.of()).fillColor());
    }

    @Test
    @DisplayName("Подавление цепочки: при HH правило ALARM_H не срабатывает, ALARM_ANY — да")
    void alarmSuppressionIsVisible() {
        Fake tags = new Fake().put(FIRE,
                st(TagLiveStateStore.RANK_GOOD, "Good", "HH", "95"), 95.0);

        ScadaShapeDto h = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.ALARM_H, null,
                        TargetPart.FILL, "#FFFF00", false, SoundType.NONE)));
        ScadaShapeDto any = shape(FIRE, List.of(
                rule(1, FIRE, RuleConditionType.ALARM_ANY, null,
                        TargetPart.FILL, "#FF0000", false, SoundType.NONE)));

        assertEquals("#00A000", ScadaStateEvaluator.evaluate(h, tags, Set.of()).fillColor());
        assertEquals("#FF0000", ScadaStateEvaluator.evaluate(any, tags, Set.of()).fillColor());
    }

    @Test
    @DisplayName("VALUE_EQUALS терпим к формату числа: «0.0» == «0»")
    void valueEqualsNumericTolerant() {
        Fake tags = new Fake().put(AUTO,
                st(TagLiveStateStore.RANK_GOOD, "Good", null, "0.0"), 0.0);

        ScadaShapeDto s = shape(AUTO, List.of(
                rule(1, AUTO, RuleConditionType.VALUE_EQUALS, "0",
                        TargetPart.BORDER, "#0000FF", true, SoundType.NONE)));

        assertTrue(ScadaStateEvaluator.evaluate(s, tags, Set.of()).strokeBlink());
    }

    @Test
    @DisplayName("Агрегат звука: приоритет важнее ранга, ранг разрешает ничью")
    void soundAggregateByPriorityThenRank() {
        ShapeVisualState fire = new ShapeVisualState("a", "#f00", true, null,
                "#000", false, null, null, false, null, SoundType.SIREN_FIRE, 5);
        ShapeVisualState gas = new ShapeVisualState("b", "#ff0", false, null,
                "#000", false, null, null, false, null, SoundType.BEEP_GAS, 1);
        ShapeVisualState quiet = new ShapeVisualState("c", "#0f0", false, null,
                "#000", false, null, null, false, null, SoundType.NONE,
                ShapeVisualState.NO_SOUND_PRIORITY);

        assertEquals(SoundType.BEEP_GAS,
                ScadaStateEvaluator.aggregateSound(List.of(fire, gas, quiet)),
                "меньший priority важнее ранга сирены");

        ShapeVisualState faultSamePrio = new ShapeVisualState("d", "#0f0", false, null,
                "#000", false, null, null, false, null, SoundType.BEEP_FAULT, 1);
        assertEquals(SoundType.BEEP_GAS,
                ScadaStateEvaluator.aggregateSound(List.of(faultSamePrio, gas)),
                "при равном приоритете решает ранг");

        assertEquals(SoundType.NONE, ScadaStateEvaluator.aggregateSound(List.of(quiet)));
    }

    @Test
    @DisplayName("showLiveValue берёт готовую строку состояния; без тега — нет данных")
    void liveTextFromState() {
        Fake tags = new Fake().put(FIRE,
                st(TagLiveStateStore.RANK_GOOD, "Good", "норма", "42.5"), 42.5);

        assertEquals("42.5", ScadaStateEvaluator.evaluate(shape(FIRE, List.of()), tags, Set.of()).liveText());
        // List.<ShapeBindingRuleDto>of() явно: при пустом List.of() javac
        // в сообщении об ошибке показывал List<Object> — типизируем сразу,
        // чтобы вывод не зависел от целевого типа конструктора.
        assertNull(ScadaStateEvaluator.evaluate(
                new ScadaShapeDto("s2", ShapeType.TEXT, 0, 0, 10, 10, null, "L", null,
                        false, null, "#000", "#000", 1, 1, null,
                        List.<ShapeBindingRuleDto>of(), false),
                tags, Set.of()).liveText());
    }
}