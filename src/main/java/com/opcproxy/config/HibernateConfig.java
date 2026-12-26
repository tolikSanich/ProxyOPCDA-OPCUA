package com.opcproxy.config;

import com.opcproxy.persistence.audit.AuditInterceptor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.cfg.AvailableSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;

/**
 * Явная регистрация AuditInterceptor в Hibernate (ТЗ §5.10.5, AU-01).
 *
 * <p>Прежняя версия полагалась на «Spring Boot сам подхватит бин Interceptor».
 * На Boot 4 / Hibernate 7 это не срабатывает: в audit_log попадали ТОЛЬКО
 * явные вызовы handleAuditEvent (Certificate, AlarmEvent), ни одной записи
 * по Auditable-сущностям (Tag/OpcDaConnection/HierarchyNode) — 0 строк.
 *
 * <p>Свойство выставляется на фабрике до её инициализации, через Spring ORM
 * API (пакет не менялся), а не через Boot-автоконфигурацию — её пакеты
 * в Boot 4 переехали (как Flyway → …flyway.autoconfigure).
 *
 * <p>Идемпотентно: если интерцептор уже задан автоконфигурацией, значение
 * будет тем же бином — дублирования событий не возникает.
 */
@Slf4j
@Configuration
public class HibernateConfig {

    /**
     * static @Bean — BeanPostProcessor создаётся до обычных бинов.
     * AuditInterceptor берётся через ObjectProvider лениво, внутри callback'а:
     * зависимость в сигнатуре BPP привела бы к ранней инициализации бина
     * и предупреждению «not eligible for post-processing».
     */
    @Bean
    static BeanPostProcessor auditInterceptorRegistrar(ObjectProvider<AuditInterceptor> interceptor) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (!(bean instanceof LocalContainerEntityManagerFactoryBean emf)) {
                    return bean;
                }
                AuditInterceptor ai = interceptor.getIfAvailable();
                if (ai == null) {
                    log.error("AUDIT: бин AuditInterceptor недоступен — аудит конфигурации "
                            + "работать НЕ будет (изменения тегов/подключений не журналируются)");
                    return bean;
                }
                emf.getJpaPropertyMap().put(AvailableSettings.INTERCEPTOR, ai);
                log.info("AUDIT: AuditInterceptor зарегистрирован в Hibernate явно (фабрика '{}')",
                        beanName);
                return bean;
            }
        };
    }
}