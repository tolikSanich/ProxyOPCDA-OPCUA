package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.audit.Auditable;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Узел иерархии предприятия (Asset Model).
 *
 * <p>Adjacency list ({@code parent_id} self-reference), глубина не ограничена.
 * Тег привязывается к одному узлу через {@link Tag#getHierarchyNode()}.
 * Теги без привязки попадают в {@code Tags/Unassigned/} (OPC UA).
 *
 * <p><b>Жизненный цикл в OPC UA:</b>
 * <ul>
 *   <li>создание/переименование узла → {@code AddressSpaceBuilder.syncAll()}
 *       (AFTER_COMMIT по {@code TagConfigChangedEvent});</li>
 *   <li>удаление узла → {@code ON DELETE SET NULL} для {@code tag.hierarchy_node_id}:
 *       теги остаются, попадают в {@code Unassigned}.</li>
 * </ul>
 *
 * <p>Flyway V6/V7 — отложены (сейчас {@code ddl-auto: update} создаст
 * таблицу {@code hierarchy_node} и колонку {@code tag.hierarchy_node_id}).
 */
@AllArgsConstructor
@NoArgsConstructor
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@Entity
@Table(name = "hierarchy_node")
public class HierarchyNode implements Auditable {

    @Id
    @EqualsAndHashCode.Include
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Родитель. {@code null} = корневой узел (PLANT).
     * EAGER: при загрузке узла сразу подтягивается родитель (нужно для быстрого обхода дерева в памяти).
     */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "parent_id")
    private HierarchyNode parent;

    /**
     * Дочерние узлы. Каскад — только для удобства (основная работа через repo).
     * Внимание: {@code orphanRemoval} не ставим — удаление через сервис с
     * предварительным отвязыванием тегов и переподвешиванием детей.
     */
    @OneToMany(mappedBy = "parent", fetch = FetchType.LAZY)
    private List<HierarchyNode> children = new ArrayList<>();
    /**
     * P0-21: техническое имя узла — используется для генерации MQTT-топиков
     * (mqttTopicOverride = baseTopic + "/" + pathByNode + "/" + tagName).
     * Регулярка: {@code [a-z0-9_\-]+}, уникально в рамках родителя.
     * <p>{@code null} — допустимо: при сохранении сгенерируется из {@link #name}
     * (см. HierarchyService.slugify). DDL — V7 (отложена), сейчас колонка
     * создаётся {@code ddl-auto: update}.
     */
    @Column(name = "node", length = 255)
    private String node;

    @Column(nullable = false, length = 255)
    private String name;

    @Column(length = 1024)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(name = "node_type", nullable = false, length = 16)
    private HierarchyNodeType nodeType = HierarchyNodeType.UNIT;

    /** Сортировка внутри одного уровня (по возрастанию). */
    @Column(name = "sort_order", nullable = false)
    private Integer sortOrder = 0;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (sortOrder == null) sortOrder = 0;
        if (nodeType == null) nodeType = HierarchyNodeType.UNIT;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}