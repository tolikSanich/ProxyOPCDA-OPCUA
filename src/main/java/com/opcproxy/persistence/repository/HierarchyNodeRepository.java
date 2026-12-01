package com.opcproxy.persistence.repository;

import com.opcproxy.persistence.entity.HierarchyNode;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Репозиторий иерархии предприятия.
 *
 * <p>{@code @EntityGraph(children)} — не для всех методов: для
 * {@link #findByParentIsNullOrderBySortOrderAsc()} грузим только корни
 * (дети тянутся рекурсивно в сервисе), для {@link #findByIdWithParent(Long)}
 * — только родителя (для построения пути {@code Завод/Установка/...}).
 */
@Repository
public interface HierarchyNodeRepository extends JpaRepository<HierarchyNode, Long> {

    /** Корни (PLANT'ы), отсортированные. */
    List<HierarchyNode> findByParentIsNullOrderBySortOrderAscIdAsc();

    /** Дети узла (для ленивой раскрутки TreeGrid). */
    List<HierarchyNode> findByParentIdOrderBySortOrderAscIdAsc(@Param("parentId") Long parentId);

    /** Все узлы — для построения полного дерева в UI (не для 7000-теговых деревьев). */
    @Query("SELECT n FROM HierarchyNode n ORDER BY n.parent.id NULLS FIRST, n.sortOrder, n.id")
    List<HierarchyNode> findAllOrdered();

    /** Проверка уникальности имени среди siblings. */
    boolean existsByParentIdAndName(Long parentId, String name);

    boolean existsByParentIsNullAndName(String name);

    /** Узел с загруженным родителем — для построения {@code getPath()}. */
    @EntityGraph(attributePaths = {"parent"})
    Optional<HierarchyNode> findWithParentById(Long id);

    /** P0-21: уникальность node среди siblings. */
    @EntityGraph(attributePaths = {"parent", "children"})
    @Query("select (count(h) > 0) from HierarchyNode h where h.parent.id = ?1 and h.node = ?2")
    boolean existsByParentIdAndNode(Long parentId, String node);

    @EntityGraph(attributePaths = {"parent", "children"})
    @Query("select (count(h) > 0) from HierarchyNode h where h.parent is null and h.node = ?1")
    boolean existsByParentIsNullAndNode(String node);
    /**
     * MINI-ТЗ п.1.7: id узла и всех его потомков одним рекурсивным запросом.
     *
     * <p>UNION (без ALL) дедуплицирует строки → цикл в parent_id не зацикливает
     * запрос (PostgreSQL завершает рекурсию, когда новых строк нет).
     * Индекс по parent_id создаётся Hibernate/Flyway для FK; при росте дерева
     * добавить явный CREATE INDEX hierarchy_node_parent_id_idx.
     */
    @Query(value = """
        WITH RECURSIVE subtree AS (
            SELECT id FROM hierarchy_node WHERE id = :rootId
            UNION
            SELECT c.id FROM hierarchy_node c JOIN subtree s ON c.parent_id = s.id
        )
        SELECT id FROM subtree
        """, nativeQuery = true)
    List<Long> findSubtreeIds(@Param("rootId") Long rootId);

}