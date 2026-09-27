package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.audit.Auditable;
import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * Привязка подключения к учётке UserOpc — 1:1 со стороны подключения
 * (UNIQUE по opc_da_connection_id), N:1 со стороны учётки (ТЗ 4.2 §2.2).
 * Поле priority УДАЛЕНО по решению заказчика (несколько учёток не нужны).
 *
 * Override-поля закрывают кейсы «тот же пользователь, но другой домен/пароль
 * для конкретного подключения» без правки OpcDaConnection.
 */
@AllArgsConstructor
@NoArgsConstructor
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@Entity
@Table(name = "opc_da_connection_user_opc",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_conn_user_binding",
                columnNames = "opc_da_connection_id"))
public class OpcDaConnectionUserOpc implements Auditable {

    @Id
    @EqualsAndHashCode.Include
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "opc_da_connection_id", nullable = false, unique = true)
    private OpcDaConnection connection;

    /** EAGER: всегда читается вместе с привязкой (+ join fetch в репозитории, E-10). */
    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "user_opc_id", nullable = false)
    private UserOpc userOpc;

    // --- Override-поля (нестандартные кейсы) ---
    @Column(name = "domain_override", length = 255)
    private String domainOverride;
    @Column(name = "username_override", length = 128)
    private String usernameOverride;
    @Column(name = "password_override_encrypted", length = 512)
    private String passwordOverrideEncrypted;

    // --- Метаданные (Q-12: пишутся Test-сервисом и tryConnect) ---
    @Column(length = 500)
    private String notes;
    @Column(name = "last_verified_at")
    private LocalDateTime lastVerifiedAt;
    @Enumerated(EnumType.STRING)
    @Column(name = "last_verify_status", length = 16)
    private VerifyStatus lastVerifyStatus = VerifyStatus.UNKNOWN;

    // --- Аудит ---
    @Column(name = "created_by", length = 128)
    private String createdBy;
    @Column(name = "updated_by", length = 128)
    private String updatedBy;
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist protected void onCreate() { createdAt = updatedAt = LocalDateTime.now(); }
    @PreUpdate protected void onUpdate() { updatedAt = LocalDateTime.now(); }

    public enum VerifyStatus { OK, FAILED, UNKNOWN }
}