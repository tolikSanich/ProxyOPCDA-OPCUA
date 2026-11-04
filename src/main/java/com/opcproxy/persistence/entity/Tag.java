package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.audit.Auditable;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.persistence.enums.SourceType;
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
@Table(name = "tag")
public class Tag implements Auditable {

    @Id
    @EqualsAndHashCode.Include
    // ТЗ 5.1 ФТ-DB-01 + S-10: SEQUENCE + пул 50 включает JDBC-батчинг INSERT
    // (IDENTITY батчинг отключал). V4: sequence tag_seq INCREMENT BY 50.
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "tag_seq_gen")
    @SequenceGenerator(name = "tag_seq_gen", sequenceName = "tag_seq", allocationSize = 50)
    private Long id;

    @Column(nullable = false, unique = true)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false)
    private SourceType sourceType;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "connection_id")
    private OpcDaConnection connection;

    @Column(name = "source_item_id", length = 512)
    private String sourceItemId;

    @Column(columnDefinition = "TEXT")
    private String expression;

    @Enumerated(EnumType.STRING)
    @Column(name = "data_type", nullable = false)
    private DataType dataType;

    @Enumerated(EnumType.STRING)
    @Column(name = "read_mode", nullable = false)
    private ReadMode readMode = ReadMode.ASYNC;

    @Column(name = "refresh_period_ms", nullable = false)
    private Integer refreshPeriodMs = 1000;

    @Column(name = "ua_sampling_interval_ms")
    private Integer uaSamplingIntervalMs;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "interval_profile_id")
    private IntervalProfile intervalProfile;

    @Column(name = "publish_mqtt", nullable = false)
    private Boolean publishMqtt = false;

    @Column(name = "mqtt_deadband")
    private Float mqttDeadband;

    @Column(name = "mqtt_topic_override")
    private String mqttTopicOverride;

    @Column(name = "use_default_value", nullable = false)
    private Boolean useDefaultValue = false;

    @Column(name = "default_value", columnDefinition = "TEXT")
    private String defaultValue;  // "0", "3.14", "N/A" — парсится под DataType при применении

    @Enumerated(EnumType.STRING)
    @Column(name = "default_quality_mode", nullable = false, length = 32)
    private DefaultQualityMode defaultQualityMode = DefaultQualityMode.KEEP_ORIGINAL;

    @Column(name = "calc_variables", columnDefinition = "TEXT")
    private String calcVariables;  // JSON: {"A":"#Tank1","B":"100.5","C":"#Tank2_Temp"}
    @Column(name = "description", length = 1024)   // V3: путь узла при автоимпорте
    private String description;

    @Column(nullable = false)
    private Boolean enabled = true;

    @Version
    private Integer version;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist protected void onCreate() { createdAt = updatedAt = LocalDateTime.now(); }
    @PreUpdate protected void onUpdate() { updatedAt = LocalDateTime.now(); }

}