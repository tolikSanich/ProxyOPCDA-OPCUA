package com.opcproxy.history;

import com.opcproxy.config.HistoryProperties;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Запросы к tag_history.
 *
 * <p>H-1: постраничное чтение keyset-методом по (ts, id) — без OFFSET и без
 * загрузки всего диапазона. Стабильно при параллельной вставке.
 * <p>H-2a: Average/Minimum/Maximum/Count считаются в SQL по бакетам.
 * TimeAverage — в Java (step-интерполяция) с жёстким лимитом сэмплов.
 */
@Service
@RequiredArgsConstructor
public class HistoryQueryService {

    private final JdbcTemplate jdbc;
    private final TagRepository tagRepository;
    private final HistoryProperties props;

    public record FlaggedSample(Instant ts, Double num, String txt, String quality, boolean sim) {}

    private volatile Boolean simColumnPresent;

    public record Sample(Instant ts, Double num, String txt, String quality) {}

    /** Страница + keyset-позиция последней строки. */
    public record Page(List<Sample> samples, Instant nextTs, Long nextId, boolean hasMore) {}

    /** Результат ReadProcessed: значения либо код ошибки операции. */
    public record Processed(List<DataValue> values, Long errorStatus) {}

    private record Row(long id, Sample sample) {}

    // ------------------------------------------------------------------
    // H-1: keyset-пагинация
    // ------------------------------------------------------------------

    /**
     * @param limit   размер страницы (0 = без лимита, только для внутренних выборок)
     * @param afterTs keyset: ts последней отданной строки (null = первая страница)
     * @param afterId keyset: id последней отданной строки
     */
    public Page page(long tagId, Instant start, Instant end, boolean reverse,
                     int limit, Instant afterTs, Long afterId) {

        boolean keyset = afterTs != null && afterId != null;
        boolean withLimit = limit > 0;
        String sql = pageSql(reverse, keyset, withLimit);

        List<Object> args = new ArrayList<>(7);
        args.add(tagId);
        args.add(Timestamp.from(start));
        args.add(Timestamp.from(end));
        if (keyset) {
            Timestamp a = Timestamp.from(afterTs);
            args.add(a);
            args.add(a);
            args.add(afterId);
        }
        if (withLimit) {
            args.add(limit + 1); // +1 строка — признак hasMore
        }

        List<Row> rows = jdbc.query(sql, (rs, i) -> new Row(
                rs.getLong(1),
                new Sample(rs.getTimestamp(2).toInstant(),
                        (Double) rs.getObject(3),
                        rs.getString(4),
                        rs.getString(5))), args.toArray());

        boolean hasMore = withLimit && rows.size() > limit;
        if (hasMore) rows = rows.subList(0, limit);

        List<Sample> samples = new ArrayList<>(rows.size());
        for (Row r : rows) samples.add(r.sample());

        Instant nextTs = null;
        Long nextId = null;
        if (!rows.isEmpty()) {
            Row last = rows.get(rows.size() - 1);
            nextTs = last.sample().ts();
            nextId = last.id();
        }
        return new Page(samples, nextTs, nextId, hasMore);
    }

    /** Вынесено для юнит-теста: гарантирует keyset, а не OFFSET. */
    static String pageSql(boolean reverse, boolean keyset, boolean withLimit) {
        StringBuilder sb = new StringBuilder(
                "SELECT id, ts, num, txt, quality FROM tag_history "
                        + "WHERE tag_id = ? AND ts >= ? AND ts <= ?");
        if (keyset) {
            String op = reverse ? "<" : ">";
            sb.append(" AND (ts ").append(op).append(" ? OR (ts = ? AND id ")
                    .append(op).append(" ?))");
        }
        sb.append(reverse ? " ORDER BY ts DESC, id DESC" : " ORDER BY ts ASC, id ASC");
        if (withLimit) sb.append(" LIMIT ?");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Граничные значения (returnBounds)
    // ------------------------------------------------------------------

    public Sample boundBefore(long tagId, Instant t) {
        List<Sample> r = jdbc.query(
                "SELECT ts, num, txt, quality FROM tag_history "
                        + "WHERE tag_id = ? AND ts < ? ORDER BY ts DESC, id DESC LIMIT 1",
                (rs, i) -> sample(rs), tagId, Timestamp.from(t));
        return r.isEmpty() ? null : r.get(0);
    }

    public Sample boundAfter(long tagId, Instant t) {
        List<Sample> r = jdbc.query(
                "SELECT ts, num, txt, quality FROM tag_history "
                        + "WHERE tag_id = ? AND ts > ? ORDER BY ts ASC, id ASC LIMIT 1",
                (rs, i) -> sample(rs), tagId, Timestamp.from(t));
        return r.isEmpty() ? null : r.get(0);
    }

    private Sample sample(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Sample(rs.getTimestamp(1).toInstant(),
                (Double) rs.getObject(2), rs.getString(3), rs.getString(4));
    }

    // ------------------------------------------------------------------
    // Совместимость: плоская выборка (REST / внутренние нужды)
    // ------------------------------------------------------------------

    public List<Sample> raw(long tagId, Instant start, Instant end, int limit, boolean reverse) {
        return page(tagId, start, end, reverse, limit, null, null).samples();
    }

    /** @deprecated используйте {@link #page} — метод тянет до limit строк целиком. */
    @Deprecated
    public List<DataValue> rawAsDataValues(long tagId, Instant start, Instant end, int limit,
                                           boolean reverse, boolean returnBounds) {
        DataType type = typeOf(tagId);
        List<DataValue> out = new ArrayList<>();
        if (returnBounds) {
            Sample b = boundBefore(tagId, start);
            if (b != null) out.add(toDataValue(b, type));
        }
        for (Sample s : raw(tagId, start, end, limit, reverse)) out.add(toDataValue(s, type));
        if (returnBounds) {
            Sample a = boundAfter(tagId, end);
            if (a != null) out.add(toDataValue(a, type));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // ReadAtTime
    // ------------------------------------------------------------------

    public List<DataValue> atTime(long tagId, List<Instant> times) {
        DataType type = typeOf(tagId);
        List<DataValue> out = new ArrayList<>(times.size());
        for (Instant t : times) {
            Sample s = boundBefore(tagId, t.plusMillis(1));
            if (s == null) {
                out.add(new DataValue(new Variant((Object) null),
                        new StatusCode(StatusCodes.Bad_NoData), new DateTime(Date.from(t))));
            } else {
                out.add(toDataValue(s, type));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // H-2a: ReadProcessed
    // ------------------------------------------------------------------

    public Processed processed(long tagId, Instant start, Instant end, double intervalMs, String agg) {
        double iv = Math.max(props.getMinProcessingIntervalMs(), intervalMs);
        long span = Math.max(0L, end.toEpochMilli() - start.toEpochMilli());
        int buckets = (int) Math.min(props.getMaxProcessedIntervals(), (long) Math.ceil(span / iv));
        if (buckets <= 0) return new Processed(List.of(), null);

        DataType type = typeOf(tagId);

        if ("TimeAverage".equals(agg)) {
            List<Sample> samples = raw(tagId, start, end, props.getProcessedMaxSamples() + 1, false);
            if (samples.size() > props.getProcessedMaxSamples()) {
                return new Processed(List.of(), StatusCodes.Bad_TooManyOperations);
            }
            return new Processed(timeAverage(samples, start, iv, buckets, type), null);
        }

        Map<Integer, Double> byBucket = aggregateByBucket(tagId, start, end, iv, agg);
        List<DataValue> out = new ArrayList<>(buckets);
        for (int i = 0; i < buckets; i++) {
            Double v = byBucket.get(i);
            long t0 = start.toEpochMilli() + (long) (i * iv);
            out.add(new DataValue(
                    new Variant(v == null ? null : cast(v, type)),
                    v == null ? new StatusCode(StatusCodes.Bad_NoData) : StatusCode.GOOD,
                    new DateTime(new Date(t0))));
        }
        return new Processed(out, null);
    }

    private Map<Integer, Double> aggregateByBucket(long tagId, Instant start, Instant end,
                                                   double intervalMs, String agg) {
        String fn = aggregateFn(agg);
        // D-H3: GROUP BY по ЯВНОМУ выражению бакета, не по ordinal «1».
        // Ordinal в GROUP BY трактуется движками по-разному (в T-SQL-семействе «1» —
        // константа): неагрегированное выражение бакета выпадает из группировки и
        // сервер отклоняет запрос («Column 'num' is invalid in the select list…»).
        // Повтор выражения в GROUP BY однозначен; ORDER BY по алиасу bucket
        // допустим и в PostgreSQL, и в T-SQL.
        String bucket = "floor(extract(epoch from (ts - ?::timestamptz)) / ?)";
        String sql = "SELECT " + bucket + " AS bucket, " + fn + "(num) AS v "
                + "FROM tag_history "
                + "WHERE tag_id = ? AND ts >= ? AND ts < ? AND num IS NOT NULL "
                + "GROUP BY " + bucket + " ORDER BY bucket";
        Map<Integer, Double> out = new HashMap<>();
        // Порядок параметров: bucket в SELECT (2), bucket в GROUP BY (2), WHERE (3)
        jdbc.query(sql, rs -> {
                    double v = rs.getDouble(2);
                    if (!rs.wasNull()) out.put(rs.getInt(1), v);
                },
                Timestamp.from(start), intervalMs / 1000.0,
                Timestamp.from(start), intervalMs / 1000.0,
                tagId,
                Timestamp.from(start),
                Timestamp.from(end));
        return out;
    }

    static String aggregateFn(String agg) {
        return switch (agg == null ? "Average" : agg) {
            case "Minimum" -> "min";
            case "Maximum" -> "max";
            case "Count" -> "count";
            default -> "avg";
        };
    }

    /** Time-weighted average, step-интерполяция (значение держится до следующего сэмпла). */
    private List<DataValue> timeAverage(List<Sample> s, Instant start, double iv,
                                        int buckets, DataType type) {
        List<DataValue> out = new ArrayList<>(buckets);
        int idx = 0;
        for (int i = 0; i < buckets; i++) {
            long t0 = start.toEpochMilli() + (long) (i * iv);
            long t1 = t0 + (long) iv;

            while (idx < s.size() && s.get(idx).ts().toEpochMilli() <= t0) idx++;

            Double carry = null;
            int j = idx - 1;
            if (j >= 0) carry = s.get(j).num();

            double sum = 0;
            long prev = t0;
            boolean any = false;

            int k = idx;
            while (k < s.size() && s.get(k).ts().toEpochMilli() < t1) {
                long cur = s.get(k).ts().toEpochMilli();
                if (carry != null && cur > prev) { sum += carry * (cur - prev); any = true; }
                prev = cur;
                carry = s.get(k).num();
                k++;
            }
            if (carry != null && t1 > prev) { sum += carry * (t1 - prev); any = true; }

            Double v = (any && t1 > t0) ? sum / (t1 - t0) : null;
            out.add(new DataValue(
                    new Variant(v == null ? null : cast(v, type)),
                    v == null ? new StatusCode(StatusCodes.Bad_NoData) : StatusCode.GOOD,
                    new DateTime(new Date(t0))));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Конвертация
    // ------------------------------------------------------------------

    public DataValue toDataValue(Sample s, DataType type) {
        Object value = s.num() != null ? cast(s.num(), type) : s.txt();
        DateTime ts = new DateTime(Date.from(s.ts()));
        return new DataValue(new Variant(value), qualityToStatus(s.quality()), ts, ts);
    }

    public DataType typeOf(long tagId) {
        return tagRepository.findById(tagId).map(Tag::getDataType).orElse(DataType.STRING);
    }

    private Object cast(Double d, DataType type) {
        if (d == null) return null;
        if (type == null) return d;
        return switch (type) {
            case BOOLEAN -> d != 0;
            case INT16, UINT16, INT32, UINT32 -> d.intValue();
            case BYTE, SBYTE -> d.byteValue();
            case FLOAT -> d.floatValue();
            case STRING -> String.valueOf(d);
            // D-DT: архив хранит epoch-millis в num; UA-клиент обязан получить DateTime
            case DATETIME -> new DateTime(java.time.Instant.ofEpochMilli(d.longValue()));
            default -> d;
        };
    }

    public static StatusCode qualityToStatus(String q) {
        if (q == null) return StatusCode.BAD;
        if (q.startsWith("Good")) return StatusCode.GOOD;
        if (q.startsWith("Uncertain")) return new StatusCode(0x4000_0000L);
        return new StatusCode(0x8000_0000L);
    }
    /** true, если колонка tag_history.sim существует (миграция V11 применена). */
    public boolean simulationFlagsAvailable() {
        Boolean p = simColumnPresent;
        if (p == null) {
            try {
                simColumnPresent = p = !jdbc.queryForList(
                        "SELECT 1 FROM information_schema.columns "
                                + "WHERE table_name = 'tag_history' AND column_name = 'sim'",
                        Integer.class).isEmpty();
            } catch (Exception e) {
                simColumnPresent = p = Boolean.FALSE;
            }
        }
        return p;
    }

    /** Raw с признаком имитации; порядок по возрастанию времени. */
    public java.util.List<FlaggedSample> rawFlagged(long tagId, Instant start, Instant end, int limit) {
        boolean hasSim = simulationFlagsAvailable();
        String sql = "SELECT ts, num, txt, quality" + (hasSim ? ", COALESCE(sim, false)" : ", false")
                + " FROM tag_history WHERE tag_id = ? AND ts >= ? AND ts <= ?"
                + " ORDER BY ts ASC, id ASC" + (limit > 0 ? " LIMIT ?" : "");
        java.util.List<Object> args = new ArrayList<>();
        args.add(tagId);
        args.add(Timestamp.from(start));
        args.add(Timestamp.from(end));
        if (limit > 0) args.add(limit);
        return jdbc.query(sql, (rs, i) -> new FlaggedSample(
                rs.getTimestamp(1).toInstant(),
                (Double) rs.getObject(2),
                rs.getString(3),
                rs.getString(4),
                rs.getBoolean(5)), args.toArray());
    }

    /** Индексы агрегатных интервалов, содержащих хотя бы одну имитированную точку. */
    public java.util.Set<Integer> simulatedBuckets(long tagId, Instant start, Instant end, double intervalMs) {
        if (!simulationFlagsAvailable()) return java.util.Set.of();
        double iv = Math.max(props.getMinProcessingIntervalMs(), intervalMs);
        String sql = "SELECT floor(extract(epoch from (ts - ?::timestamptz)) / ?) AS bucket "
                + "FROM tag_history WHERE tag_id = ? AND ts >= ? AND ts < ? AND sim = true "
                + "GROUP BY 1";
        java.util.Set<Integer> out = new java.util.HashSet<>();
        jdbc.query(sql, (RowCallbackHandler) rs -> out.add(rs.getInt(1)),
                Timestamp.from(start), iv / 1000.0, tagId,
                Timestamp.from(start), Timestamp.from(end));
        return out;
    }
}