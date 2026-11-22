package com.opcproxy.opcua.history;

import com.opcproxy.config.HistoryProperties;
import com.opcproxy.history.HistoryIndex;
import com.opcproxy.history.HistoryMetrics;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.history.HistoryQueryService.Page;
import com.opcproxy.history.HistoryQueryService.Processed;
import com.opcproxy.history.HistoryQueryService.Sample;
import com.opcproxy.persistence.enums.DataType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.server.AddressSpace.HistoryReadContext;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OPC UA HistoryRead (Milo 1.2.0-RC1).
 *
 * <p>H-1: страницы читаются из БД keyset-методом (LIMIT pageSize+1), весь диапазон
 * в память не загружается. Continuation point — opaque токен, привязанный к Session;
 * лимиты per-Session и глобальный, вытеснение старейшего токена этой же сессии.
 * Токены не инвалидируются по простою — только по закрытию Session, release или вытеснению.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UaHistoryProvider {
    private final HistoryMetrics metrics;
    private final HistoryProperties props;
    private final HistoryQueryService query;
    private final HistoryIndex index;

    private volatile OpcUaServer server;

    /** Состояние дочитывания: keyset-позиция, а не offset. */
    private record Cursor(long tagId, Instant start, Instant end, boolean reverse,
                          boolean bounds, boolean firstPage, int pageSize,
                          Instant nextTs, Long nextId, Session session) {}

    private final Map<ByteString, Cursor> cursors = new ConcurrentHashMap<>();
    private final Map<Session, Deque<ByteString>> bySession = new ConcurrentHashMap<>();

    public void bind(OpcUaServer server) {
        this.server = server;
    }
    /** H-3: число активных continuation points для метрики. */
    public int activeContinuationPoints() {
        return cursors.size();
    }
    // ------------------------------------------------------------------
    // HistoryRead
    // ------------------------------------------------------------------
    public List<HistoryReadResult> historyRead(HistoryReadContext ctx, HistoryReadDetails details,
                                               TimestampsToReturn ts, List<HistoryReadValueId> ids) {
        Timer.Sample sample = metrics.startQuery();
        String mode = modeOf(details, ids);
        boolean ok = true;
        try {
            List<HistoryReadResult> results = doHistoryRead(ctx, details, ts, ids);
            for (HistoryReadResult r : results) {
                if (r.getStatusCode() != null && r.getStatusCode().isBad()) { ok = false; break; }
            }
            return results;
        } catch (RuntimeException e) {
            ok = false;
            throw e;
        } finally {
            metrics.stopQuery(sample, mode, ok);
        }
    }

    private static String modeOf(HistoryReadDetails details, List<HistoryReadValueId> ids) {
        if (ids != null) {
            for (HistoryReadValueId id : ids) {
                ByteString cp = id.getContinuationPoint();
                if (cp != null && cp.length() > 0) return "continuation";
            }
        }
        if (details instanceof ReadRawModifiedDetails) return "raw";
        if (details instanceof ReadAtTimeDetails) return "attime";
        if (details instanceof ReadProcessedDetails) return "processed";
        return "unsupported";
    }
    public List<HistoryReadResult> doHistoryRead(HistoryReadContext ctx, HistoryReadDetails details,
                                               TimestampsToReturn ts, List<HistoryReadValueId> ids) {
        if (!props.isEnabled() || server == null) {
            return failAll(ids, StatusCodes.Bad_HistoryOperationUnsupported);
        }
        if (ts == TimestampsToReturn.Neither) {
            return failAll(ids, StatusCodes.Bad_TimestampsToReturnInvalid);
        }

        Session session = ctx.getSession().orElse(null);
        Set<ByteString> createdInRequest = new HashSet<>();
        List<HistoryReadResult> out = new ArrayList<>(ids.size());
        for (HistoryReadValueId id : ids) {
            try {
                out.add(readOne(session, details, ts, id, createdInRequest));
            } catch (Exception e) {
                log.debug("historyRead({}): {}", id.getNodeId(), e.getMessage());
                out.add(bad(StatusCodes.Bad_InternalError));
            }
        }
        return out;
    }

    private HistoryReadResult readOne(Session session, HistoryReadDetails details,
                                      TimestampsToReturn ts, HistoryReadValueId id,
                                      Set<ByteString> createdInRequest) {
        Long tagId = index.tagId(id.getNodeId());
        if (tagId == null) return bad(StatusCodes.Bad_NodeIdUnknown);

        ByteString cp = id.getContinuationPoint();
        if (cp != null && cp.length() > 0) {
            Cursor c = take(cp, session);
            if (c == null) return bad(StatusCodes.Bad_ContinuationPointInvalid);
            // дочитывание не должно получать Bad_NoContinuationPoints: слот уже освобождён
            return fetchPage(c, ts, createdInRequest, true);
        }

        if (details instanceof ReadRawModifiedDetails raw) {
            if (Boolean.TRUE.equals(raw.getIsReadModified())) {
                return bad(StatusCodes.Bad_HistoryOperationUnsupported);
            }
            Instant start = toInstant(raw.getStartTime(), Instant.now().minusSeconds(3600));
            Instant end = toInstant(raw.getEndTime(), Instant.now());
            if (end.isBefore(start)) return bad(StatusCodes.Bad_InvalidTimestampArgument);

            int requested = raw.getNumValuesPerNode() != null ? raw.getNumValuesPerNode().intValue() : 0;
            int pageSize = requested > 0 ? requested : props.getDefaultPageSize();
            if (props.getMaxValuesPerNode() > 0) {
                pageSize = Math.min(pageSize, props.getMaxValuesPerNode());
            }
            pageSize = Math.max(1, pageSize);

            Cursor c = new Cursor(tagId, start, end, false,
                    Boolean.TRUE.equals(raw.getReturnBounds()), true, pageSize, null, null, session);
            return fetchPage(c, ts, createdInRequest, false);
        }

        if (details instanceof ReadAtTimeDetails at) {
            DateTime[] req = at.getReqTimes();
            List<Instant> times = new ArrayList<>();
            if (req != null) for (DateTime d : req) times.add(toInstant(d, Instant.now()));
            if (times.isEmpty()) return bad(StatusCodes.Bad_NothingToDo);
            return ok(query.atTime(tagId, times), ts, null);
        }

        if (details instanceof ReadProcessedDetails pr) {
            Instant start = toInstant(pr.getStartTime(), Instant.now().minusSeconds(3600));
            Instant end = toInstant(pr.getEndTime(), Instant.now());
            if (end.isBefore(start)) return bad(StatusCodes.Bad_InvalidTimestampArgument);
            double interval = pr.getProcessingInterval() != null ? pr.getProcessingInterval() : 1000.0;
            Processed p = query.processed(tagId, start, end, interval, aggregateName(pr.getAggregateType()));
            if (p.errorStatus() != null) return bad(p.errorStatus());
            return ok(p.values(), ts, null);
        }

        return bad(StatusCodes.Bad_HistoryOperationUnsupported);
    }

    /** Одна страница: читается ровно pageSize+1 строк из БД. */
    private HistoryReadResult fetchPage(Cursor c, TimestampsToReturn ts,
                                        Set<ByteString> createdInRequest, boolean continuing) {
        Page page = query.page(c.tagId(), c.start(), c.end(), c.reverse(),
                c.pageSize(), c.nextTs(), c.nextId());
        DataType type = query.typeOf(c.tagId());

        List<DataValue> values = new ArrayList<>(page.samples().size() + 2);
        if (c.firstPage() && c.bounds()) {
            Sample b = query.boundBefore(c.tagId(), c.start());
            if (b != null) values.add(query.toDataValue(b, type));
        }
        for (Sample s : page.samples()) values.add(query.toDataValue(s, type));
        if (c.firstPage() && c.bounds() && !page.hasMore()) {
            Sample a = query.boundAfter(c.tagId(), c.end());
            if (a != null) values.add(query.toDataValue(a, type));
        }

        ByteString next = null;
        if (page.hasMore()) {
            Cursor nc = new Cursor(c.tagId(), c.start(), c.end(), c.reverse(),
                    false, false, c.pageSize(), page.nextTs(), page.nextId(), c.session());
            next = allocate(nc, createdInRequest);
            if (next == null) return bad(StatusCodes.Bad_NoContinuationPoints);
        }
        return ok(values, ts, next);
    }

    // ------------------------------------------------------------------
    // Continuation points
    // ------------------------------------------------------------------

    /** Вызывается из HistoryAttributeServiceSet при releaseContinuationPoints=true. */
    public HistoryReadResult release(Session session, HistoryReadValueId id) {
        ByteString cp = id.getContinuationPoint();
        if (cp == null || cp.length() == 0) return bad(StatusCodes.Bad_ContinuationPointInvalid);
        return take(cp, session) == null
                ? bad(StatusCodes.Bad_ContinuationPointInvalid)
                : new HistoryReadResult(StatusCode.GOOD, null, null);
    }

    private Cursor take(ByteString token, Session session) {
        Cursor c = cursors.remove(token);
        if (c == null) return null;
        if (c.session() != session) {   // токен чужой сессии — не отдаём и не consuming
            cursors.put(token, c);
            return null;
        }
        Deque<ByteString> q = bySession.get(session);
        if (q != null) {
            synchronized (q) { q.remove(token); }
        }
        return c;
    }

    private ByteString allocate(Cursor c, Set<ByteString> createdInRequest) {
        Session s = c.session();
        Deque<ByteString> q = s == null ? null
                : bySession.computeIfAbsent(s, k -> new ArrayDeque<>());

        int perSession = Math.max(1, props.getMaxContinuationPointsPerSession());
        int global = Math.max(1, props.getMaxContinuationPointsGlobal());

        if (q != null) {
            synchronized (q) {
                while (q.size() >= perSession || cursors.size() >= global) {
                    ByteString victim = null;
                    for (ByteString t : q) {
                        if (!createdInRequest.contains(t)) { victim = t; break; }
                    }
                    if (victim == null) break;   // нечего вытеснять
                    q.remove(victim);
                    cursors.remove(victim);
                }
            }
        }
        if (cursors.size() >= global) return null;

        ByteString token = ByteString.of(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        cursors.put(token, c);
        createdInRequest.add(token);
        if (q != null) {
            synchronized (q) { q.addLast(token); }
        }
        return token;
    }

    /** Чистка токенов закрытых сессий (без TTL: простой не инвалидирует токен). */
    @Scheduled(fixedDelay = 60_000)
    public void sweep() {
        bySession.entrySet().removeIf(e -> {
            Session s = e.getKey();
            boolean dead = s == null || s.isClosed();
            if (dead) {
                Deque<ByteString> q = e.getValue();
                synchronized (q) {
                    for (ByteString t : q) cursors.remove(t);
                    q.clear();
                }
            }
            return dead;
        });
        cursors.entrySet().removeIf(e -> {
            Session s = e.getValue().session();
            return s != null && s.isClosed();
        });
    }

    // ------------------------------------------------------------------
    // Кодирование результата
    // ------------------------------------------------------------------

    private HistoryReadResult ok(List<DataValue> values, TimestampsToReturn ts, ByteString cp) {
        HistoryData data = new HistoryData(applyTimestamps(values, ts).toArray(new DataValue[0]));
        try {
            ExtensionObject ext = ExtensionObject.encode(server.getStaticEncodingContext(), data);
            return new HistoryReadResult(StatusCode.GOOD, cp, ext);
        } catch (Exception e) {
            log.warn("HistoryData encode failed: {}", e.getMessage());
            return bad(StatusCodes.Bad_InternalError);
        }
    }

    private List<DataValue> applyTimestamps(List<DataValue> values, TimestampsToReturn ts) {
        List<DataValue> out = new ArrayList<>(values.size());
        for (DataValue v : values) {
            DateTime src = v.getSourceTime();
            DateTime srv = v.getServerTime();
            DateTime s = (ts == TimestampsToReturn.Server || ts == TimestampsToReturn.Both) ? srv : null;
            DateTime r = (ts == TimestampsToReturn.Source || ts == TimestampsToReturn.Both) ? src : null;
            out.add(new DataValue(v.getValue(), v.getStatusCode(), r, s));
        }
        return out;
    }

    private static HistoryReadResult bad(long code) {
        return new HistoryReadResult(new StatusCode(code), null, null);
    }

    private List<HistoryReadResult> failAll(List<HistoryReadValueId> ids, long code) {
        List<HistoryReadResult> r = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) r.add(bad(code));
        return r;
    }

    private String aggregateName(NodeId[] types) {
        if (types == null || types.length == 0) return "Average";
        NodeId n = types[0];
        if (NodeIds.AggregateFunction_Minimum.equals(n)) return "Minimum";
        if (NodeIds.AggregateFunction_Maximum.equals(n)) return "Maximum";
        if (NodeIds.AggregateFunction_Count.equals(n)) return "Count";
        if (NodeIds.AggregateFunction_TimeAverage2.equals(n)) return "TimeAverage";
        return "Average";
    }

    private static Instant toInstant(DateTime dt, Instant def) {
        if (dt == null || dt.isNull()) return def;
        return Instant.ofEpochMilli(dt.getJavaTime());
    }
}