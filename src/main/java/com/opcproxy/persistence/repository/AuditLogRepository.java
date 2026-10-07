package com.opcproxy.persistence.repository;

import com.opcproxy.persistence.entity.AuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

@Repository
public interface AuditLogRepository extends JpaRepository<AuditLog, Long>, JpaSpecificationExecutor<AuditLog> {

    /** Словари для фильтров экрана Audit (ТЗ §5.9). */
    @org.springframework.data.jpa.repository.Query("select distinct a.action from AuditLog a order by a.action")
    java.util.List<String> findDistinctActions();

    @org.springframework.data.jpa.repository.Query("select distinct a.entityType from AuditLog a order by a.entityType")
    java.util.List<String> findDistinctEntityTypes();

    @org.springframework.data.jpa.repository.Query("select distinct a.actor from AuditLog a order by a.actor")
    java.util.List<String> findDistinctActors();
}