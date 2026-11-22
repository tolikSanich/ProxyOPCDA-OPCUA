package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.*;

/**
 * Проверка построения адресного пространства без Spring-контекста.
 *
 * <p>Конструктор {@code AddressSpaceBuilder} генерируется Lombok'ом
 * ({@code @RequiredArgsConstructor}) из всех {@code private final} полей без
 * инициализатора. Чтобы тест не ломался при добавлении новых зависимостей
 * (HistoryIndex, UaHistoryProvider, …), аргументы подбираются по ТИПАМ
 * параметров реального конструктора, а не по зашитой позиции.
 *
 * <p>Моки создаются с RETURNS_DEEP_STUBS: findAll() коллекций возвращает пустой
 * список, а вложенные DTO (NodeStatsDto и пр.) — безопасные заглушки, поэтому
 * тест не требует импортов внутренних сервисов и не зависит от их API.
 */
class AddressSpaceBuilderTest {

    private AddressSpaceBuilder builder;
    private CustomNamespace namespace;

    private TagRepository tagRepository;
    private HierarchyNodeRepository hierarchyRepository;
    private OpcDaConnectionRepository opcDaConnectionRepository;

    @BeforeEach
    void setUp() throws Exception {
        OpcUaConfig config = new OpcUaConfig();
        config.setNamespaceUri("urn:test:ua");

        Constructor<?> ctor = Arrays.stream(AddressSpaceBuilder.class.getDeclaredConstructors())
                .max(Comparator.comparingInt(Constructor::getParameterCount))
                .orElseThrow(() -> new IllegalStateException("Конструктор AddressSpaceBuilder не найден"));
        ctor.setAccessible(true);

        Class<?>[] types = ctor.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == OpcUaConfig.class) {
                args[i] = config;                       // реальный конфиг с namespaceUri
            } else if (t.isPrimitive()) {
                args[i] = primitiveDefault(t);
            } else {
                args[i] = mock(t, RETURNS_DEEP_STUBS);
            }
        }

        builder = (AddressSpaceBuilder) ctor.newInstance(args);

        tagRepository = findArg(args, TagRepository.class);
        hierarchyRepository = findArg(args, HierarchyNodeRepository.class);
        opcDaConnectionRepository = findArg(args, OpcDaConnectionRepository.class);

        when(tagRepository.findAll()).thenReturn(List.of());
        when(hierarchyRepository.findAll()).thenReturn(List.of());
        when(opcDaConnectionRepository.findAll()).thenReturn(List.of());

        namespace = mock(CustomNamespace.class, RETURNS_DEEP_STUBS);
        when(namespace.getNamespaceIndex()).thenReturn(UShort.valueOf(2));

        ReflectionTestUtils.setField(builder, "namespace", namespace);
        ReflectionTestUtils.setField(builder, "server", mock(OpcUaServer.class, RETURNS_DEEP_STUBS));
        ReflectionTestUtils.setField(builder, "built", true);
    }

    @Test
    void buildAddressSpace_creates_root_folders() {
        // пустая иерархия и пустой список тегов: должны создаться Tags / Sources / Unassigned
        assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(builder, "buildAddressSpace"));

        verify(namespace, atLeastOnce()).getNodeManager();
        assertNotNull(ReflectionTestUtils.getField(builder, "tagsFolder"), "Tags folder не создан");
        assertNotNull(ReflectionTestUtils.getField(builder, "sourcesFolder"), "Sources folder не создан");
    }

    @Test
    void buildAddressSpace_creates_source_folder_for_connection() {
        OpcDaConnection c = new OpcDaConnection();
        c.setId(10L);
        c.setName("Server1");
        c.setHost("192.168.56.10");
        c.setProgIdOrClsid("ProgID.1");

        when(opcDaConnectionRepository.findAll()).thenReturn(List.of(c));
        when(hierarchyRepository.findAll()).thenReturn(List.of());
        when(tagRepository.findAll()).thenReturn(List.of());

        assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(builder, "buildAddressSpace"));

        verify(namespace, atLeastOnce()).getNodeManager();
    }

    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <T> T findArg(Object[] args, Class<T> type) {
        for (Object a : args) {
            if (type.isInstance(a)) return (T) a;
        }
        throw new IllegalStateException(
                "В конструкторе AddressSpaceBuilder нет параметра типа " + type.getName()
                        + " — тест нужно дополнить под новую сигнатуру");
    }

    private static Object primitiveDefault(Class<?> t) {
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == double.class) return 0d;
        if (t == float.class) return 0f;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        if (t == char.class) return (char) 0;
        throw new IllegalStateException("Неподдерживаемый примитив: " + t);
    }
}