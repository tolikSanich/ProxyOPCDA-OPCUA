package com.opcproxy.persistence.audit;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Диагностика регистрации аудит-интерцептора (AU-01).
 *
 * <p>Печатает фактический интерцептор Hibernate. Если это НЕ AuditInterceptor
 * (например org.hibernate.EmptyInterceptor), аудит конфигурации не работает:
 * события по Auditable-сущностям не публикуются вовсе — в audit_log попадают
 * только явные вызовы handleAuditEvent.
 *
 * <p>Сессию открываем/закрываем сами: транзакция не нужна, читаем только
 * ссылку на интерцептор. EntityManagerFactory — через конструктор,
 * циклов не создаёт (фабрика не зависит от этого бина).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditRegistrationDiagnostics {

    private final EntityManagerFactory emf;

    @EventListener(ApplicationReadyEvent.class)
    public void report() {
        try (EntityManager em = emf.createEntityManager()) {
            SessionImplementor session = em.unwrap(SessionImplementor.class);
            String actual = session.getInterceptor().getClass().getName();
            boolean ok = session.getInterceptor() instanceof AuditInterceptor;
            if (ok) {
                log.info("AUDIT-DIAG: интерцептор Hibernate = {} — аудит конфигурации активен", actual);
            } else {
                log.error("AUDIT-DIAG: интерцептор Hibernate = {} (ожидался AuditInterceptor). "
                        + "Изменения тегов/подключений/иерархии НЕ журналируются. "
                        + "Проверьте регистрацию hibernate.session_factory.interceptor "
                        + "в HibernateConfig.", actual);
            }
        } catch (Exception e) {
            log.warn("AUDIT-DIAG: не удалось прочитать интерцептор Hibernate: {}", e.toString());
        }
    }
}