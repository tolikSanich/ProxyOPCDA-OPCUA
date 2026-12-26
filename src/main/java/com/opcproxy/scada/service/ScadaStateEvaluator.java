package com.opcproxy.scada.service;

import com.opcproxy.scada.model.RuleConditionType;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeBindingRuleDto;
import com.opcproxy.scada.model.ShapeVisualState;
import com.opcproxy.scada.model.SoundType;
import com.opcproxy.ui.live.TagLiveStateStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Вычисление визуального состояния фигуры. Чистая функция: без Spring,
 * без БД, без блокировок — тестируется юнит-тестом и не пиннит carrier.
 *
 * <p>Инварианты:
 * <ul>
 *   <li>FILL и BORDER резолвятся НЕЗАВИСИМО (иначе «зелёная заливка +
 *       синяя мигающая рамка» невыполнима);</li>
 *   <li>звук берётся у самого приоритетного АКТИВНОГО правила со звуком,
 *       независимо от того, выиграло ли оно заливку/рамку — иначе правило
 *       без звука с priority=1 молча глушило бы сирену priority=2;</li>
 *   <li>привязка не найдена ⇒ orphan: звук подавлен, liveText="нет данных"
 *       (fail-closed, не маскируем отсутствие данных под норму);</li>
 *   <li>Bad_Disabled/Bad_DisconnectedByUser не считаются QUALITY_BAD —
 *       заморозка оператором не авария (TG-02).</li>
 * </ul>
 *
 * <p>Зависимость на ui.live.TagLiveStateStore.State — только тип записи;
 * прецедент слояния csv → ui.services в проекте уже есть.
 */
public final class ScadaStateEvaluator {

    private ScadaStateEvaluator() {
    }

    /** Доступ к данным тегов; реализуется экраном, в тестах — фейком. */
    public interface TagAccess {

        /** Тег существует в БД/реестре (false ⇒ orphan). */
        boolean exists(long tagId);

        /** Готовое состояние строки; null — данных ещё не было. */
        TagLiveStateStore.State state(long tagId);

        /** Сырое значение для сравнений (Boolean/Number/String); nullable. */
        Object raw(long tagId);

        /** Теги узла и всех потомков; пустое множество — узел неизвестен. */
        Set<Long> subtreeTags(long nodeId);
    }

    /** Подкоды «канал потерян» — отдельное условие QUALITY_LOST. */
    private static final Set<String> LOST_HINTS = Set.of(
            "bad_notconnected", "bad_communicationfailure", "bad_datalost",
            "bad_notfound", "bad_dependencyunavailable", "bad_disconnectedbyuser");

    /** Подкоды «данные плохие, но это решение оператора» — не авария. */
    private static final Set<String> OPERATOR_HINTS = Set.of(
            "bad_disabled", "bad_disconnectedbyuser");

    public static ShapeVisualState evaluate(ScadaShapeDto shape,
                                            TagAccess tags,
                                            Set<String> activeCategories) {
        Set<String> categories = activeCategories == null ? Set.of() : activeCategories;

        // ---- 1. Осиротевшие привязки -------------------------------------
        String orphanReason = null;
        Long primary = shape.effectivePrimaryTagId();
        if (primary != null && !tags.exists(primary)) {
            orphanReason = "тег #" + primary + " удалён";
        }
        for (ShapeBindingRuleDto r : shape.rules()) {
            if (orphanReason != null) {
                break;
            }
            if (r.tagId() != null && !tags.exists(r.tagId())) {
                orphanReason = "тег #" + r.tagId() + " удалён";
            } else if (r.hierarchyNodeId() != null
                    && tags.subtreeTags(r.hierarchyNodeId()).isEmpty()) {
                orphanReason = "объект #" + r.hierarchyNodeId() + " не найден или пуст";
            }
        }
        boolean orphan = orphanReason != null;

        // ---- 2. Live-подпись --------------------------------------------
        String liveText = null;
        if (shape.showLiveValue()) {
            if (orphan || primary == null) {
                liveText = "нет данных";
            } else {
                TagLiveStateStore.State st = tags.state(primary);
                liveText = st == null || st.value() == null || st.value().isBlank()
                        ? "нет данных" : st.value();
            }
        }

        // ---- 3. Победители по приоритету --------------------------------
        List<ShapeBindingRuleDto> ordered = new ArrayList<>(shape.rules());
        ordered.sort(Comparator.comparingInt(ShapeBindingRuleDto::priority));

        ShapeBindingRuleDto fillWinner = null;
        ShapeBindingRuleDto borderWinner = null;
        ShapeBindingRuleDto soundWinner = null;

        if (!orphan) {
            for (ShapeBindingRuleDto r : ordered) {
                if (r.condition() == null) {
                    continue;
                }
                if (!isActive(r, tags, categories)) {
                    continue;
                }
                if (fillWinner == null && r.paintsFill()) {
                    fillWinner = r;
                }
                if (borderWinner == null && r.paintsBorder()) {
                    borderWinner = r;
                }
                if (soundWinner == null && r.sound() != null && r.sound() != SoundType.NONE) {
                    soundWinner = r;
                }
            }
        }

        SoundType sound = soundWinner == null ? SoundType.NONE : soundWinner.sound();
        int soundPriority = soundWinner == null
                ? ShapeVisualState.NO_SOUND_PRIORITY : soundWinner.priority();

        return new ShapeVisualState(
                shape.id(),
                fillWinner == null ? shape.defaultFill() : fillWinner.color(),
                fillWinner != null && fillWinner.blink(),
                fillWinner == null ? null : fillWinner.blinkAltColor(),
                borderWinner == null ? shape.defaultStroke() : borderWinner.color(),
                borderWinner != null && borderWinner.blink(),
                borderWinner == null ? null : borderWinner.blinkAltColor(),
                liveText,
                orphan,
                orphanReason,
                sound,
                soundPriority);
    }

    // ------------------------------------------------------------------

    private static boolean isActive(ShapeBindingRuleDto r, TagAccess tags,
                                    Set<String> categories) {
        if (r.condition() == RuleConditionType.CATEGORY_ACTIVE) {
            String code = r.categoryCode();
            return code != null && !code.isBlank()
                    && categories.contains(code.trim().toLowerCase(Locale.ROOT));
        }
        if (r.tagId() != null) {
            return activeForTag(r, r.tagId(), tags);
        }
        if (r.hierarchyNodeId() != null) {
            for (Long id : tags.subtreeTags(r.hierarchyNodeId())) {
                if (id != null && activeForTag(r, id, tags)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean activeForTag(ShapeBindingRuleDto r, long tagId, TagAccess tags) {
        TagLiveStateStore.State st = tags.state(tagId);
        return switch (r.condition()) {
            case QUALITY_LOST -> lost(st);
            case QUALITY_BAD -> qualityBad(st);
            case FROZEN -> frozen(st);
            case ALARM_HH -> levelIs(st, "HH");
            case ALARM_H -> levelIs(st, "H");
            case ALARM_LL -> levelIs(st, "LL");
            case ALARM_L -> levelIs(st, "L");
            case ALARM_ANY -> anyAlarm(st);
            case VALUE_EQUALS -> valueEquals(tags.raw(tagId), st, r.compareValue());
            case VALUE_GT -> compareNumeric(tags.raw(tagId), st, r.compareValue()) > 0;
            case VALUE_LT -> compareNumeric(tags.raw(tagId), st, r.compareValue()) < 0;
            case CATEGORY_ACTIVE -> false;   // обработано выше
        };
    }
    /**
     * «Вывод параметра в ремонт»: тег заморожен оператором (Bad_Disabled)
     * или отключён принудительно (Bad_DisconnectedByUser). В легенде iFIX —
     * серый с перемигиванием. Отдельное условие, потому что QUALITY_BAD
     * эти подкоды намеренно исключает (TG-02).
     */
    private static boolean frozen(TagLiveStateStore.State st) {
        if (st == null || st.rank() < TagLiveStateStore.RANK_BAD) {
            return false;
        }
        return hint(st).map(OPERATOR_HINTS::contains).orElse(false);
    }
    /** Нет данных или подкод потери канала. */
    private static boolean lost(TagLiveStateStore.State st) {
        if (st == null || st.rank() == TagLiveStateStore.RANK_NONE) {
            return true;
        }
        return hint(st).map(LOST_HINTS::contains).orElse(false);
    }

    /** Плохое качество, кроме административной заморозки. */
    private static boolean qualityBad(TagLiveStateStore.State st) {
        if (st == null || st.rank() < TagLiveStateStore.RANK_BAD) {
            return false;
        }
        return !hint(st).map(OPERATOR_HINTS::contains).orElse(false);
    }

    private static java.util.Optional<String> hint(TagLiveStateStore.State st) {
        String h = st.qualityHint();
        return h == null || h.isBlank()
                ? java.util.Optional.empty()
                : java.util.Optional.of(h.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * alarmText несёт ТОЛЬКО победивший уровень (цепочка подавляет младшего):
     * при активном HH здесь "HH", и ALARM_H не сработает — это документировано.
     */
    private static boolean levelIs(TagLiveStateStore.State st, String level) {
        return st != null && level.equalsIgnoreCase(st.alarmText());
    }

    private static boolean anyAlarm(TagLiveStateStore.State st) {
        return st != null && st.alarmText() != null && !st.alarmText().isBlank()
                && !"норма".equalsIgnoreCase(st.alarmText());
    }

    // ------------------------------------------------------------------
    // Сравнение значений
    // ------------------------------------------------------------------

    /** Числа сравниваем как числа («0» == «0.0»), остальное — текстом. */
    private static boolean valueEquals(Object raw, TagLiveStateStore.State st, String expected) {
        if (expected == null) {
            return false;
        }
        String actual = text(raw, st);
        if (actual == null) {
            return false;
        }
        Double a = number(actual);
        Double b = number(expected.trim());
        if (a != null && b != null) {
            return Double.compare(a, b) == 0;
        }
        return actual.trim().equalsIgnoreCase(expected.trim());
    }

    /** 0 при несравнимом: правило не срабатывает, а не «истина по умолчанию». */
    private static int compareNumeric(Object raw, TagLiveStateStore.State st, String expected) {
        Double a = number(text(raw, st));
        Double b = number(expected);
        if (a == null || b == null) {
            return 0;
        }
        return Double.compare(a, b);
    }

    private static String text(Object raw, TagLiveStateStore.State st) {
        if (raw instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (raw != null) {
            return String.valueOf(raw);
        }
        return st == null ? null : st.value();
    }

    private static Double number(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String v = s.trim().replace(',', '.');
        if ("true".equalsIgnoreCase(v)) {
            return 1.0;
        }
        if ("false".equalsIgnoreCase(v)) {
            return 0.0;
        }
        try {
            double d = Double.parseDouble(v);
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Агрегат звука по экрану (сервер — единственный владелец)
    // ------------------------------------------------------------------

    /**
     * Итоговый звук экрана: минимальный priority среди фигур со звуком,
     * при равенстве — больший ранг SoundType. Считается по ВСЕМ фигурам,
     * не по дельте: иначе «тихий» пакет глушил бы сирену другой фигуры.
     */
    public static SoundType aggregateSound(Iterable<ShapeVisualState> states) {
        int bestPriority = ShapeVisualState.NO_SOUND_PRIORITY;
        SoundType best = SoundType.NONE;
        for (ShapeVisualState s : states) {
            if (s == null || s.activeSound() == null || s.activeSound() == SoundType.NONE) {
                continue;
            }
            if (s.soundPriority() < bestPriority
                    || (s.soundPriority() == bestPriority
                    && s.activeSound().rank() > best.rank())) {
                bestPriority = s.soundPriority();
                best = s.activeSound();
            }
        }
        return best;
    }
}