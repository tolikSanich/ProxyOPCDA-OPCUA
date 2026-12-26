package com.opcproxy.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@AllArgsConstructor
@NoArgsConstructor
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@Entity
@Table(name = "audit_log")
public class AuditLog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @EqualsAndHashCode.Include
    private Long id;

    @Column(nullable = false)
    private LocalDateTime timestamp;

    private String actor;
    @Column(nullable = false)
    private String action;
    @Column(name = "entity_type", nullable = false)
    private String entityType;
    @Column(name = "entity_id")
    private Long entityId;
    @Column(name = "old_value", columnDefinition = "TEXT")
    private String oldValue;
    @Column(name = "new_value", columnDefinition = "TEXT")
    private String newValue;
    @Column(columnDefinition = "TEXT")
    private String details;
    /** MINI-ТЗ §4.4: имя объекта на момент операции (V8). */
    @Column(name = "entity_name", length = 255)
    private String entityName;

    /** Origin действия: UI / REST / IMPORT / SYSTEM (V8). */
    @Column(name = "source", length = 16)
    private String source;

    /** ID массовой операции — объединяет строки одного импорта/привязки (V8). */
    @Column(name = "correlation_id", length = 64)
    private String correlationId;

    @PrePersist
    protected void onCreate() {
        if (timestamp == null) timestamp = LocalDateTime.now();
    }
}