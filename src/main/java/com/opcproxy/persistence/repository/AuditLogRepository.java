package com.opcproxy.persistence.repository;

import com.opcproxy.persistence.entity.AuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AuditLogRepository
        extends JpaRepository<AuditLog, Long>, JpaSpecificationExecutor<AuditLog> {

    /** Словари для фильтров экрана Audit (ТЗ §5.9). */
    @Query("select distinct a.action from AuditLog a order by a.action")
    List<String> findDistinctActions();

    @Query("select distinct a.entityType from AuditLog a order by a.entityType")
    List<String> findDistinctEntityTypes();

    @Query("select distinct a.actor from AuditLog a order by a.actor")
    List<String> findDistinctActors();

    /** MINI-ТЗ §4.4 / AU-02: словарь источников (UI/REST/IMPORT/SYSTEM). */
    @Query("select distinct a.source from AuditLog a where a.source is not null order by a.source")
    List<String> findDistinctSources();
}