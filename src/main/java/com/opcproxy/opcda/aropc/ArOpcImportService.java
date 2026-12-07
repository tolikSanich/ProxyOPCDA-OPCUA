package com.opcproxy.opcda.aropc;

import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Импорт конфигурации arOPC в шлюз — ПЛОСКИЙ список тегов.
 *
 * <p>Контракт:
 * <ul>
 *   <li>иерархия не создаётся: все теги попадают в «Непривязанные (unsigned)»,
 *       разноску по объектам пользователь выполняет вручную;</li>
 *   <li>имя тега = {@code <имя сервера>.<itemid>}; суффикс {@code _1/_2} —
 *       только повторам внутри файла, повторный импорт идемпотентен;</li>
 *   <li>тип — по справочнику arOPC (2/3/4/5/7/8/11/18/19/20);</li>
 *   <li>частичный импорт: {@code apply(..., Set<String> servers)} переносит
 *       только выбранные серверы и их теги; {@code null}/пусто = все;</li>
 *   <li>при обновлении существующего тега меняются только тип, ItemID и
 *       подключение: описание, привязка и включённость — ручные.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ArOpcImportService {

    private static final int BATCH = 200;
    private static final int DESCRIPTION_MAX = 1024;

    private final OpcDaConnectionRepository connectionRepository;
    private final TagRepository tagRepository;
    private final ApplicationEventPublisher eventPublisher;

    /** Строка предпросмотра. server — владелец строки (для фильтра по серверам). */
    public record Row(String kind, String server, String name, String detail, String action) {}

    /** Сервер из конфигурации: имя, хост, ProgID и число тегов. */
    public record ServerInfo(String name, String host, String progId, int tags) {}

    /** Итог dry-run. */
    public record Preview(List<Row> rows, List<String> warnings,
                          int connections, int tags, List<ServerInfo> servers) {}

    /** Итог применения. */
    public record Result(int connectionsCreated, int tagsCreated, int tagsUpdated,
                         int skipped, List<String> warnings) {}

    // ==================================================================
    // Предпросмотр — без записи в БД
    // ==================================================================
    public Preview preview(InputStream xml) throws Exception {
        Plan plan = buildPlan(parse(xml));
        return new Preview(plan.rows, plan.warnings,
                plan.connections.size(), plan.tags.size(), plan.servers);
    }

    // ==================================================================
    // Применение
    // ==================================================================
    public Result apply(InputStream xml, boolean updateExisting) throws Exception {
        return apply(xml, updateExisting, null);
    }

    /**
     * @param servers выбранные серверы; {@code null} или пустое множество — все.
     */
    @Transactional
    public Result apply(InputStream xml, boolean updateExisting, Set<String> servers) throws Exception {
        Plan plan = buildPlan(parse(xml));
        Set<String> sel = (servers == null || servers.isEmpty()) ? null : new HashSet<>(servers);

        Map<String, OpcDaConnection> connByName = new HashMap<>();
        connectionRepository.findAll().forEach(c -> connByName.put(c.getName(), c));
        int connCreated = 0;
        for (OpcDaConnection c : plan.connections) {
            if (sel != null && !sel.contains(c.getName())) {
                continue;
            }
            if (!connByName.containsKey(c.getName())) {
                OpcDaConnection saved = connectionRepository.save(c);
                connByName.put(saved.getName(), saved);
                connCreated++;
            }
        }

        Map<String, Tag> tagByName = new HashMap<>();
        tagRepository.findAll().forEach(t -> tagByName.put(t.getName(), t));

        int created = 0;
        int updated = 0;
        int skipped = 0;
        List<Tag> batch = new ArrayList<>();

        for (Tag tag : plan.tags) {
            String connName = plan.tagConnection.get(tag.getName());
            if (sel != null && !sel.contains(connName)) {
                continue;   // сервер не выбран — не считаем «пропущенным»
            }
            OpcDaConnection conn = connByName.get(connName);
            if (conn == null) {
                skipped++;
                continue;
            }
            Tag existing = tagByName.get(tag.getName());
            if (existing != null) {
                if (!updateExisting) {
                    skipped++;
                    continue;
                }
                existing.setDataType(tag.getDataType());
                existing.setSourceItemId(tag.getSourceItemId());
                existing.setConnection(conn);
                batch.add(existing);
                updated++;
            } else {
                tag.setConnection(conn);
                tag.setHierarchyNode(null);   // плоский импорт → «Непривязанные»
                batch.add(tag);
                tagByName.put(tag.getName(), tag);
                created++;
            }
            if (batch.size() >= BATCH) {
                tagRepository.saveAll(batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            tagRepository.saveAll(batch);
        }

        eventPublisher.publishEvent(new TagConfigChangedEvent(null, null));
        log.info("arOPC импорт: серверов выбрано={}, подключений +{}, тегов +{}, обновлено {}, пропущено {}",
                sel == null ? "все" : sel.size(), connCreated, created, updated, skipped);
        return new Result(connCreated, created, updated, skipped, plan.warnings);
    }

    // ==================================================================
    // План импорта
    // ==================================================================
    private static final class Plan {
        final List<OpcDaConnection> connections = new ArrayList<>();
        final List<Tag> tags = new ArrayList<>();
        final Map<String, String> tagConnection = new LinkedHashMap<>();
        final Map<String, Integer> tagCountByServer = new LinkedHashMap<>();
        final List<ServerInfo> servers = new ArrayList<>();
        final List<Row> rows = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
    }

    private Plan buildPlan(Element root) {
        Plan plan = new Plan();

        Element devices = child(root, "devices");
        List<Element> deviceList = devices == null ? List.of() : children(devices, "device");

        Map<String, Element> deviceByServer = new LinkedHashMap<>();
        for (Element d : deviceList) {
            if ("opcdaserver".equals(attr(d, "type")) && !attr(d, "opcname").isBlank()) {
                deviceByServer.putIfAbsent(attr(d, "opcname"), d);
            }
        }

        // 1. Подключения
        Map<String, String> serverNames = new LinkedHashMap<>();
        Element das = child(root, "opcdaservers");
        if (das != null) {
            for (Element s : children(das, "server")) {
                String name = attr(s, "name");
                if (name.isBlank()) {
                    continue;
                }
                Element d = deviceByServer.get(name);
                OpcDaConnection c = new OpcDaConnection();
                c.setName(name);
                c.setHost(attr(s, "host"));
                c.setProgIdOrClsid(attr(s, "progid"));
                c.setEnabled(d == null || boolOr(d, "enable", true));
                c.setDescription("Импорт из arOPC");
                plan.connections.add(c);
                serverNames.put(name, name);
                plan.rows.add(new Row("Подключение", name, name,
                        attr(s, "host") + " · " + attr(s, "progid"), "создать/оставить"));
                if (bool(s, "synconly")) {
                    plan.warnings.add("Сервер '" + name + "': synconly — в шлюзе режим "
                            + "выбирается автоматически (Async20 → SyncAccess)");
                }
            }
        }

        // 2. Теги — плоско, без иерархии
        Map<String, Integer> occurrences = new HashMap<>();
        for (Element d : deviceList) {
            String type = attr(d, "type");
            String devName = attr(d, "name");
            if (!"opcdaserver".equals(type)) {
                if ("_sysinfo".equals(type)) {
                    plan.warnings.add("Устройство _sysinfo: служебные теги не переносятся "
                            + "(аналог — ServerStatus и _status)");
                } else {
                    plan.warnings.add("Устройство '" + devName + "' (" + type
                            + ") не перенесено: поддерживается только opcdaserver");
                }
                continue;
            }
            String server = attr(d, "opcname");
            if (!serverNames.containsKey(server)) {
                plan.warnings.add("Устройство '" + devName + "': сервер '" + server
                        + "' отсутствует в <opcdaservers> — теги пропущены");
                continue;
            }
            boolean enabled = boolOr(d, "enable", true);
            Element tags = child(d, "tags");
            if (tags == null) {
                continue;
            }
            for (Element t : children(tags, "tag")) {
                String itemId = attrOr(t, "itemid", attr(t, "ident"));
                String rawName = attr(t, "name");
                String tail = itemId.isBlank() ? rawName : itemId;
                if (tail.isBlank()) {
                    plan.warnings.add("Устройство '" + devName + "': тег без name/itemid пропущен");
                    continue;
                }
                String base = server + "." + tail;
                int idx = occurrences.merge(base, 1, Integer::sum) - 1;
                String name = idx == 0 ? base : base + "_" + idx;

                int arType = intAttr(t, "type", 0);
                DataType dt = mapType(arType);

                Tag tag = new Tag();
                tag.setName(name);
                tag.setSourceType(SourceType.DA);
                tag.setSourceItemId(itemId.isBlank() ? rawName : itemId);
                tag.setDataType(dt);
                tag.setEnabled(enabled);
                tag.setPublishMqtt(false);
                tag.setDescription(description(t, devName));

                plan.tags.add(tag);
                plan.tagConnection.put(name, server);
                plan.tagCountByServer.merge(server, 1, Integer::sum);
                plan.rows.add(new Row("Тег", server, name,
                        dt + " · " + attr(t, "group"), "создать/обновить"));

                warnType(plan, name, arType);
                if (intAttr(t, "access", 0) == 2) {
                    plan.warnings.add("Тег '" + name + "': только запись (access=2) — "
                            + "шлюз читает, значение будет Bad");
                }
                if (bool(t, "scale") || bool(t, "bounds") || bool(t, "inverse")) {
                    plan.warnings.add("Тег '" + name + "': scale/bounds/inverse не перенесены — "
                            + "настройте обработку в карточке тега");
                }
            }
        }

        // 3. Сводка по серверам — для выбора частичного импорта
        for (OpcDaConnection c : plan.connections) {
            plan.servers.add(new ServerInfo(c.getName(), c.getHost(), c.getProgIdOrClsid(),
                    plan.tagCountByServer.getOrDefault(c.getName(), 0)));
        }

        // 4. Что не переносится — явные предупреждения
        Element uas = child(root, "opcuaservers");
        if (uas != null) {
            for (Element s : children(uas, "server")) {
                plan.warnings.add("UA-сервер '" + attr(s, "name") + "' не перенесён: "
                        + "шлюз работает DA→UA");
            }
        }
        Element opcua = child(root, "opcua");
        Element own = opcua == null ? null : child(opcua, "server");
        if (own != null) {
            plan.warnings.add("UA-эндпоинт arOPC: port=" + attr(own, "port")
                    + ", root=" + attr(own, "root") + " — перенесите в Settings → OPC UA");
            Element accounts = child(own, "accounts");
            if (accounts != null) {
                for (Element a : children(accounts, "account")) {
                    plan.warnings.add("Учётная запись UA '" + attr(a, "login")
                            + "': пароль arOPC зашифрован своим ключом — задайте вручную");
                }
            }
        }
        return plan;
    }

    private static String description(Element t, String device) {
        StringBuilder sb = new StringBuilder();
        String desc = attr(t, "desc");
        if (!desc.isBlank()) {
            sb.append(desc).append(" · ");
        }
        sb.append("arOPC: ").append(device);
        String group = attr(t, "group");
        if (!group.isBlank()) {
            sb.append('/').append(group);
        }
        sb.append(", период ").append(intAttr(t, "period", 1000)).append(" мс");
        return sb.length() > DESCRIPTION_MAX ? sb.substring(0, DESCRIPTION_MAX) : sb.toString();
    }

    /** Справочник типов arOPC; значения вне справочника расширяем с предупреждением. */
    private static DataType mapType(int t) {
        return switch (t) {
            case 2 -> DataType.INT16;      // SmallInt
            case 3 -> DataType.INT32;      // Integer
            case 4 -> DataType.FLOAT;      // Float
            case 5 -> DataType.DOUBLE;     // Double
            case 7 -> DataType.DATETIME;   // DateTime
            case 8 -> DataType.STRING;     // String
            case 11 -> DataType.BOOLEAN;   // Bool
            case 18 -> DataType.UINT16;    // Word
            case 19 -> DataType.UINT32;    // DWord
            case 20 -> DataType.DOUBLE;    // Int64: 64-битного типа в enum нет (D-02)
            case 16 -> DataType.SBYTE;
            case 17 -> DataType.BYTE;
            case 6, 21 -> DataType.DOUBLE;
            default -> DataType.STRING;
        };
    }

    private static void warnType(Plan plan, String name, int t) {
        switch (t) {
            case 20 -> plan.warnings.add("Тег '" + name + "': Int64 → DOUBLE "
                    + "(64-битного типа в шлюзе нет, D-02)");
            case 6 -> plan.warnings.add("Тег '" + name + "': Money (6) → DOUBLE");
            case 21 -> plan.warnings.add("Тег '" + name + "': UInt8 (21) → DOUBLE");
            case 0 -> plan.warnings.add("Тег '" + name + "': тип не задан (0) → STRING");
            default -> {
                if (t >= 8192) {
                    plan.warnings.add("Тег '" + name + "': массив (" + t + ") → STRING");
                } else if (t != 2 && t != 3 && t != 4 && t != 5 && t != 7
                        && t != 8 && t != 11 && t != 16 && t != 17 && t != 18 && t != 19) {
                    plan.warnings.add("Тег '" + name + "': неизвестный тип " + t + " → STRING");
                }
            }
        }
    }

    // ==================================================================
    // Разбор XML
    // ==================================================================
    private static Element parse(InputStream xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        DocumentBuilder b = f.newDocumentBuilder();
        Document doc = b.parse(new InputSource(xml));
        Element root = doc.getDocumentElement();
        if (root == null || !"root".equals(root.getTagName())) {
            throw new IllegalArgumentException("Ожидался корневой элемент <root> конфигурации arOPC");
        }
        return root;
    }

    private static Element child(Element parent, String tag) {
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element e && tag.equals(e.getTagName())) {
                return e;
            }
        }
        return null;
    }

    private static List<Element> children(Element parent, String tag) {
        List<Element> out = new ArrayList<>();
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element e && tag.equals(e.getTagName())) {
                out.add(e);
            }
        }
        return out;
    }

    private static String attr(Element e, String name) {
        String v = e.getAttribute(name);
        return v == null ? "" : v.trim();
    }

    private static String attrOr(Element e, String name, String def) {
        String v = attr(e, name);
        return v.isEmpty() ? (def == null ? "" : def) : v;
    }

    private static boolean bool(Element e, String name) {
        return boolOr(e, name, false);
    }

    /** arOPC: -1 = true, 0 = false. */
    private static boolean boolOr(Element e, String name, boolean def) {
        String v = attr(e, name);
        if (v.isEmpty()) {
            return def;
        }
        return "-1".equals(v) || "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static int intAttr(Element e, String name, int def) {
        try {
            String v = attr(e, name);
            return v.isEmpty() ? def : Integer.parseInt(v);
        } catch (NumberFormatException ex) {
            return def;
        }
    }
}