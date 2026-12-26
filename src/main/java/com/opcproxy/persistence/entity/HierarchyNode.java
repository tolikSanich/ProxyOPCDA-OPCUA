package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.audit.Auditable;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.ToString;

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
 * <p>ФИКС StackOverflowError: parent и children исключены из toString —
 * двунаправленная связь (parent ↔ children) давала бесконечную рекурсию
 * parent.toString → children.toString → child.parent.toString → …
 * при аудите переименования узла (AuditInterceptor.safeToString(parent)).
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
     * EAGER: при загрузке узла сразу подтягивается родитель.
     * Исключён из toString: разрывает рекурсию parent ↔ children.
     */
    @ToString.Exclude
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "parent_id")
    private HierarchyNode parent;

    /**
     * Дочерние узлы. orphanRemoval не ставим — удаление через сервис.
     * Исключён из toString: разрывает рекурсию parent ↔ children.
     */
    @ToString.Exclude
    @OneToMany(mappedBy = "parent", fetch = FetchType.LAZY)
    private List<HierarchyNode> children = new ArrayList<>();

    /**
     * Техническое имя узла — для генерации MQTT-топиков.
     * {@code null} допустимо: сгенерируется из name (HierarchyService.slugify).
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