package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.audit.Auditable;
import com.opcproxy.persistence.enums.ServerType;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Централизованный справочник учётных данных OPC DA/UA (ТЗ 4.2 §2.1).
 * Одна учётка может привязываться ко многим подключениям через
 * OpcDaConnectionUserOpc. Пароль — только ENC(...), в UI — маска.
 * <p>
 * Реализует Auditable => CREATE/UPDATE/DELETE автоматически в audit_log.
 */
@AllArgsConstructor
@NoArgsConstructor
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@Entity
@Table(name = "user_opc",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_user_opc_username_domain_type",
                columnNames = {"username", "domain", "server_type"}))
public class UserOpc implements Auditable {

    @Id
    @EqualsAndHashCode.Include
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String username;

    /**
     * Всегда ENC(...) от PasswordCipher (ТЗ 4.2 §7.3 базового ТЗ).
     */
    @Column(name = "password_encrypted", nullable = false, length = 512)
    private String passwordEncrypted;

    @Enumerated(EnumType.STRING)
    @Column(name = "server_type", nullable = false, length = 16)
    private ServerType serverType;

    @Column(nullable = false, length = 255)
    private String domain = "";

    @Column(length = 500)
    private String description;

    @Column(nullable = false)
    private Boolean enabled = true;

    /**
     * И-17: оптимистичная блокировка (риск «одновременное редактирование»).
     */
    @Version
    private Integer version;

    // --- аудит ---
    @Column(name = "created_by", length = 128)
    private String createdBy;
    @Column(name = "updated_by", length = 128)
    private String updatedBy;
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
    @Override
    public String auditName() { return username; }
    @PrePersist
    protected void onCreate() {
        createdAt = updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}