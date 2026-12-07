package com.opcproxy.opcda.aropc;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Парсер конфигурационного XML сервера arOPC (arOpcConfig.xml).
 *
 * Извлекает: определения DA-серверов, корневые группы-владельцы, устройства
 * type="opcdaserver" с деревом групп и тегами.
 * Пропускается с записью в issues: device type="_sysinfo" (у шлюза свои
 * ServerStatus/<connId>), type="opcuaserver" (шлюз читает только DA),
 * systemtags, opcua/channels/mqttbrokers/opcuaservers.
 */
public final class ArOpcConfigParser {

    private ArOpcConfigParser() {
    }

    /** Основной вход: поток; кодировка берётся из BOM/XML-декларации. */
    public static ArOpcConfig parse(InputStream in) throws IOException {
        return parse(new InputSource(in));
    }

    /** Вариант с принудительной кодировкой (файл в cp1251 без XML-декларации). */
    public static ArOpcConfig parse(Reader reader) throws IOException {
        return parse(new InputSource(reader));
    }

    private static ArOpcConfig parse(InputSource source) throws IOException {
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setNamespaceAware(false);
            DocumentBuilder builder = f.newDocumentBuilder();
            doc = builder.parse(source);
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("JDK XML-парсер не поддерживает безопасный режим", e);
        } catch (SAXException e) {
            throw new IllegalArgumentException("Файл не является корректным XML: " + e.getMessage(), e);
        }

        Element root = doc.getDocumentElement();
        if (root == null || !"root".equals(root.getTagName())) {
            throw new IllegalArgumentException("Ожидался корневой элемент <root>, найдено: "
                    + (root == null ? "<пусто>" : root.getTagName()));
        }

        List<ArOpcConfig.Issue> issues = new ArrayList<>();

        // ---------- <opcdaservers> ----------
        Map<String, ArOpcConfig.DaServerDef> daDefs = new HashMap<>();
        List<ArOpcConfig.DaServerDef> daServers = new ArrayList<>();
        for (Element container : childElements(root, "opcdaservers")) {
            for (Element s : childElements(container, "server")) {
                String name = attr(s, "name");
                if (name == null) {
                    issues.add(warn("opcdaservers/server", "запись без name — пропущена"));
                    continue;
                }
                ArOpcConfig.DaServerDef def = new ArOpcConfig.DaServerDef(
                        name, attr(s, "host"), attr(s, "progid"), attr(s, "delim"),
                        flag(s, "synconly", false));
                if (daDefs.putIfAbsent(name, def) == null) {
                    daServers.add(def);
                } else {
                    issues.add(warn("opcdaservers/server[" + name + "]",
                            "дубликат определения — использовано первое"));
                }
            }
        }

        // ---------- <groups> (корневые группы-владельцы) ----------
        List<ArOpcConfig.TopGroup> topGroups = new ArrayList<>();
        Set<String> seenTopGroups = new HashSet<>();
        for (Element container : childElements(root, "groups")) {
            for (Element g : childElements(container, "group")) {
                String name = attr(g, "name");
                if (name == null) {
                    issues.add(warn("groups/group", "запись без name — пропущена"));
                    continue;
                }
                if (seenTopGroups.add(name)) {
                    topGroups.add(new ArOpcConfig.TopGroup(name, attr(g, "parent")));
                }
            }
        }

        // ---------- <devices> ----------
        List<ArOpcConfig.Device> devices = new ArrayList<>();
        Set<String> seenDeviceKeys = new HashSet<>();
        for (Element container : childElements(root, "devices")) {
            for (Element d : childElements(container, "device")) {
                String type = attr(d, "type");
                String name = attr(d, "name");

                if ("_sysinfo".equals(type)) {
                    issues.add(skip("devices/device[_sysinfo]",
                            "системное устройство arOPC — пропущено (у шлюза свои ServerStatus/<connId>)"));
                    continue;
                }
                if (!"opcdaserver".equals(type)) {
                    issues.add(skip("devices/device[" + name + "][type=" + type + "]",
                            "тип устройства не поддерживается: шлюз читает источники только по OPC DA — пропущено"));
                    continue;
                }
                if (name == null) {
                    issues.add(warn("devices/device", "opcdaserver без name — пропущен"));
                    continue;
                }

                devices.add(parseDevice(d, name, daDefs, issues, seenDeviceKeys));
            }
        }

        return new ArOpcConfig(daServers, topGroups, devices, issues);
    }

    private static ArOpcConfig.Device parseDevice(Element d, String name,
                                                  Map<String, ArOpcConfig.DaServerDef> daDefs,
                                                  List<ArOpcConfig.Issue> issues,
                                                  Set<String> seenDeviceKeys) {
        String owner = attr(d, "owner");
        String opcName = attr(d, "opcname");

        // резолв ссылки на сервер: opcdaservers/@name, иначе opcname = ProgID напрямую
        String host = null;
        String progId = null;
        String delim = null;
        boolean syncOnly = false;
        if (opcName != null) {
            ArOpcConfig.DaServerDef def = daDefs.get(opcName);
            if (def != null) {
                host = def.host();
                progId = def.progId();
                delim = def.delim();
                syncOnly = def.syncOnly();
            } else {
                progId = opcName;
                issues.add(warn("devices/device[" + name + "]",
                        "opcname='" + opcName + "' отсутствует в opcdaservers — ProgID взят из opcname, host не определён"));
            }
        } else {
            issues.add(warn("devices/device[" + name + "]", "нет атрибута opcname — ProgID/host неизвестны"));
        }

        String devKey = (owner == null ? "" : owner) + "|" + name;
        if (!seenDeviceKeys.add(devKey)) {
            issues.add(warn("devices/device[" + name + "]",
                    "дубликат пары owner+name '" + devKey + "' — при импорте имени подключения потребуется суффикс"));
        }

        // ---------- группы устройства ----------
        record RawGroup(String name, String parentRaw, boolean active) { }
        List<RawGroup> rawGroups = new ArrayList<>();
        for (Element gs : childElements(d, "groups")) {
            for (Element g : childElements(gs, "group")) {
                String gn = attr(g, "name");
                if (gn == null) {
                    issues.add(warn("devices/device[" + name + "]/groups", "группа без name — пропущена"));
                    continue;
                }
                rawGroups.add(new RawGroup(gn, attr(g, "parent"), flag(g, "active", true)));
            }
        }

        // путь группы = parentPath + '.' + name; parent задаётся полным путём либо именем корневой группы
        List<ArOpcConfig.GroupDef> groups = new ArrayList<>();
        Set<String> resolvedPaths = new LinkedHashSet<>();
        Map<String, List<String>> pathsByName = new HashMap<>();
        for (RawGroup rg : rawGroups) {
            pathsByName.computeIfAbsent(rg.name(), k -> new ArrayList<>())
                    .add(rg.parentRaw() == null ? rg.name() : rg.parentRaw() + "." + rg.name());
        }
        for (RawGroup rg : rawGroups) {
            String path;
            String parentPath = null;
            if (rg.parentRaw() == null) {
                path = rg.name();
            } else if (resolvedPaths.contains(rg.parentRaw())) {
                parentPath = rg.parentRaw();
                path = parentPath + "." + rg.name();
            } else {
                // запасной случай: родитель задан одиночным именем корневой группы
                List<String> guesses = pathsByName.get(rg.parentRaw());
                if (guesses != null && guesses.size() == 1 && guesses.get(0).equals(rg.parentRaw())) {
                    parentPath = rg.parentRaw();
                    path = parentPath + "." + rg.name();
                } else {
                    issues.add(warn("devices/device[" + name + "]/groups",
                            "группа '" + rg.name() + "': родитель '" + rg.parentRaw()
                                    + "' не найден — группа пропущена"));
                    continue;
                }
            }
            if (!resolvedPaths.add(path)) {
                issues.add(warn("devices/device[" + name + "]/groups",
                        "дубликат группы '" + path + "' — повтор проигнорирован"));
                continue;
            }
            groups.add(new ArOpcConfig.GroupDef(path, parentPath, rg.active()));
        }

        // ---------- теги устройства ----------
        List<ArOpcConfig.TagDef> tags = new ArrayList<>();
        for (Element ts : childElements(d, "tags")) {
            for (Element t : childElements(ts, "tag")) {
                String tn = attr(t, "name");
                if (tn == null) {
                    issues.add(warn("devices/device[" + name + "]/tags", "тег без name — пропущен"));
                    continue;
                }
                String itemId = attr(t, "itemid");
                if (itemId == null) {
                    // у OPC UA-тегов arOPC вместо itemid идентификатор ident/namespace — для DA-клиента нечитаемо
                    issues.add(skip("devices/device[" + name + "]/tags",
                            "тег '" + tn + "' без itemid — пропущен"));
                    continue;
                }
                String group = attr(t, "group");
                if (group != null && !resolvedPaths.contains(group)) {
                    issues.add(warn("devices/device[" + name + "]/tags",
                            "тег '" + tn + "': группа '" + group
                                    + "' не объявлена в groups — узел иерархии создан не будет"));
                }
                int vtCode = attrInt(t, "type", -1);
                String vtName = vtName(vtCode);
                if (vtName == null) {
                    issues.add(warn("devices/device[" + name + "]/tags",
                            "тег '" + tn + "': неизвестный код типа " + vtCode
                                    + " — тип оставлен неопределённым (STRING намеренно не подставляется, D-01)"));
                }
                tags.add(new ArOpcConfig.TagDef(
                        tn,
                        vtName,
                        group,
                        normalizeText(t, "desc"),
                        attrInt(t, "period", 1000),
                        attrInt(t, "access", 1) == 0,
                        itemId));
            }
        }

        return new ArOpcConfig.Device(
                name,
                normalizeText(d, "description"),
                flag(d, "enable", true),
                owner,
                opcName,
                attrInt(d, "updaterate", 1000),
                delim,
                syncOnly,
                host,
                progId,
                groups,
                tags);
    }

    /** Каноническое имя типа по коду OLE VARIANT (значения атрибута type у тегов arOPC). */
    private static String vtName(int code) {
        return switch (code) {
            case 2 -> "VT_I2";
            case 3 -> "VT_I4";
            case 4 -> "VT_R4";
            case 5 -> "VT_R8";
            case 6 -> "VT_CY";
            case 7 -> "VT_DATE";
            case 8 -> "VT_BSTR";
            case 11 -> "VT_BOOL";
            case 17 -> "VT_UI1";
            case 18 -> "VT_UI2";
            case 19 -> "VT_UI4";
            case 20 -> "VT_I8";
            case 21 -> "VT_UI8";
            default -> null;
        };
    }

    private static List<Element> childElements(Element parent, String tagName) {
        List<Element> out = new ArrayList<>();
        NodeList nl = parent.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element el && tagName.equals(el.getTagName())) {
                out.add(el);
            }
        }
        return out;
    }

    private static String attr(Element e, String name) {
        String v = e.getAttribute(name);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static int attrInt(Element e, String name, int def) {
        String v = e.getAttribute(name);
        if (v == null || v.isBlank()) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    /** arOPC-флаги: "-1"/"1" = true, "0" = false, отсутствует = def. */
    private static boolean flag(Element e, String name, boolean def) {
        String v = e.getAttribute(name);
        if (v == null || v.isBlank()) {
            return def;
        }
        if ("-1".equals(v) || "1".equals(v)) {
            return true;
        }
        if ("0".equals(v)) {
            return false;
        }
        return def;
    }

    /** Разворачивание &#xA;/&quot;, схлопывание переносов и двойных пробелов, обрезка краёв. */
    private static String normalizeText(Element e, String attributeName) {
        String raw = e.getAttribute(attributeName);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.replace('\r', ' ').replace('\n', ' ')
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    private static ArOpcConfig.Issue warn(String source, String message) {
        return new ArOpcConfig.Issue(ArOpcConfig.Issue.Severity.WARN, source, message);
    }

    private static ArOpcConfig.Issue skip(String source, String message) {
        return new ArOpcConfig.Issue(ArOpcConfig.Issue.Severity.SKIP, source, message);
    }
}