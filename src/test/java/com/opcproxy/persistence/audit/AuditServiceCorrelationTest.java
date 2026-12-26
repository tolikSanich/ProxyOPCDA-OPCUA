package com.opcproxy.persistence.audit;

import com.opcproxy.persistence.entity.AuditLog;
import com.opcproxy.persistence.repository.AuditLogRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Контекст операции в журнале аудита — контракт V8.
 *
 * <p>correlationId пишется в ОТДЕЛЬНУЮ колонку {@code correlation_id}
 * (V8 «audit operation context»), а не в {@code details} как JSON.
 * Прежняя редакция теста проверяла до-V8 способ хранения и падала на
 * {@code getDetails()}, который с V8 всегда null.
 *
 * <p>{@code details} остаётся свободным для человекочитаемых деталей:
 * AuditDiff и AuditXlsxWriter показывают его как «Детали». Дублировать
 * туда машинный контекст нельзя — это мусор в UI/выгрузке и второй
 * источник истины. Инвариант зафиксирован проверкой details == null.
 *
 * <p>Кавычки и обратные слэши хранятся ДОСЛОВНО: отдельной колонке
 * экранирование не нужно. Это сильнее прежней проверки JSON-escape —
 * тест доказывает lossless-хранение, а не корректность склейки строки.
 *
 * <p>Запись асинхронная (ВТ-flusher), поэтому ждём факт saveAll, а не
 * зовём flushOnce вручную — иначе гонка с фоновым потоком.
 */
class AuditServiceCorrelationTest {

    private AuditLogRepository repo;
    private AuditService service;
    private final List<AuditLog> written = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        // AuditContext — ThreadLocal: без сброса контекст соседнего теста
        // на том же потоке подменил бы correlationId/source.
        AuditContext.clear();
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
        AuditContext.clear();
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
    void correlation_id_written_to_column() throws Exception {
        service.handleAuditEvent(new AuditEvent(42L, "Tag", "IMPORT",
                null, "total=10", "operator", null, "corr-1"));

        AuditLog row = awaitSingleRow();
        assertEquals(42L, row.getEntityId());
        assertEquals("Tag", row.getEntityType());
        assertEquals("IMPORT", row.getAction());
        assertEquals("operator", row.getActor());
        assertEquals("corr-1", row.getCorrelationId());
        // details свободен для человекочитаемых деталей (AU-02/AU-03)
        assertNull(row.getDetails(), "контекст операции не должен дублироваться в details");
        // вне HTTP-запроса currentSource() = SYSTEM (V8, колонка source)
        assertEquals("SYSTEM", row.getSource());
        assertNotNull(row.getTimestamp());
    }

    @Test
    void without_correlation_id_column_stays_null() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "UPDATE",
                "a=1", "a=2", "op", null, null));

        AuditLog row = awaitSingleRow();
        assertNull(row.getCorrelationId());
        assertNull(row.getDetails());
    }

    @Test
    void blank_correlation_id_is_ignored() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "UPDATE",
                null, "x", "op", null, "   "));

        // Пробельный id не идентификатор операции: specOf и «Вся операция»
        // отсекают blank, значит хранить его — недостижимый мусор в индексе.
        assertNull(awaitSingleRow().getCorrelationId());
    }

    @Test
    void quotes_and_backslashes_stored_verbatim() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "IMPORT",
                null, "x", "op", null, "a\"b\\c"));

        // Отдельная колонка не требует экранирования — значение lossless.
        assertEquals("a\"b\\c", awaitSingleRow().getCorrelationId());
    }

    @Test
    void null_actor_defaults_to_system() throws Exception {
        service.handleAuditEvent(new AuditEvent(1L, "Tag", "CREATE",
                null, "x", null, null, null));

        assertEquals("system", awaitSingleRow().getActor());
    }
}