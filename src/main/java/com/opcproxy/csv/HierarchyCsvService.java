package com.opcproxy.csv;

import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.ui.services.HierarchyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class HierarchyCsvService {

    private final HierarchyNodeRepository repository;
    private final HierarchyService hierarchyService;

    private static final String[] HEADERS = {
            "name", "node", "nodeType", "parentName", "sortOrder", "description"
    };

    private CSVFormat format(boolean print) {
        var b = CSVFormat.DEFAULT.builder()
                .setDelimiter(';')
                .setHeader(HEADERS)
                .setCommentMarker('#')
                .setTrim(true);
        return (print ? b.setSkipHeaderRecord(false) : b.setSkipHeaderRecord(true)).build();
    }

    public byte[] exportAll() throws IOException {
        List<HierarchyNode> allNodes = repository.findAll();
        // Сортируем так, чтобы родители были раньше детей (для читаемости)
        allNodes.sort(Comparator.comparing(n -> n.getParent() == null ? "" : n.getParent().getName()));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}); // BOM

        try (var printer = new CSVPrinter(new OutputStreamWriter(out, StandardCharsets.UTF_8), format(true))) {
            printer.printComment("OPC DA-UA Proxy - Hierarchy Export v1");
            for (HierarchyNode n : allNodes) {
                printer.printRecord(
                        n.getName(),
                        n.getNode() != null ? n.getNode() : "",
                        n.getNodeType() != null ? n.getNodeType().name() : "",
                        n.getParent() != null ? n.getParent().getName() : "",
                        n.getSortOrder() != null ? n.getSortOrder() : 0,
                        n.getDescription() != null ? n.getDescription() : ""
                );
            }
        }
        return out.toByteArray();
    }

    public record ImportRow(int line, String name, String error) {}
    public record ImportReport(int total, int created, int updated, List<ImportRow> errors) {
        public boolean hasErrors() { return !errors.isEmpty(); }
    }

    @Transactional
    public ImportReport importCsv(InputStream csv) throws IOException {
        List<ImportRow> errors = new ArrayList<>();
        int created = 0, updated = 0, line = 1;
        int total = 0;

        // Кэш существующих узлов для быстрого поиска по имени (имя уникально в рамках родителя)
        List<HierarchyNode> existingNodes = repository.findAll();

        String text = new String(csv.readAllBytes(), StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1); // Remove BOM

        for (CSVRecord rec : format(false).parse(new StringReader(text))) {
            line++;
            total++;
            String name = rec.get("name").trim();
            if (name.isBlank()) {
                errors.add(new ImportRow(line, "", "Поле 'name' обязательно"));
                continue;
            }

            String nodeRaw = rec.get("node").trim();
            String typeRaw = rec.get("nodeType").trim();
            String parentName = rec.get("parentName").trim();
            String sortOrderRaw = rec.get("sortOrder").trim();
            String desc = rec.get("description").trim();

            try {
                HierarchyNodeType type = typeRaw.isEmpty() ? HierarchyNodeType.UNIT : HierarchyNodeType.valueOf(typeRaw.toUpperCase());

                // Валидация node
                String node = nodeRaw.isEmpty() ? HierarchyService.slugify(name) : nodeRaw;
                if (!node.matches("[a-z0-9_\\-]+")) {
                    throw new IllegalArgumentException("Техническое имя (node) должно быть [a-z0-9_-], получено: " + node);
                }

                Integer sortOrder = sortOrderRaw.isEmpty() ? 0 : Integer.parseInt(sortOrderRaw);

                // Поиск родителя
                var ref = new Object() {
                    HierarchyNode parent = null;
                };
                if (!parentName.isEmpty()) {
                    ref.parent = existingNodes.stream()
                            .filter(n -> n.getParent() != null && n.getParent().getName().equalsIgnoreCase(parentName) && n.getName().equalsIgnoreCase(name))
                            .findFirst()
                            .map(HierarchyNode::getParent)
                            .orElse(null);

                    // Fallback: ищем просто по имени (если корневой или уникальный)
                    if (ref.parent == null) {
                        ref.parent = existingNodes.stream()
                                .filter(n -> n.getName().equalsIgnoreCase(parentName))
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException("Родительский узел не найден: " + parentName));
                    }
                }

                // Поиск существующего узла
                HierarchyNode existing = existingNodes.stream()
                        .filter(n -> n.getName().equalsIgnoreCase(name)
                                && (n.getParent() == null && ref.parent == null || n.getParent() != null && ref.parent != null && n.getParent().getId().equals(ref.parent.getId())))
                        .findFirst()
                        .orElse(null);

                if (existing != null) {
                    existing.setNode(node);
                    existing.setNodeType(type);
                    existing.setSortOrder(sortOrder);
                    existing.setDescription(desc.isEmpty() ? null : desc);
                    existing.setParent(ref.parent);
                    hierarchyService.save(existing);
                    updated++;
                } else {
                    HierarchyNode newNode = new HierarchyNode();
                    newNode.setName(name);
                    newNode.setNode(node);
                    newNode.setNodeType(type);
                    newNode.setSortOrder(sortOrder);
                    newNode.setDescription(desc.isEmpty() ? null : desc);
                    newNode.setParent(ref.parent);
                    hierarchyService.save(newNode);
                    existingNodes.add(newNode); // Добавляем в кэш для следующих итераций
                    created++;
                }

            } catch (Exception e) {
                errors.add(new ImportRow(line, name, e.getMessage()));
            }
        }

        return new ImportReport(total, created, updated, errors);
    }
}