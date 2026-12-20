package com.opcproxy.alarm;

import com.opcproxy.persistence.audit.AuditEvent;
import com.opcproxy.persistence.audit.AuditService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** H-6: хранение и выборка событий алармов (JDBC, без JPA-сущности). */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlarmEventService {

    private final JdbcTemplate jdbc;
    private final AlarmProperties props;
    /**
     * Этап 5: alarm_event — не Auditable-сущность, AuditInterceptor её не видит.
     * Квитирование аудируется явно (ТЗ §4.4: «квитирование с указанием исполнителя»).
     */
    private final AuditService auditService;

    public record Event(long id, long tagId, String tagName, Instant ts, String level,
                        boolean active, Double value, Double preset, String quality, String color,
                        boolean ack, String ackBy, Instant ackTs, String note) {
        public Long getId(){
            return id;
        }
        /** Что произошло с уставкой (событие перехода, не снимок состояния). */
        public String stateLabel() {
            return active ? "▲ Сработала" : "▽ Сбросилась";
        }
        /** Пояснение для tooltip: какое условие проверялось и с каким результатом. */
        public String eventHint() {
            String op = switch (level) {
                case "HIGH", "HH" -> "≥";
                case "LOW", "LL"  -> "≤";
                default -> "?";
            };
            String v = value == null ? "—" : String.valueOf(value);
            String p = preset == null ? "—" : String.valueOf(preset);
            return active
                    ? "Условие " + level + " выполнено: " + v + " " + op + " " + p
                    : "Условие " + level + " больше не выполняется: " + v + " " + op + " " + p + " — ложно";
        }
    }

    private static final RowMapper<Event> MAPPER = (ResultSet rs, int i) -> new Event(
            rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getTimestamp(4).toInstant(),
            rs.getString(5), rs.getBoolean(6),
            (Double) rs.getObject(7), (Double) rs.getObject(8),
            rs.getString(9), rs.getString(10),
            rs.getBoolean(11), rs.getString(12),
            rs.getTimestamp(13) == null ? null : rs.getTimestamp(13).toInstant(),
            rs.getString(14));

    private static final String COLS =
            "id, tag_id, tag_name, ts, lvl, active, val, preset, quality, color, ack, ack_by, ack_ts, note";

    public void insert(long tagId, String tagName, Instant ts, String level, boolean active,
                       Double value, Double preset, String quality, String color) {
        try {
            jdbc.update("INSERT INTO alarm_event(tag_id, tag_name, ts, lvl, active, val, preset, quality, color) "
                            + "VALUES (?,?,?,?,?,?,?,?,?)",
                    tagId, tagName, Timestamp.from(ts), level, active, value, preset, quality, color);
        } catch (Exception e) {
            log.debug("alarm_event insert: {}", e.getMessage());
        }
    }

    public List<Event> query(Instant from, Instant to, Set<Long> tagIds, Set<String> levels,
                             boolean onlyUnacked, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM alarm_event WHERE ts >= ? AND ts <= ?");
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.from(from));
        args.add(Timestamp.from(to));
        if (tagIds != null && !tagIds.isEmpty()) {
            sql.append(" AND tag_id IN (").append(placeholders(tagIds.size())).append(")");
            args.addAll(tagIds);
        }
        if (levels != null && !levels.isEmpty()) {
            sql.append(" AND lvl IN (").append(placeholders(levels.size())).append(")");
            args.addAll(levels);
        }
        if (onlyUnacked) sql.append(" AND ack = FALSE");
        sql.append(" ORDER BY ts DESC, id DESC LIMIT ?");
        args.add(Math.max(1, Math.min(props.getMaxRows(), limit)));
        try {
            return jdbc.query(sql.toString(), MAPPER, args.toArray());
        } catch (Exception e) {
            log.warn("alarm_event query: {}", e.getMessage());
            return List.of();
        }
    }

    /** События для маркеров на тренде — по возрастанию времени. */
    public List<Event> forTags(Collection<Long> tagIds, Instant from, Instant to, int limit) {
        if (tagIds == null || tagIds.isEmpty()) return List.of();
        String sql = "SELECT " + COLS + " FROM alarm_event WHERE tag_id IN ("
                + placeholders(tagIds.size()) + ") AND ts >= ? AND ts <= ? ORDER BY ts ASC LIMIT ?";
        List<Object> args = new ArrayList<>(tagIds);
        args.add(Timestamp.from(from));
        args.add(Timestamp.from(to));
        args.add(Math.max(1, limit));
        try {
            return jdbc.query(sql, MAPPER, args.toArray());
        } catch (Exception e) {
            log.debug("alarm_event forTags: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Квитирование + аудит (этап 5).
     *
     * <p>Перед UPDATE выбираем ещё не квитированные id — это точный список
     * объектов для аудита. Сам UPDATE не изменён. При гонке (другой оператор
     * квитировал часть параллельно) список может оказаться шире фактического
     * числа обновлённых строк: расхождение видно в логе и в счётчике аудита.
     *
     * <p>Массовый ACK связывается одним {@code correlationId} (AU-03),
     * при этом каждая строка имеет {@code entityId} — работает переход
     * «аудит конкретного события» (AU-05).
     */
    public int ack(Collection<Long> ids, String user, String note) {
        if (ids == null || ids.isEmpty()) return 0;
        String in = placeholders(ids.size());

        List<Long> targets;
        try {
            targets = jdbc.queryForList(
                    "SELECT id FROM alarm_event WHERE ack = FALSE AND id IN (" + in + ")",
                    Long.class, ids.toArray());
        } catch (Exception e) {
            log.warn("alarm_event ack preselect: {}", e.getMessage());
            targets = List.of();
        }

        String sql = "UPDATE alarm_event SET ack = TRUE, ack_by = ?, ack_ts = ?, note = ? "
                + "WHERE ack = FALSE AND id IN (" + in + ")";
        List<Object> args = new ArrayList<>();
        args.add(user);
        args.add(Timestamp.from(Instant.now()));
        args.add(note);
        args.addAll(ids);
        int updated;
        try {
            updated = jdbc.update(sql, args.toArray());
        } catch (Exception e) {
            log.warn("alarm_event ack: {}", e.getMessage());
            return 0;
        }
        if (updated > 0) {
            auditAck(targets, user, note, updated);
        }
        return updated;
    }

    /** Одна запись на квитированное событие; массовая операция — под общим correlationId. */
    private void auditAck(List<Long> targets, String user, String note, int updated) {
        String actor = user == null || user.isBlank() ? "system" : user;
        String corr = targets.size() > 1 ? UUID.randomUUID().toString() : null;
        String newValue = "ack=true; ackBy=" + actor
                + (note == null || note.isBlank() ? "" : "; note=" + note);

        if (targets.isEmpty()) {
            // преквалификация не удалась, но квитирование прошло — не теряем факт
            auditService.handleAuditEvent(new AuditEvent(null, "AlarmEvent", "ACK",
                    "ack=false", newValue + "; ackedCount=" + updated, actor, null, null));
            log.warn("ACK: квитировано={}, список id не получен — аудит одной сводной строкой", updated);
            return;
        }

        int written = 0;
        int failed = 0;
        for (Long id : targets) {
            try {
                auditService.handleAuditEvent(new AuditEvent(id, "AlarmEvent", "ACK",
                        "ack=false", newValue, actor, null, corr));
                written++;
            } catch (Exception ex) {
                failed++;
                log.warn("ACK audit id={}: {}", id, ex.toString());
            }
        }
        log.info("ACK: квитировано={}, записей аудита={}, ошибок аудита={}{}",
                updated, written, failed,
                updated == targets.size() ? "" : " (преквалификация дала " + targets.size() + " id)");
    }

    public long unackedCount() {
        try {
            Long n = jdbc.queryForObject("SELECT count(*) FROM alarm_event WHERE ack = FALSE", Long.class);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }

    public long activeNow() {
        try {
            Long n = jdbc.queryForObject(
                    "SELECT count(*) FROM alarm_event e WHERE active = TRUE AND ts = "
                            + "(SELECT max(ts) FROM alarm_event x WHERE x.tag_id = e.tag_id AND x.lvl = e.lvl)",
                    Long.class);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }

    public int purge(int days) {
        if (days <= 0) return 0;
        try {
            return jdbc.update("DELETE FROM alarm_event WHERE ts < now() - (? || ' days')::interval",
                    String.valueOf(days));
        } catch (Exception e) {
            log.warn("alarm_event purge: {}", e.getMessage());
            return 0;
        }
    }

    private static String placeholders(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }
}