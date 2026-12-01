package com.opcproxy.ui.services;

import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class HierarchyService {
    private static final Pattern NODE_PATTERN =
            java.util.regex.Pattern.compile("[a-z0-9_\\-]+");
    private final HierarchyNodeRepository nodeRepo;
    private final TagRepository tagRepo;
    private final ApplicationEventPublisher eventPublisher;  // ← ДОБАВИТЬ

    public static String slugify(String name) {
        if (name == null) return "";
        return name.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
    }

    public String pathByNode(HierarchyNode node) {
        if (node == null) return "";
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        HierarchyNode cur = node;
        while (cur != null) {
            String n = cur.getNode();
            if (n == null || n.isBlank()) n = slugify(cur.getName());
            stack.push(n);
            cur = cur.getParent();
        }
        return String.join("/", stack);
    }

    public List<HierarchyNodeDto> findAllDtos() {
        List<HierarchyNode> all = nodeRepo.findAll();
        Map<Long, String> pathCache = new HashMap<>();
        List<HierarchyNodeDto> dtos = new ArrayList<>();
        for (HierarchyNode n : all) {
            String path = buildPath(n, pathCache);
            String pathByNode = pathByNode(n);
            dtos.add(HierarchyNodeDto.of(n, path, pathByNode));
        }
        dtos.sort(Comparator.comparing(HierarchyNodeDto::path));
        return dtos;
    }

    private String buildPath(HierarchyNode node, Map<Long, String> cache) {
        if (node == null) return "";
        if (cache.containsKey(node.getId())) return cache.get(node.getId());
        String path;
        if (node.getParent() == null) {
            path = node.getName();
        } else {
            path = buildPath(node.getParent(), cache) + " / " + node.getName();
        }
        cache.put(node.getId(), path);
        return path;
    }

    public Optional<HierarchyNode> findById(Long id) {
        return nodeRepo.findById(id);
    }

    @Transactional
    public HierarchyNode save(HierarchyNode node) {
        if (node.getNode() == null || node.getNode().isBlank()) {
            node.setNode(slugify(node.getName()));
        }
        if (!NODE_PATTERN.matcher(node.getNode()).matches()) {
            throw new IllegalArgumentException(
                    "Техническое имя (node) должно соответствовать [a-z0-9_-]+: '"
                            + node.getNode() + "'");
        }
        if (node.getParent() == null) {
            if (node.getId() == null && nodeRepo.existsByParentIsNullAndName(node.getName())) {
                throw new IllegalArgumentException("Корневой узел с таким именем уже существует");
            }
        } else {
            if (node.getId() == null
                    && nodeRepo.existsByParentIdAndName(node.getParent().getId(), node.getName())) {
                throw new IllegalArgumentException("Узел с таким именем уже существует в этой папке");
            }
        }
        Long parentId = node.getParent() != null ? node.getParent().getId() : null;
        for (HierarchyNode other : nodeRepo.findAll()) {
            if (node.getId() != null && node.getId().equals(other.getId())) continue;
            Long otherParent = other.getParent() != null ? other.getParent().getId() : null;
            if (java.util.Objects.equals(parentId, otherParent)
                    && node.getNode().equals(other.getNode())) {
                throw new IllegalArgumentException(
                        "Техническое имя (node) уже используется среди siblings: '"
                                + node.getNode() + "'");
            }
        }
        HierarchyNode saved = nodeRepo.save(node);
        // ПУБЛИКАЦИЯ СОБЫТИЯ: AddressSpaceBuilder пересоберёт папки (syncHierarchyFolders)
        eventPublisher.publishEvent(new TagConfigChangedEvent(null, null));
        return saved;
    }

    @Transactional
    public void delete(Long id) {
        HierarchyNode node = nodeRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Узел не найден"));
        if (!node.getChildren().isEmpty()) {
            throw new IllegalStateException("Нельзя удалить узел, у него есть дочерние элементы");
        }
        List<Tag> tags = tagRepo.findAll().stream()
                .filter(t -> t.getHierarchyNode() != null && t.getHierarchyNode().getId().equals(id))
                .toList();
        if (!tags.isEmpty()) {
            throw new IllegalStateException("Нельзя удалить узел, к нему привязано тегов: " + tags.size());
        }
        nodeRepo.delete(node);
        eventPublisher.publishEvent(new TagConfigChangedEvent(null, null));
    }

    /**
     * MINI-ТЗ «По структуре завода»: удаление узла НЕ удаляет теги —
     * они отвязываются (hierarchy_node_id = NULL → «Непривязанные»).
     *
     * <p>Отказ, если у узла есть дочерние объекты: сначала удаляют вложенные.
     * Существующий {@link #delete(Long)} (блокирует при привязанных тегах)
     * не меняется — им пользуется экран «Иерархия».
     *
     * @return число отвязанных тегов
     */
    @Transactional
    public int deleteUnbindingTags(Long id) {
        HierarchyNode node = nodeRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Узел не найден: " + id));
        if (node.getChildren() != null && !node.getChildren().isEmpty()) {
            throw new IllegalStateException(
                    "Нельзя удалить объект с дочерними объектами — сначала удалите вложенные");
        }
        List<Tag> bound = tagRepo.findAll().stream()
                .filter(t -> t.getHierarchyNode() != null
                        && id.equals(t.getHierarchyNode().getId()))
                .toList();
        for (Tag t : bound) {
            t.setHierarchyNode(null);
        }
        if (!bound.isEmpty()) {
            tagRepo.saveAll(bound);
        }
        nodeRepo.delete(node);
        // Одно агрегированное событие: реестр, AddressSpace и статистика
        // пересоберутся после коммита (AFTER_COMMIT).
        eventPublisher.publishEvent(new TagConfigChangedEvent(null, null));
        return bound.size();
    }
}