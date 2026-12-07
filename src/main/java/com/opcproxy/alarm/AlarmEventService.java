package com.opcproxy.alarm;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/** H-6: хранение и выборка событий алармов (JDBC, без JPA-сущности). */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlarmEventService {

    private final JdbcTemplate jdbc;
    private final AlarmProperties props;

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

    public int ack(Collection<Long> ids, String user, String note) {
        if (ids == null || ids.isEmpty()) return 0;
        String sql = "UPDATE alarm_event SET ack = TRUE, ack_by = ?, ack_ts = ?, note = ? "
                + "WHERE ack = FALSE AND id IN (" + placeholders(ids.size()) + ")";
        List<Object> args = new ArrayList<>();
        args.add(user);
        args.add(Timestamp.from(Instant.now()));
        args.add(note);
        args.addAll(ids);
        try {
            return jdbc.update(sql, args.toArray());
        } catch (Exception e) {
            log.warn("alarm_event ack: {}", e.getMessage());
            return 0;
        }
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