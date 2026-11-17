package com.opcproxy.tags;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.TagRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AssetStatsServiceTest {

    private TagRepository tagRepository;
    private HierarchyNodeRepository hierarchyRepository;
    private TagRegistry tagRegistry;
    private ApplicationEventPublisher eventPublisher;
    private AssetStatsService statsService;

    @BeforeEach
    void setUp() {
        tagRepository = mock(TagRepository.class);
        hierarchyRepository = mock(HierarchyNodeRepository.class);
        tagRegistry = mock(TagRegistry.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        statsService = new AssetStatsService(tagRepository, hierarchyRepository, tagRegistry, eventPublisher);
    }

    @Test
    void rebuildCache_calculates_stats_correctly() {
        // Arrange: Дерево: Корень (id=1) -> Ребенок (id=2)
        HierarchyNode root = new HierarchyNode();
        root.setId(1L);
        root.setName("Завод");

        HierarchyNode child = new HierarchyNode();
        child.setId(2L);
        child.setName("Установка");
        child.setParent(root);

        when(hierarchyRepository.findAll()).thenReturn(List.of(root, child));

        Tag tag1 = new Tag();
        tag1.setId(10L);
        tag1.setHierarchyNode(child); // Тег привязан к Установке

        Tag tag2 = new Tag();
        tag2.setId(11L);
        tag2.setHierarchyNode(null);  // Без привязки

        when(tagRepository.findAll()).thenReturn(List.of(tag1, tag2));

        // Мокаем текущее состояние тега: Good
        TagValueSnapshot snap = new TagValueSnapshot("T1", Variant.valueOf(1), "Good", Instant.now(), SubscriptionState.CONNECTED, Map.of());
        when(tagRegistry.getSnapshot(10L)).thenReturn(snap);

        // Act
        statsService.rebuildCache();

        // Assert
        NodeStatsDto rootStats = statsService.getStats(1L);
        NodeStatsDto childStats = statsService.getStats(2L);

        assertEquals(1, childStats.totalTags());
        assertEquals(1, childStats.goodTags());
        assertEquals(0, childStats.badTags());

        // Проверяем агрегацию наверх: у завода тоже должен быть 1 тег
        assertEquals(1, rootStats.totalTags());
        assertEquals(1, rootStats.goodTags());

        // Проверяем, что событие опубликовано
        verify(eventPublisher, atLeastOnce()).publishEvent(any(AssetStatsUpdatedEvent.class));
    }

    @Test
    void onTagValueUpdated_updates_delta_and_propagates() {
        // Arrange: Дерево: Корень (id=1) -> Ребенок (id=2)
        HierarchyNode root = new HierarchyNode();
        root.setId(1L);
        HierarchyNode child = new HierarchyNode();
        child.setId(2L);
        child.setParent(root);

        when(hierarchyRepository.findAll()).thenReturn(List.of(root, child));

        Tag tag = new Tag();
        tag.setId(10L);
        tag.setHierarchyNode(child);
        when(tagRepository.findAll()).thenReturn(List.of(tag));

        statsService.rebuildCache(); // Инициализируем кэш

        // Act: Тег стал Bad
        TagValueUpdatedEvent event = new TagValueUpdatedEvent(
                this, 10L, null, "Bad_NotConnected", Instant.now(), null, SubscriptionState.DISCONNECTED, Map.of());

        statsService.onTagValueUpdated(event);

        // Assert
        NodeStatsDto childStats = statsService.getStats(2L);
        assertEquals(1, childStats.totalTags());
        assertEquals(0, childStats.goodTags());
        assertEquals(1, childStats.badTags());

        NodeStatsDto rootStats = statsService.getStats(1L);
        assertEquals(1, rootStats.badTags());
    }

    @Test
    void alarm_attribute_triggers_activeAlarms() {
        // Arrange
        HierarchyNode root = new HierarchyNode();
        root.setId(1L);
        when(hierarchyRepository.findAll()).thenReturn(List.of(root));

        Tag tag = new Tag();
        tag.setId(10L);
        tag.setHierarchyNode(root);
        when(tagRepository.findAll()).thenReturn(List.of(tag));

        statsService.rebuildCache();

        // Act: Приходит событие с атрибутом аларма
        Map<String, Variant> attrs = Map.of("org.openscada.da.level.high.alarm", Variant.TRUE);
        TagValueUpdatedEvent event = new TagValueUpdatedEvent(
                this, 10L, 150.0, "Good", Instant.now(), null, SubscriptionState.CONNECTED, attrs);

        statsService.onTagValueUpdated(event);

        // Assert
        NodeStatsDto stats = statsService.getStats(1L);
        assertEquals(1, stats.activeAlarms());
    }
}