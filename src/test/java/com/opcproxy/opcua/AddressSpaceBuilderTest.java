package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.AssetStatsService;
import com.opcproxy.tags.NodeStatsDto;
import com.opcproxy.tags.TagRegistry;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class AddressSpaceBuilderTest {

    private TagRepository tagRepository;
    private HierarchyNodeRepository hierarchyRepository;
    private AssetStatsService assetStatsService;
    private AddressSpaceBuilder builder;
    private CustomNamespace namespace;
    private OpcDaConnectionRepository opcDaConnectionRepository; // <-- ДОБАВИТЬ

    @BeforeEach
    void setUp() {
        tagRepository = mock(TagRepository.class);
        hierarchyRepository = mock(HierarchyNodeRepository.class);
        TagRegistry tagRegistry = mock(TagRegistry.class);
        OpcUaConfig config = new OpcUaConfig();
        config.setNamespaceUri("urn:test:ua");
        SamplingIntervalResolver samplingResolver = mock(SamplingIntervalResolver.class);
        ServerStatusOpcUaService serverStatusService = mock(ServerStatusOpcUaService.class);
        AlarmConditionService alarmConditionService = mock(AlarmConditionService.class);
        OpcUaServer opcUaServer = mock(OpcUaServer.class);

        opcDaConnectionRepository = mock(OpcDaConnectionRepository.class);
        when(opcDaConnectionRepository.findAll()).thenReturn(List.of());

        assetStatsService = mock(AssetStatsService.class);
        when(assetStatsService.getStats(anyLong())).thenReturn(NodeStatsDto.EMPTY);

        // Передаем все 9 аргументов в правильном порядке!
        builder = new AddressSpaceBuilder(
                alarmConditionService,
                opcDaConnectionRepository, // <-- ДОБАВИТЬ (второй аргумент)
                tagRegistry,
                tagRepository,
                hierarchyRepository,
                config,
                samplingResolver,
                serverStatusService,
                assetStatsService
        );

        namespace = mock(CustomNamespace.class, RETURNS_DEEP_STUBS);
        when(namespace.getNamespaceIndex()).thenReturn(UShort.valueOf(2));
        ReflectionTestUtils.setField(builder, "namespace", namespace);
        ReflectionTestUtils.setField(builder, "server", opcUaServer);
        ReflectionTestUtils.setField(builder, "built", true);
    }

    @Test
    void buildAddressSpace_creates_hierarchy_folders() {
        // Arrange: создаем простое дерево из двух узлов
        HierarchyNode root = new HierarchyNode();
        root.setId(1L);
        root.setName("Завод 1");

        HierarchyNode child = new HierarchyNode();
        child.setId(2L);
        child.setName("Установка А");
        child.setParent(root);

        when(hierarchyRepository.findAll()).thenReturn(List.of(root, child));

        Tag unassignedTag = new Tag();
        unassignedTag.setId(100L);
        unassignedTag.setName("UnassignedTag");
        when(tagRepository.findAll()).thenReturn(List.of(unassignedTag));

        // Act & Assert: вызываем приватный метод через рефлексию
        assertDoesNotThrow(() -> {
            ReflectionTestUtils.invokeMethod(builder, "buildAddressSpace");
        });

        // Проверяем, что метод пытался добавить узлы в NodeManager
        verify(namespace, atLeastOnce()).getNodeManager();
    }
    @Test
    void buildAddressSpace_creates_sources_folders() {
        // Arrange: создаем фейковое подключение
        OpcDaConnection c = new OpcDaConnection();
        c.setId(10L);
        c.setName("Server1");
        c.setHost("192.168.56.10");
        c.setProgIdOrClsid("ProgID.1");

        // Говорим моку вернуть это подключение
        when(opcDaConnectionRepository.findAll()).thenReturn(List.of(c));
        when(hierarchyRepository.findAll()).thenReturn(List.of());
        when(tagRepository.findAll()).thenReturn(List.of());

        // Act
        assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(builder, "buildAddressSpace"));

        // Assert: проверяем, что узлы добавлялись в менеджер
        verify(namespace, atLeastOnce()).getNodeManager();
    }
}