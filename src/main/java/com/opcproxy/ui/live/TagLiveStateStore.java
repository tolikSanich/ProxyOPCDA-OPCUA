package com.opcproxy.ui.live;

import com.opcproxy.core.Quality;
import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.tags.chain.item.LevelAlarmChainItem;
import com.opcproxy.ui.TagValueFormatter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Единственный источник «живых» данных строки тега: значение, качество, метки,
 * аларм, время обновления и спарклайн.
 *
 * <p>ЗАЧЕМ. В прежней версии каждая ячейка сама ходила в {@link TagRegistry} и
 * сама парсила JSON атрибутов: {@code statusSpan}, {@code rowClass},
 * {@code qualitySpan}, {@code bucket}, {@code hasAlarm} — то есть 4-6 вызовов
 * {@code TagAttributesConfig.parse()} на строку за такт. На 138 тегах это
 * ~800 разборов JSON в секунду на один открытый экран, и именно это давало
 * «задержку отображения», а не сеть. Теперь один проход по снапшоту -> одно
 * готовое состояние на тег; рендерер только читает поля.
 *
 * <p>ОБНОВЛЕНИЯ ДИФФЕРЕНЦИАЛЬНЫЕ. {@link #refresh(Collection)} возвращает
 * идентификаторы реально изменившихся тегов. Вызов {@code refreshItem(tag)}
 * для них дешевле, чем {@code refreshAll()}: Grid перерисовывает строку, а не
 * весь экран, скролл и фокус не сбрасываются.
 *
 * <p>ВРЕМЯ. {@code TagValue.getTimestamp()} объявлен как {@code TemporalAccessor},
 * и что именно в нём лежит — зависит от источника значения (DA-подписка ->
 * {@code Instant}, расчёт/имитация -> {@code LocalDateTime}). Поэтому время нигде
 * не типизируется конкретно: читаем {@code Object}, строку и число для диффа
 * отдаёт {@link Timestamps}. Любая попытка сделать
 * {@code LocalDateTime ts = tv.getTimestamp()} или
 * {@code LocalDateTime.from(...)} роняет весь экран: первый пересчёт состояний
 * выполняется синхронно в конструкторе вью.
 *
 * <p>УСТОЙЧИВОСТЬ. Ошибка на одном теге не должна убивать UI: расчёт состояния
 * обёрнут в защиту, «битый» тег показывается прочерком, причина пишется в лог
 * один раз на тег.
 */
public final class TagLiveStateStore {

    /** Без зависимости от Lombok/SLF4J: System.Logger — это JDK. */
    private static final System.Logger LOG =
            System.getLogger(TagLiveStateStore.class.getName());

    /** Готовое к рендеру состояние одной строки. */
    public record State(
            long stamp,
            String value,
            String quality,
            String qualityHint,
            String qualityFg,
            String qualityBg,
            int rank,
            String marks,
            String alarmText,
            String alarmColor,
            /** Уже отформатированное «чч:мм:сс» (или «дд.ММ чч:мм:сс») — см. Timestamps. */
            String ts,
            String spark) {

        /** Ранг качества: 0 = Good, 1 = Uncertain, 2 = Bad, 3 = нет данных. */
        public boolean bad() {
            return rank >= 2;
        }
    }

    public static final int RANK_GOOD = 0;
    public static final int RANK_UNCERTAIN = 1;
    public static final int RANK_BAD = 2;
    public static final int RANK_NONE = 3;

    public static final String GOOD_COLOR = "var(--lumo-success-text-color, var(--lumo-success-color))";
    public static final String WARN_COLOR = "var(--lumo-warning-text-color, var(--lumo-warning-color))";
    public static final String BAD_COLOR = "var(--lumo-error-text-color, var(--lumo-error-color))";
    public static final String MUTED_COLOR = "var(--lumo-tertiary-text-color)";

    /** Цвета для SVG внутри {@code <img>}: custom properties туда не наследуются. */
    private static final String[] SPARK_HEX = {
            "rgb(46,125,50)", "rgb(239,108,0)", "rgb(197,34,31)", "rgb(150,150,150)"
    };

    /** Как часто перерисовывать спарклайн, мс. Строке это не видно, сети — заметно. */
    private static final long SPARK_PERIOD_MS = 3_000;
    private static final int SPARK_POINTS = 96;
    private static final int SPARK_W = 58;
    private static final int SPARK_H = 16;

    private final transient TagRegistry registry;
    private final Map<Long, State> states = new ConcurrentHashMap<>();
    private final Map<Long, Ring> rings = new ConcurrentHashMap<>();
    /** Мемоизация разбора attributes JSON: ключ — сама строка атрибутов. */
    private final Map<Long, CachedCfg> cfgCache = new ConcurrentHashMap<>();
    private final Map<Long, Long> sparkAt = new HashMap<>();
    /** Теги, по которым уже предупреждали в лог — чтобы не забить его при 155 тегах. */
    private final Set<Long> warned = new HashSet<>();

    private long tick;
    private long failures;

    public TagLiveStateStore(TagRegistry registry) {
        this.registry = registry;
    }

    public State state(Long tagId) {
        return tagId == null ? null : states.get(tagId);
    }

    /** Состояние или пустой «—» профиль, чтобы рендерер не проверял null. */
    public State stateOrEmpty(Tag tag) {
        State s = tag == null ? null : states.get(tag.getId());
        return s != null ? s : empty(tag);
    }

    public boolean hasAlarm(Tag tag) {
        State s = tag == null ? null : states.get(tag.getId());
        return s != null && s.alarmText() != null && !"норма".equals(s.alarmText());
    }

    /**
     * Пересчитать состояния и вернуть id тегов, у которых изменились значения
     * ИЛИ спарклайн. Пустое множество = ничего трогать в UI не нужно.
     */
    public Set<Long> refresh(Collection<Tag> tags) {
        if (tags == null || tags.isEmpty()) {
            return Set.of();
        }
        tick++;
        long now = System.currentTimeMillis();
        Set<Long> changed = new HashSet<>();
        for (Tag t : tags) {
            if (t == null || t.getId() == null) {
                continue;
            }
            State prev = states.get(t.getId());
            State next;
            try {
                next = compute(t, prev, now);
            } catch (RuntimeException e) {
                next = failed(t, prev, e);
            }
            boolean valueDiff = prev == null || prev.stamp() != next.stamp();
            boolean sparkDiff = prev == null || !Objects.equals(prev.spark(), next.spark());
            if (valueDiff || sparkDiff) {
                states.put(t.getId(), next);
                changed.add(t.getId());
            }
        }
        return changed;
    }

    /** Убрать состояние тега (после удаления/смены состава таблицы). */
    public void forget(Collection<Long> tagIds) {
        if (tagIds == null) {
            return;
        }
        for (Long id : tagIds) {
            states.remove(id);
            rings.remove(id);
            cfgCache.remove(id);
            sparkAt.remove(id);
            warned.remove(id);
        }
    }

    // ------------------------------------------------------------------
    // Вычисление
    // ------------------------------------------------------------------

    private State compute(Tag t, State prev, long now) {
        var tv = registry.getTagValue(t.getId()).orElse(null);
        String raw = tv != null ? tv.getQuality() : null;
        int rank = rankOf(raw);

        String value = TagValueFormatter.format(tv != null ? tv.getValue() : null, t.getDataType());
        String quality = raw == null ? "Нет данных" : Quality.of(raw).baseLabel();

        // Время — как Object: см. javadoc класса. Ни приведений, ни format().
        Object rawTs = tv != null ? tv.getTimestamp() : null;
        String tsText = Timestamps.text(rawTs);
        long tsOrdinal = Timestamps.ordinal(rawTs);

        TagAttributesConfig cfg = cfgOf(t);
        boolean alarmOn = cfg != null && cfg.effectiveAlarmEnabled();
        Map<String, Variant> attrs = tv != null ? tv.getAttributes() : null;

        String alarmText = null;
        String alarmColor = MUTED_COLOR;
        if (alarmOn) {
            alarmText = alarmLabel(attrs);
            if (alarmText != null) {
                alarmColor = alarmColorFor(cfg, alarmText);
            } else {
                alarmText = "норма";
            }
        }

        StringBuilder marks = new StringBuilder();
        if (Boolean.TRUE.equals(t.getSimulated())) {
            marks.append("SIM");
        }
        if (Boolean.TRUE.equals(t.getUseDefaultValue())) {
            if (marks.length() > 0) {
                marks.append(' ');
            }
            marks.append("DEF");
        }
        if (alarmOn) {
            if (marks.length() > 0) {
                marks.append(' ');
            }
            marks.append("норма".equals(alarmText) ? "ARM" : "ALARM");
        }

        pushSample(t.getId(), tv != null ? tv.getValue() : null, now);
        String spark = prev == null ? null : prev.spark();
        Long at = sparkAt.get(t.getId());
        if (at == null || now - at >= SPARK_PERIOD_MS) {
            String built = buildSpark(t.getId(), rank);
            if (built != null) {
                spark = built;
                sparkAt.put(t.getId(), now);
            }
        }

        long stamp = (Objects.hash(value, quality, rank, marks, alarmText, alarmColor) * 31L)
                + tsOrdinal;
        return new State(stamp, value, quality, raw == null ? "нет данных" : raw,
                fg(rank), bg(rank), rank, marks.toString(),
                alarmText, alarmColor, tsText, spark);
    }

    /**
     * Состояние-заглушка, когда расчёт по тегу бросил исключение. Экран обязан
     * остаться живым: прочерк в ячейке вместо InternalServerError на весь роут.
     */
    private State failed(Tag t, State prev, RuntimeException e) {
        failures++;
        if (warned.add(t.getId())) {
            LOG.log(System.Logger.Level.WARNING,
                    "TagLiveStateStore: состояние тега {0} (id={1}) не рассчитано: {2}",
                    t.getName(), t.getId(), e.toString());
        }
        return new State(prev == null ? System.nanoTime() : prev.stamp(), "—", "ошибка",
                e.getClass().getSimpleName(), MUTED_COLOR, "var(--lumo-contrast-10pct)",
                RANK_NONE, "", null, MUTED_COLOR, "—", prev == null ? null : prev.spark());
    }

    private State empty(Tag t) {
        return new State(0, "—", "Нет данных", "нет данных", MUTED_COLOR,
                "transparent", RANK_NONE, "", null, MUTED_COLOR, "—", null);
    }

    private static int rankOf(String quality) {
        if (quality == null || quality.isEmpty()) {
            return RANK_NONE;
        }
        Quality q = Quality.of(quality);
        if (q.isGood()) {
            return RANK_GOOD;
        }
        return q.isBad() ? RANK_BAD : RANK_UNCERTAIN;
    }

    private static String fg(int rank) {
        return switch (rank) {
            case RANK_GOOD -> GOOD_COLOR;
            case RANK_UNCERTAIN -> WARN_COLOR;
            case RANK_BAD -> BAD_COLOR;
            default -> MUTED_COLOR;
        };
    }

    private static String bg(int rank) {
        return switch (rank) {
            case RANK_GOOD -> "var(--lumo-success-color-10pct)";
            case RANK_UNCERTAIN -> "var(--lumo-warning-color-10pct)";
            case RANK_BAD -> "var(--lumo-error-color-10pct)";
            default -> "var(--lumo-contrast-10pct)";
        };
    }

    public static String colorFor(int rank) {
        return fg(rank);
    }

    /** Цвета по порогу аларма — берём из настроек тега, как делал MasterDetailView. */
    private static String alarmColorFor(TagAttributesConfig cfg, String label) {
        try {
            return switch (label) {
                case "HH" -> cssColor(cfg.effectiveHighHighColor(), BAD_COLOR);
                case "H" -> cssColor(cfg.effectiveHighColor(), WARN_COLOR);
                case "LL" -> cssColor(cfg.effectiveLowLowColor(), BAD_COLOR);
                case "L" -> cssColor(cfg.effectiveLowColor(), WARN_COLOR);
                // Аларм без привязки к конкретному порогу — тоже тревога, а не «норма».
                default -> BAD_COLOR;
            };
        } catch (Exception e) {
            return BAD_COLOR;
        }
    }

    private static String alarmLabel(Map<String, Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return null;
        }
        if (truthy(attrs.get(LevelAlarmChainItem.HIGHHIGH_ALARM))) {
            return "HH";
        }
        if (truthy(attrs.get(LevelAlarmChainItem.HIGH_ALARM))) {
            return "H";
        }
        if (truthy(attrs.get(LevelAlarmChainItem.LOWLOW_ALARM))) {
            return "LL";
        }
        if (truthy(attrs.get(LevelAlarmChainItem.LOW_ALARM))) {
            return "L";
        }
        // Запасной путь: любой *.alarm = true (как в прежнем PlantStructureView).
        for (Map.Entry<String, Variant> e : attrs.entrySet()) {
            if (e.getKey() != null && e.getKey().endsWith(".alarm") && truthy(e.getValue())) {
                return "ALARM";
            }
        }
        return null;
    }

    private static boolean truthy(Variant v) {
        return v != null && v.asBoolean(false);
    }

    // ------------------------------------------------------------------
    // Тренд
    // ------------------------------------------------------------------

    /**
     * Живой тренд тега из кольцевого буфера: без похода в БД, без ожидания
     * исторического запроса — потому и открывается мгновенно.
     *
     * @param maxAgeMs сколько последних миллисекунд отдать (<= 0 — весь буфер)
     */
    public Trend trend(Long tagId, long maxAgeMs) {
        if (tagId == null) {
            return Trend.EMPTY;
        }
        Ring r = rings.get(tagId);
        if (r == null || r.count() < 2) {
            return Trend.EMPTY;
        }
        double[] v = r.values();
        long[] t = r.times();
        long cutoff = maxAgeMs <= 0 ? Long.MIN_VALUE : System.currentTimeMillis() - maxAgeMs;
        int from = 0;
        for (int i = 0; i < t.length; i++) {
            from = i;
            if (t[i] >= cutoff) {
                break;
            }
        }
        int len = t.length - from;
        if (len < 2) {
            return Trend.EMPTY;
        }
        double[] vv = new double[len];
        long[] tt = new long[len];
        System.arraycopy(v, from, vv, 0, len);
        System.arraycopy(t, from, tt, 0, len);
        return new Trend(tt, vv);
    }

    /** Точки графика: метки времени (мс) и значения, хронологический порядок. */
    public record Trend(long[] timeMs, double[] values) {
        public static final Trend EMPTY = new Trend(new long[0], new double[0]);

        public boolean isEmpty() {
            return values == null || values.length < 2;
        }
    }

    /** Разбор attributes кэшируется по строке-источнику: JSON читаем один раз на изменение. */
    private TagAttributesConfig cfgOf(Tag t) {
        String raw = t.getAttributes();
        Long id = t.getId();
        CachedCfg c = cfgCache.get(id);
        if (c != null && Objects.equals(c.raw, raw)) {
            return c.cfg;
        }
        TagAttributesConfig cfg;
        try {
            cfg = TagAttributesConfig.parse(raw);
        } catch (Exception e) {
            cfg = null;
        }
        cfgCache.put(id, new CachedCfg(raw, cfg));
        return cfg;
    }

    private record CachedCfg(String raw, TagAttributesConfig cfg) {
    }

    /** Пропускаем мусор из БД в inline-style: только безопасные CSS-символы. */
    private static String cssColor(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String v = raw.trim();
        return v.matches("[a-zA-Z0-9#(),.%\\s-]{1,64}") ? v : fallback;
    }

    // ------------------------------------------------------------------
    // Кольцевой буфер -> спарклайн
    // ------------------------------------------------------------------

    private void pushSample(Long tagId, Object value, long now) {
        if (tagId == null) {
            return;
        }
        double d;
        if (value instanceof Number n) {
            d = n.doubleValue();
        } else if (value instanceof Boolean b) {
            d = b ? 1d : 0d;
        } else if (value == null) {
            return;
        } else {
            try {
                d = Double.parseDouble(value.toString().replace(',', '.').trim());
            } catch (Exception e) {
                return;
            }
        }
        if (!Double.isFinite(d)) {
            return;
        }
        Ring r = rings.computeIfAbsent(tagId, k -> new Ring(SPARK_POINTS));
        r.add(d, now);
    }

    private String buildSpark(Long tagId, int rank) {
        Ring r = rings.get(tagId);
        if (r == null || r.count() < 3) {
            return null;
        }
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        double[] v = r.values();
        for (double x : v) {
            if (x < min) {
                min = x;
            }
            if (x > max) {
                max = x;
            }
        }
        return Sparkline.of(v, min, max, SPARK_HEX[Math.max(0, Math.min(3, rank))],
                SPARK_W, SPARK_H);
    }

    private static final class Ring {
        private final double[] buf;
        private final long[] time;
        private final int cap;
        private int size;
        private int pos;
        private long lastAt;

        Ring(int cap) {
            this.cap = cap;
            this.buf = new double[cap];
            this.time = new long[cap];
        }

        void add(double v, long now) {
            // То же значение в двух подряд тактах — не дублируем точку.
            if (size > 0 && buf[(pos - 1 + cap) % cap] == v && now - lastAt < 200) {
                return;
            }
            buf[pos] = v;
            time[pos] = now;
            pos = (pos + 1) % cap;
            if (size < cap) {
                size++;
            }
            lastAt = now;
        }

        /** Копия в хронологическом порядке, ровно size точек. */
        double[] values() {
            double[] out = new double[size];
            int start = start();
            for (int i = 0; i < size; i++) {
                out[i] = buf[(start + i) % cap];
            }
            return out;
        }

        /** Метки времени (мс) в том же порядке, что и {@link #values()}. */
        long[] times() {
            long[] out = new long[size];
            int start = start();
            for (int i = 0; i < size; i++) {
                out[i] = time[(start + i) % cap];
            }
            return out;
        }

        int count() {
            return size;
        }

        private int start() {
            return size == cap ? pos : 0;
        }
    }

    // ------------------------------------------------------------------
    // Диагностика
    // ------------------------------------------------------------------

    /** Сколько состояний держим. */
    public int size() {
        return states.size();
    }

    /** Такты без изменений полезны в логах: 0 diff = 0 DOM-операций. */
    public long tick() {
        return tick;
    }

    /** Число сбоев расчёта (должно быть 0; нет — см. WARNING в логе). */
    public long failures() {
        return failures;
    }
}
