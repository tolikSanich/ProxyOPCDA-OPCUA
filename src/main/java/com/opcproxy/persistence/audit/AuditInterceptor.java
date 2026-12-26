package com.opcproxy.persistence.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Interceptor;
import org.hibernate.type.Type;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Hibernate Interceptor аудита (ТЗ §5.10.5, T-19). Регистрируется Spring Boot
 * автоматически (единственный бин Interceptor).
 *
 * P1-3: formatState теперь пишет ЗНАЧЕНИЯ (name=value), а не только имена полей.
 * Секретные свойства — всегда маска; длина ограничена (TEXT-колонка, читаемость).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditInterceptor implements Interceptor {

    private final ApplicationEventPublisher eventPublisher;

    /** Значения этих свойств НИКОГДА не попадают в audit_log (P0-4/§5.10). */
    private static final Set<String> SECRET_FIELDS = Set.of(
            "passwordEncrypted", "passwordOverrideEncrypted", "passwordHash", "password");
    private static final int MAX_STATE_LEN = 2000;
    /** Диагностика регистрации: первые вызовы видны в логе, дальше — DEBUG. */
    private static final java.util.concurrent.atomic.AtomicInteger FLUSH_LOGGED =
            new java.util.concurrent.atomic.AtomicInteger();
    @Override
    public boolean onPersist(Object entity, Object id, Object[] state,
                             String[] propertyNames, Type[] types) {
        if (entity instanceof Auditable a) {
            eventPublisher.publishEvent(new AuditEvent(
                    (Long) id, entity.getClass().getSimpleName(), "CREATE",
                    null, formatState(propertyNames, state), currentActor(),
                    entity,
                    AuditContext.correlationId(), AuditContext.currentSource(), a.auditName()));
        }
        return Interceptor.super.onPersist(entity, id, state, propertyNames, types);
    }
    // AuditInterceptor — во все три publishEvent добавить пятым аргументом currentActor():
    private String currentActor() {
        var auth = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        return (auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getName())) ? auth.getName() : "system";
    }

    @Override
    public void onRemove(Object entity, Object id, Object[] state,
                         String[] propertyNames, Type[] types) {
        if (entity instanceof Auditable) {
            // ФИКС entity_name: при удалении имя фиксируется НА МОМЕНТ операции —
            // журнал переживает удаление сущности (AU-02).
            eventPublisher.publishEvent(new AuditEvent(
                    (Long) id, entity.getClass().getSimpleName(), "DELETE",
                    formatState(propertyNames, state), null, currentActor(), entity));
        }
        Interceptor.super.onRemove(entity, id, state, propertyNames, types);
    }

    @Override
    public boolean onFlushDirty(Object entity, Object id, Object[] currentState,
                                Object[] previousState, String[] propertyNames, Type[] types) {
        if (entity instanceof Auditable) {
            int n = FLUSH_LOGGED.incrementAndGet();
            if (n <= 5) {
                log.info("AUDIT-INTERCEPTOR #{}: UPDATE {} id={} actor={}",
                        n, entity.getClass().getSimpleName(), id, currentActor());
            } else {
                log.debug("AUDIT-INTERCEPTOR: UPDATE {} id={}",
                        entity.getClass().getSimpleName(), id);
            }
            // ФИКС entity_name (AU-02): седьмой аргумент — САМА сущность.
            // AuditEvent берёт имя через Auditable.auditName(); при null
            // имя объекта в журнале оставалось пустым. id для UPDATE уже
            // известен, поэтому fallback idOf(entity) не задействуется.
            eventPublisher.publishEvent(new AuditEvent(
                    (Long) id, entity.getClass().getSimpleName(), "UPDATE",
                    formatState(propertyNames, previousState),
                    formatState(propertyNames, currentState),
                    currentActor(), entity));
        }
        return Interceptor.super.onFlushDirty(entity, id, currentState, previousState,
                propertyNames, types);
    }
    /** P1-3 (T-19): name=value; секреты — "***"; одно значение <= 200 символов. */
    private String formatState(String[] propertyNames, Object[] state) {
        if (propertyNames == null || state == null) return null;
        int n = Math.min(propertyNames.length, state.length);
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(propertyNames[i]).append('=');
            sb.append(SECRET_FIELDS.contains(propertyNames[i]) ? "***" : safeToString(state[i]));
        }
        sb.append('}');
        if (sb.length() > MAX_STATE_LEN) {
            sb.setLength(MAX_STATE_LEN);
            sb.append("…}");
        }
        return sb.toString();
    }

    /**
     * toString без переносов строк; lazy-прокси и сбойные toString не роняют аудит.
     * Ловим Throwable, а не Exception: рекурсивный toString сущности бросает
     * StackOverflowError (Error) — мимо catch(Exception) он валил HTTP-запрос
     * при переименовании узла иерархии. Аудит best-effort: имя класса вместо падения.
     */
    private String safeToString(Object o) {
        if (o == null) return "null";
        try {
            String s = String.valueOf(o);
            if (s.length() > 200) s = s.substring(0, 200) + "…";
            return s.replace("\r", " ").replace("\n", " ");
        } catch (Throwable e) {
            return "<" + e.getClass().getSimpleName() + ">";
        }
    }
}