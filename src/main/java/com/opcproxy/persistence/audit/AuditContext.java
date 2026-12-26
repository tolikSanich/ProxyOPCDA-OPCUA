package com.opcproxy.persistence.audit;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * Контекст операции аудита на поток (MINI-ТЗ §4.4, AU-02/AU-03).
 *
 * <p>correlationId объединяет все строки одной массовой операции; source
 * переопределяет авто-детект (IMPORT для импорта). Захватывается в потоке
 * запроса при создании события, а не в async-flusher'е — там ThreadLocal пуст.
 *
 * <p>Два способа обёртки операции:
 * <ul>
 *   <li>{@link #set(String)} + {@link #clear()} в finally — для методов,
 *       где нужен явный контроль (CSV-импорт, массовое перемещение);</li>
 *   <li>{@link #callWithImport(Callable)} — то же самое одной обёрткой
 *       с восстановлением прежнего контекста (вложенные вызовы безопасны).</li>
 * </ul>
 */
public final class AuditContext {

    private static final ThreadLocal<String> CORRELATION = new ThreadLocal<>();
    private static final ThreadLocal<String> SOURCE = new ThreadLocal<>();

    private AuditContext() {}

    // ---------------- correlationId ----------------

    public static String correlationId() { return CORRELATION.get(); }

    public static void setCorrelationId(String id) { CORRELATION.set(id); }

    public static void clearCorrelationId() { CORRELATION.remove(); }

    // ---------------- source ----------------

    /** Явный origin (IMPORT); перекрывает авто-детект. */
    public static void setSource(String source) { SOURCE.set(source); }

    public static void clearSource() { SOURCE.remove(); }

    /**
     * Начало массовой операции: фиксирует origin и, если correlationId ещё
     * не задан, генерирует его — все события операции получат один идентификатор
     * (AU-03). Повторный set в рамках той же операции correlationId не меняет.
     *
     * <p>Обязательно парный {@link #clear()} в finally — иначе ThreadLocal
     * протечёт в следующий запрос на том же виртуальном потоке-носителе.
     */
    public static void set(String source) {
        setSource(source);
        if (CORRELATION.get() == null) {
            CORRELATION.set(UUID.randomUUID().toString());
        }
    }

    /** Снять оба значения (конец операции). */
    public static void clear() {
        CORRELATION.remove();
        SOURCE.remove();
    }

    // ---------------- авто-детект ----------------

    /**
     * Origin действия: явный override → REST (/api/) → UI (Vaadin request) →
     * SYSTEM (фон/планировщик). Читается в потоке запроса.
     */
    public static String currentSource() {
        String explicit = SOURCE.get();
        if (explicit != null && !explicit.isBlank()) return explicit;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes sra) {
            String uri = sra.getRequest().getRequestURI();
            if (uri != null) {
                return uri.startsWith("/api/") ? "REST" : "UI";
            }
        }
        return "SYSTEM";
    }

    // ---------------- обёртка ----------------

    /** Обёртка массовой операции: один correlationId + source=IMPORT. */
    public static <T> T callWithImport(Callable<T> body) throws Exception {
        String prevCorr = CORRELATION.get();
        String prevSrc = SOURCE.get();
        CORRELATION.set(UUID.randomUUID().toString());
        SOURCE.set("IMPORT");
        try {
            return body.call();
        } finally {
            restore(CORRELATION, prevCorr);
            restore(SOURCE, prevSrc);
        }
    }

    private static void restore(ThreadLocal<String> tl, String prev) {
        if (prev == null) tl.remove(); else tl.set(prev);
    }
}