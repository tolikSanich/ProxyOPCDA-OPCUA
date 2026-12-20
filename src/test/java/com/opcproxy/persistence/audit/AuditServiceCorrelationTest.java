package com.opcproxy.persistence.audit;

import com.opcproxy.persistence.entity.AuditLog;
import com.opcproxy.persistence.repository.AuditLogRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * Этап 5: correlationId массовой операции кладётся в audit_log.details как JSON
 * (колонки correlation_id в схеме нет — миграции immutable).
 *
 * <p>Запись асинхронная (ВТ-flusher), поэтому ждём факт saveAll, а не вызываем
 * flushOnce вручную — иначе гонка с фоновым потоком.
 */
class AuditServiceCorrelationTest {

    private AuditLogRepository repo;
    private AuditService service;
    private final List<AuditLog> written = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        repo = mock(AuditLogRepository.class);
        when(repo.saveAll(anyList())).thenAnswer(inv -> {
            Iterable<AuditLog> rows = inv.getArgument(0);
            rows.forEach(written::add);
            return List.of();
        });
        service = new AuditService(repo);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    private AuditLog awaitSingleRow() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (written.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(1, written.size(), "ожидалась ровно одна строка аудита");
        return written.get(0);
    }

    @Test
    void correlation_id_written_as_details_json() throws Exception {
        service.handleAuditEvent(new AuditEvent(42L, "Tag", "IMPORT",
                null, "total=10", "operator", null, "corr-1"));

        AuditLog row = awaitSingleRow();
        assertEquals(42L, row.getEntityId());
        assertEquals("Tag", row.getEntityType());
        assertEquals("IMPORT", row.getAction());
        assertEquals("operator", row.getActor());
        assertEquals("{\"correlationId\":\"corr-1\"}", row.getDetails());
        assertNotNull(row.getTimestamp());
    }

    @Test
    void without_correlation_id_details_stays_null() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "UPDATE",
                "a=1", "a=2", "op", null, null));

        assertNull(awaitSingleRow().getDetails());
    }

    @Test
    void blank_correlation_id_is_ignored() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "UPDATE",
                null, "x", "op", null, "   "));

        assertNull(awaitSingleRow().getDetails());
    }

    @Test
    void quotes_and_backslashes_escaped() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "IMPORT",
                null, "x", "op", null, "a\"b\\c"));

        assertEquals("{\"correlationId\":\"a\\\"b\\\\c\"}", awaitSingleRow().getDetails());
    }

    @Test
    void null_actor_defaults_to_system() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "CREATE",
                null, "x", null, null, null));

        assertEquals("system", awaitSingleRow().getActor());
    }
}