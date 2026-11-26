package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.audit.Auditable;
import com.opcproxy.persistence.enums.ReadMode;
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
@Table(name = "opc_da_connection")
public class OpcDaConnection implements Auditable {

    @Id
    @EqualsAndHashCode.Include
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String name;

    @Column(nullable = false)
    private String host;

    @Column(name = "prog_id_or_clsid", nullable = false)
    private String progIdOrClsid;

    /**
     * @deprecated Этап 9: креды перенесены в {@code user_opc} +
     * {@code opc_da_connection_user_opc}. Для сохранённых подключений всегда NULL.
     * Поле оставлено только как переносчик plaintext/ENC при тесте
     * несохранённого подключения (entity без id, ConnectionTestService).
     * Удалить вместе с колонкой после перевода теста на явные креды.
     */
    @jakarta.persistence.Transient
    private String username;

    /**
     * Этап 9: колонка удалена из БД (V3). См. {@link #username}.
     * Хранение пароля в строке подключения физически невозможно.
     */
    @jakarta.persistence.Transient
    private String passwordEncrypted;

    // ДОБАВЛЕНО: Явное указание колонки с дефолтным значением
    @Column(name = "domain", nullable = false, columnDefinition = "VARCHAR(255) DEFAULT ''")
    private String domain = "";

    /**
     * @deprecated Этап 9: см. {@link #username}. Значение из БД больше не участвует
     * в подключении — резолвер отвергает legacy для entity с id.
     */

    @Enumerated(EnumType.STRING)
    @Column(name = "default_read_mode", nullable = false)
    private ReadMode defaultReadMode = ReadMode.ASYNC;

    @Column(name = "default_refresh_period_ms", nullable = false)
    private Integer defaultRefreshPeriodMs = 1000;

    @Column(name = "reconnect_interval_ms", nullable = false)
    private Integer reconnectIntervalMs = 5000;

    @Column(nullable = false)
    private Boolean enabled = true;

    private String description;
    // ---- DeltaV / AIM.OPC support ----

    /**
     * Отключить NTLM session security (sign/seal).
     * <p>Для DeltaV/Honeywell — типичная причина NPE
     * {@code JIRemActivation.getDualStringArrayForOxid() is null}.
     * <p>{@code null} = не задано (используется дефолт Utgard = {@code true}).
     * <p>Требует патча {@code Server.java}: {@code setUseSessionSecurity(boolean)}.
     */
    @Column(name = "disable_session_security")
    private Boolean disableSessionSecurity = false;

    /**
     * Отключить Async20 — сразу использовать SyncAccess.
     * <p>Для серверов, где {@code 0x800706BA} на Async20 стабильно (Kepware,
     * InSAT и др.) — экономит время коннекта.
     * <p>{@code null} = не задано (используется дефолт — сначала Async20).
     */
    @Column(name = "disable_async20")
    private Boolean disableAsync20 = false;

    /**
     * Q1: продолжать имитацию тегов этого сервера, когда OPC DA недоступен.
     * true  — симулятор кормит теги даже при обрыве (данные передаются в UA/MQTT);
     * false — при обрыве симулированные теги гаснут в Bad_NotConnected.
     * columnDefinition с DEFAULT — для ddl-auto:update на существующей таблице.
     */
    @Column(name = "simulate_when_offline", nullable = false,
            columnDefinition = "BOOLEAN NOT NULL DEFAULT FALSE")
    private Boolean simulateWhenOffline = false;


    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}