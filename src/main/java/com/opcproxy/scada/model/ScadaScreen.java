package com.opcproxy.scada.model;

import com.opcproxy.persistence.audit.Auditable;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Мнемосхема. Auditable ⇒ CREATE/UPDATE/DELETE попадают в audit_log;
 * auditName() = title, поэтому журнал переживает переименование экрана (AU-02).
 * equals/hashCode только по id — как у Tag/UserOpc.
 */
@AllArgsConstructor
@NoArgsConstructor
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@Entity
@Table(name = "scada_screen")
public class ScadaScreen implements Auditable {

    @Id
    @EqualsAndHashCode.Include
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String code;

    @Column(nullable = false, length = 128)
    private String title;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder = 0;

    @Column(nullable = false)
    private int width = 1920;

    @Column(nullable = false)
    private int height = 1080;

    @Column(name = "background_color", nullable = false, length = 32)
    private String backgroundColor = "#C0C0C0";

    @Column(name = "background_image", length = 255)
    private String backgroundImage;

    /** V10: трансформация подложки; фигуры сдвигаются вместе с ней. */
    @Column(name = "background_x", nullable = false)
    private double backgroundX = 0;

    @Column(name = "background_y", nullable = false)
    private double backgroundY = 0;

    @Column(name = "background_scale", nullable = false)
    private double backgroundScale = 1;

    @Column(name = "background_locked", nullable = false)
    private boolean backgroundLocked = true;

    @Column(name = "shapes_json", nullable = false, columnDefinition = "TEXT")
    private String shapesJson = "[]";

    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Override
    public String auditName() {
        return title;
    }

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (shapesJson == null || shapesJson.isBlank()) shapesJson = "[]";
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}