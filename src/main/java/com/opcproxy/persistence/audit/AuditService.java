package com.opcproxy.persistence.audit;

import com.opcproxy.persistence.entity.AuditLog;
import com.opcproxy.persistence.repository.AuditLogRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Запись в audit_log (ТЗ §5.10.5, T-19; ФТ-AUD-01…05).
 *
 * ТРИ фикса в одном:
 *  1) AFTER_COMMIT: событие обрабатывается только после коммита — откат
 *     транзакции больше НЕ порождает «аудит несуществующего изменения»,
 *     а id IDENTITY-сущности уже присвоен INSERT'ом (раньше entityId CREATE = null);
 *  2) S-14: батчер — очередь + ВТ-flusher (окно 500 мс / батч 100): импорт
 *     7000 тегов = ~70 INSERT вместо 7000 одиночных с TEXT по 2 КБ;
 *  3) P1-7 сохранён: actor захвачен в потоке запроса (в AuditEvent).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditService {

    private final AuditLogRepository auditLogRepository;

    private static final int BATCH_MAX = 100;
    private static final long FLUSH_WINDOW_MS = 500;
    private static final int QUEUE_CAPACITY = 10_000;

    private final BlockingQueue<AuditEvent> buffer = new ArrayBlockingQueue<>(QUEUE_CAPACITY);

    /** Событийный путь (Interceptor): ждём коммита, запись — асинхронно. */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAuditEvent(AuditEvent event) {
        enqueue(event);
    }

    /** Прямой путь (CertificateService — уже после коммита сервисной транзакции). */
    public void handleAuditEvent(AuditEvent event) {
        enqueue(event);
    }

    private void enqueue(AuditEvent event) {
        if (!buffer.offer(event)) {
            log.error("Audit buffer full ({}), запись потеряна: {} {}",
                    QUEUE_CAPACITY, event.action(), event.entityType());
        }
        ensureFlusher();   // ← NEW: поднять поток, если он умер
    }
    private synchronized void ensureFlusher() {
        if (flusher == null || !flusher.isAlive()) {
            flusher = Thread.ofVirtual().name("audit-flusher").unstarted(this::flushLoop);
            flusher.start();
        }
    }
    private void flushLoop() {
        long idleDeadline = System.currentTimeMillis() + 30_000;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                int written = flushOnce();
                if (written > 0) idleDeadline = System.currentTimeMillis() + 30_000;
                else if (System.currentTimeMillis() > idleDeadline) return;   // поток завершается, enqueue поднимет
                TimeUnit.MILLISECONDS.sleep(FLUSH_WINDOW_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Audit flusher error: {}", e.getMessage());
            }
        }
    }
    /** Flusher-жизненный цикл: стартует лениво, гаснет при простое 30 c. */
    private volatile Thread flusher;

    public int flushOnce() {
        List<AuditEvent> drained = new ArrayList<>(BATCH_MAX);
        buffer.drainTo(drained, BATCH_MAX);
        if (drained.isEmpty()) return 0;

        List<AuditLog> rows = new ArrayList<>(drained.size());
        for (AuditEvent e : drained) {
            AuditLog row = new AuditLog();
            row.setTimestamp(LocalDateTime.now());
            row.setActor(e.actor() != null ? e.actor() : "system");
            row.setAction(e.action());
            row.setEntityType(e.entityType());
            row.setEntityId(e.entityId() != null ? e.entityId() : idOf(e.entity()));
            row.setOldValue(e.oldValue());
            row.setNewValue(e.newValue());
            // MINI-ТЗ §4.4: контекст операции (V8). source всегда задан
            // interceptor'ом; для прямых вызовов без контекста — SYSTEM.
            row.setEntityName(e.entityName());
            row.setSource(e.source() != null ? e.source() : "SYSTEM");
            // Пустой/пробельный id не идентификатор операции: specOf и
            // кнопка «Вся операция» отсекают blank, поэтому хранить его —
            // недостижимая строка в частичном индексе idx_audit_correlation.
            row.setCorrelationId(trimToNull(e.correlationId()));
            rows.add(row);
        }
        try {
            auditLogRepository.saveAll(rows);
            log.debug("Audit flushed: {} rows", rows.size());
        } catch (Exception ex) {
            log.error("Failed to write audit batch ({} rows): {}", rows.size(), ex.getMessage());
        }
        return rows.size();
    }

    /** null/пусто/пробелы → null; иначе значение без краевых пробелов. */
    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }


    private Long idOf(Object entity) {
        if (entity instanceof Auditable a && a.getId() != null) return a.getId();
        return null;
    }

    @jakarta.annotation.PostConstruct
    public void startFlusher() {
        ensureFlusher();
    }


    @PreDestroy
    public void shutdown() {
        if (flusher != null) flusher.interrupt();
        int rest = 0;
        try { while (flushOnce() > 0) rest++; }   // добиваем хвост перед смертью
        catch (Exception ignore) { }
        if (rest > 0) log.info("Audit drained on shutdown: batches={}", rest);
    }


    // ------------------------------------------------------------------
    // Чтение (экран Audit): объект, источник, операция (V8)
    // ------------------------------------------------------------------

    /**
     * Фильтр журнала. entityId != null — записи конкретного объекта
     * (переход «Аудит тега» из карточки); correlationId != null — вся
     * массовая операция целиком (AU-03).
     */
    public record Filter(String entityType, Long entityId, String action, String actor,
                         String source, String correlationId,
                         LocalDateTime from, LocalDateTime to) {
        public static Filter of(String entityType, String action, String actor,
                                LocalDateTime from, LocalDateTime to) {
            return new Filter(entityType, null, action, actor, null, null, from, to);
        }
    }

    @Transactional(readOnly = true)
    public Page<AuditLog> search(Filter f, Pageable pageable) {
        return auditLogRepository.findAll(specOf(f), pageable);
    }

    @Transactional(readOnly = true)
    public long count(Filter f) {
        return auditLogRepository.count(specOf(f));
    }

    /** Совместимость: прежние вызовы без объекта/источника/операции. */
    @Transactional(readOnly = true)
    public Page<AuditLog> search(String entityType, String action, String actor,
                                 LocalDateTime from, LocalDateTime to, Pageable pageable) {
        return search(Filter.of(entityType, action, actor, from, to), pageable);
    }

    @Transactional(readOnly = true)
    public long count(String entityType, String action, String actor,
                      LocalDateTime from, LocalDateTime to) {
        return count(Filter.of(entityType, action, actor, from, to));
    }

    /** Совместимость: вызовы с фильтром по объекту (7 аргументов). */
    @Transactional(readOnly = true)
    public Page<AuditLog> search(String entityType, Long entityId, String action, String actor,
                                 LocalDateTime from, LocalDateTime to, Pageable pageable) {
        return search(new Filter(entityType, entityId, action, actor, null, null, from, to), pageable);
    }

    @Transactional(readOnly = true)
    public long count(String entityType, Long entityId, String action, String actor,
                      LocalDateTime from, LocalDateTime to) {
        return count(new Filter(entityType, entityId, action, actor, null, null, from, to));
    }

    private Specification<AuditLog> specOf(Filter f) {
        return (root, q, cb) -> {
            List<jakarta.persistence.criteria.Predicate> ps = new ArrayList<>();
            if (f.entityType() != null && !f.entityType().isBlank()) {
                // точное совпадение при переходе из карточки, substring — при ручном вводе
                ps.add(f.entityId() != null
                        ? cb.equal(cb.lower(root.get("entityType")), f.entityType().toLowerCase())
                        : cb.like(cb.lower(root.get("entityType")),
                        "%" + f.entityType().toLowerCase() + "%"));
            }
            if (f.entityId() != null) {
                ps.add(cb.equal(root.get("entityId"), f.entityId()));
            }
            if (f.action() != null && !f.action().isBlank()) {
                ps.add(cb.equal(root.get("action"), f.action()));
            }
            if (f.actor() != null && !f.actor().isBlank()) {
                ps.add(cb.like(cb.lower(root.get("actor")), "%" + f.actor().toLowerCase() + "%"));
            }
            if (f.source() != null && !f.source().isBlank()) {
                ps.add(cb.equal(root.get("source"), f.source()));
            }
            if (f.correlationId() != null && !f.correlationId().isBlank()) {
                ps.add(cb.equal(root.get("correlationId"), f.correlationId()));
            }
            if (f.from() != null) ps.add(cb.greaterThanOrEqualTo(root.get("timestamp"), f.from()));
            if (f.to() != null) ps.add(cb.lessThan(root.get("timestamp"), f.to()));
            return cb.and(ps.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
    }

    public List<String> distinctActions()     { return auditLogRepository.findDistinctActions(); }
    public List<String> distinctEntityTypes() { return auditLogRepository.findDistinctEntityTypes(); }
    public List<String> distinctActors()      { return auditLogRepository.findDistinctActors(); }
    public List<String> distinctSources()     { return auditLogRepository.findDistinctSources(); }
}

