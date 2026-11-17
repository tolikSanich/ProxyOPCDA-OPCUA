package com.opcproxy.persistence.entity;

import com.opcproxy.persistence.enums.HierarchyNodeType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HierarchyNodeTest {

    @Test
    void default_node_type_is_unit_and_sort_zero() {
        HierarchyNode n = new HierarchyNode();
        n.setName("U1");
        n.onCreate();       // симулируем @PrePersist
        assertEquals(HierarchyNodeType.UNIT, n.getNodeType());
        assertEquals(0, n.getSortOrder());
        assertNotNull(n.getCreatedAt());
        assertNotNull(n.getUpdatedAt());
    }

    @Test
    void parent_child_relation() {
        HierarchyNode plant = new HierarchyNode();
        plant.setName("Plant 1");
        plant.setNodeType(HierarchyNodeType.PLANT);

        HierarchyNode unit = new HierarchyNode();
        unit.setName("Unit A");
        unit.setNodeType(HierarchyNodeType.UNIT);
        unit.setParent(plant);

        assertNull(plant.getParent());
        assertEquals(plant, unit.getParent());
        assertEquals(HierarchyNodeType.PLANT, plant.getNodeType());
        assertEquals(HierarchyNodeType.UNIT, unit.getNodeType());
    }

    @Test
    void category_node_type() {
        HierarchyNode category = new HierarchyNode();
        category.setName("Пожар");
        category.setNodeType(HierarchyNodeType.CATEGORY);
        assertEquals(HierarchyNodeType.CATEGORY, category.getNodeType());
    }

    @Test
    void equals_by_id_only() {
        HierarchyNode a = new HierarchyNode();
        a.setId(1L);
        a.setName("A");
        HierarchyNode b = new HierarchyNode();
        b.setId(1L);
        b.setName("B");
        // @EqualsAndHashCode(onlyExplicitlyIncluded=true) → только id
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }
}