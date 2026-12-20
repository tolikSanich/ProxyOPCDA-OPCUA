package com.opcproxy.alarm;

import com.opcproxy.persistence.audit.AuditEvent;
import com.opcproxy.persistence.audit.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Этап 5: аудит квитирования. alarm_event — JDBC без JPA-сущности,
 * AuditInterceptor его не видит, поэтому проверяем явную публикацию AuditEvent.
 */
class AlarmEventServiceAckAuditTest {

    private JdbcTemplate jdbc;
    private AuditService audit;
    private AlarmEventService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        audit = mock(AuditService.class);
        service = new AlarmEventService(jdbc, new AlarmProperties(), audit);
    }

    /** Преквалификация вернула unacked, UPDATE обновил updated строк. */
    private void stub(List<Long> unacked, int updated) {
        when(jdbc.queryForList(anyString(), eq(Long.class), any(Object[].class)))
                .thenReturn(unacked);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(updated);
    }

    @Test
    void empty_ids_no_db_no_audit() {
        assertEquals(0, service.ack(List.of(), "op", null));
        verifyNoInteractions(jdbc, audit);
    }

    @Test
    void single_ack_writes_one_event_with_entity_id_and_note() {
        stub(List.of(10L), 1);

        assertEquals(1, service.ack(List.of(10L), "operator", "датчик заменён"));

        ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(1)).handleAuditEvent(cap.capture());
        AuditEvent e = cap.getValue();
        assertEquals(10L, e.entityId());
        assertEquals("AlarmEvent", e.entityType());
        assertEquals("ACK", e.action());
        assertEquals("operator", e.actor());
        assertEquals("ack=false", e.oldValue());
        assertTrue(e.newValue().contains("ack=true"));
        assertTrue(e.newValue().contains("датчик заменён"));
        assertNull(e.correlationId(), "одиночная операция не требует correlationId");
    }

    @Test
    void bulk_ack_shares_one_correlation_id() {
        stub(List.of(1L, 2L, 3L), 3);

        assertEquals(3, service.ack(List.of(1L, 2L, 3L), "op", null));

        ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(3)).handleAuditEvent(cap.capture());
        List<AuditEvent> events = cap.getAllValues();
        String corr = events.get(0).correlationId();
        assertNotNull(corr, "массовая операция обязана иметь correlationId (AU-03)");
        assertTrue(events.stream().allMatch(e -> corr.equals(e.correlationId())));
        assertEquals(List.of(1L, 2L, 3L), events.stream().map(AuditEvent::entityId).toList());
    }

    @Test
    void already_acked_writes_nothing() {
        stub(List.of(), 0);

        assertEquals(0, service.ack(List.of(5L), "op", "повтор"));

        verify(audit, never()).handleAuditEvent(any());
    }

    @Test
    void null_actor_becomes_system() {
        stub(List.of(7L), 1);

        service.ack(List.of(7L), null, null);

        ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).handleAuditEvent(cap.capture());
        assertEquals("system", cap.getValue().actor());
    }

    @Test
    void preselect_failure_falls_back_to_summary_row() {
        when(jdbc.queryForList(anyString(), eq(Long.class), any(Object[].class)))
                .thenThrow(new RuntimeException("db down"));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(2);

        assertEquals(2, service.ack(List.of(1L, 2L), "op", "n"));

        ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(1)).handleAuditEvent(cap.capture());
        assertNull(cap.getValue().entityId(), "сводная строка — список id неизвестен");
        assertTrue(cap.getValue().newValue().contains("ackedCount=2"));
    }
}