package com.opcproxy.persistence.audit;

import com.opcproxy.persistence.entity.AuditLog;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Выгрузка аудита в Excel (.xlsx) без сторонних зависимостей: OOXML-пакет
 * собирается вручную (ZIP + XML), Apache POI не нужен.
 *
 * <p>Строки берутся из {@link AuditDiff} — по одному ПОЛЮ на строку, а не
 * одна простыня toString на всю сущность. Вложенные объекты раскрыты в
 * точечные пути, поэтому в Excel работает фильтр по конкретному полю.
 *
 * <p>Секреты маскируются на уровне листа (AuditDiff.display), в файл не попадают.
 */
public final class AuditXlsxWriter {

    private AuditXlsxWriter() {}

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    private static final int S_HEADER = 1;
    private static final int S_TEXT = 2;
    private static final int S_NUM = 3;
    private static final int S_CHANGED = 4;
    private static final int S_ADDED = 5;
    private static final int S_REMOVED = 6;
    private static final int S_SAME = 7;
    private static final int S_LABEL = 8;

    private record Cell(String v, int style, boolean num) {}
    private record Sheet(String name, int[] widths, List<List<Cell>> rows) {}

    private static Cell h(String v) { return new Cell(v, S_HEADER, false); }
    private static Cell t(String v) { return new Cell(v, S_TEXT, false); }
    private static Cell n(Number v) { return new Cell(v == null ? "" : String.valueOf(v), S_NUM, v != null); }
    private static Cell st(String v, int style) { return new Cell(v, style, false); }
    private static Cell lbl(String v) { return new Cell(v, S_LABEL, false); }

    private static int styleFor(AuditDiff.Kind k) {
        return switch (k) {
            case CHANGED -> S_CHANGED;
            case ADDED -> S_ADDED;
            case REMOVED -> S_REMOVED;
            case SAME -> S_SAME;
        };
    }

    // ------------------------------------------------------------------
    // Публичные точки входа
    // ------------------------------------------------------------------

    /** Весь отфильтрованный реестр: сводка + построчные изменения полей. */
    public static byte[] registry(List<AuditLog> logs) {
        List<List<Cell>> reg = new ArrayList<>();
        reg.add(List.of(h("ID"), h("Время"), h("Пользователь"), h("Источник"), h("Действие"),
                h("Тип объекта"), h("ID объекта"), h("Имя объекта"), h("Операция"), h("Изменено полей")));
        List<List<Cell>> chg = new ArrayList<>();
        chg.add(List.of(h("Аудит ID"), h("Время"), h("Объект"), h("Поле"), h("Ключ"),
                h("Было"), h("Стало"), h("Статус")));
        for (AuditLog a : logs) {
            List<AuditDiff.Row> diff = AuditDiff.diff(a.getOldValue(), a.getNewValue());
            reg.add(List.of(
                    n(a.getId()),
                    t(a.getTimestamp() != null ? TS.format(a.getTimestamp()) : ""),
                    t(nz(a.getActor())), t(nz(a.getSource())), t(nz(a.getAction())),
                    t(nz(a.getEntityType())), n(a.getEntityId()), t(nz(a.getEntityName())),
                    t(nz(a.getCorrelationId())), n(AuditDiff.changedCount(diff))));
            String obj = nz(a.getEntityType())
                    + (a.getEntityId() != null ? " #" + a.getEntityId() : "")
                    + (blank(a.getEntityName()) ? "" : " · " + a.getEntityName());
            String ts = a.getTimestamp() != null ? TS.format(a.getTimestamp()) : "";
            for (AuditDiff.Row r : diff) {
                if (r.kind() == AuditDiff.Kind.SAME) continue;
                int s = styleFor(r.kind());
                chg.add(List.of(
                        n(a.getId()), t(ts), t(obj),
                        st(AuditDiff.label(r.key()), s),
                        st(r.key(), s),
                        st(AuditDiff.display(r.key(), r.before()), s),
                        st(AuditDiff.display(r.key(), r.after()), s),
                        st(AuditDiff.status(r.kind()), s)));
            }
        }
        return pack(List.of(
                new Sheet("Реестр", new int[]{8, 20, 16, 12, 12, 16, 12, 30, 24, 14}, reg),
                new Sheet("Изменения по полям", new int[]{10, 20, 32, 30, 34, 46, 46, 16}, chg)));
    }

    /** Одна запись: построчные поля + сведения об операции. */
    public static byte[] entity(AuditLog a) {
        List<AuditDiff.Row> diff = AuditDiff.diff(a.getOldValue(), a.getNewValue());
        List<List<Cell>> chg = new ArrayList<>();
        chg.add(List.of(h("Поле"), h("Ключ"), h("Было"), h("Стало"), h("Статус")));
        for (AuditDiff.Row r : diff) {
            int s = styleFor(r.kind());
            chg.add(List.of(
                    st(AuditDiff.label(r.key()), s),
                    st(r.key(), s),
                    st(AuditDiff.display(r.key(), r.before()), s),
                    st(AuditDiff.display(r.key(), r.after()), s),
                    st(AuditDiff.status(r.kind()), s)));
        }
        List<List<Cell>> meta = new ArrayList<>();
        meta.add(List.of(h("Параметр"), h("Значение")));
        meta.add(List.of(lbl("Аудит ID"), n(a.getId())));
        meta.add(List.of(lbl("Время"), t(a.getTimestamp() != null ? TS.format(a.getTimestamp()) : "")));
        meta.add(List.of(lbl("Пользователь"), t(nz(a.getActor()))));
        meta.add(List.of(lbl("Источник"), t(nz(a.getSource()))));
        meta.add(List.of(lbl("Действие"), t(nz(a.getAction()))));
        meta.add(List.of(lbl("Тип объекта"), t(nz(a.getEntityType()))));
        meta.add(List.of(lbl("ID объекта"), n(a.getEntityId())));
        meta.add(List.of(lbl("Имя на момент операции"), t(nz(a.getEntityName()))));
        meta.add(List.of(lbl("Операция (correlation_id)"), t(nz(a.getCorrelationId()))));
        meta.add(List.of(lbl("Детали"), t(nz(a.getDetails()))));
        meta.add(List.of(lbl("Изменено полей"), n(AuditDiff.changedCount(diff))));
        String name = "Сущность " + nz(a.getEntityType())
                + (a.getEntityId() != null ? " #" + a.getEntityId() : "");
        return pack(List.of(
                new Sheet("Изменения", new int[]{32, 34, 48, 48, 16}, chg),
                new Sheet(sheetName(name), new int[]{26, 60}, meta)));
    }

    // ------------------------------------------------------------------
    // Сборка листа
    // ------------------------------------------------------------------

    private static String sheetXml(Sheet sh) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">");
        sb.append("<sheetViews><sheetView workbookViewId=\"0\">")
                .append("<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>")
                .append("</sheetView></sheetViews>");
        sb.append("<sheetFormatPr defaultRowHeight=\"15\"/>");
        sb.append("<cols>");
        for (int i = 0; i < sh.widths().length; i++) {
            sb.append("<col min=\"").append(i + 1).append("\" max=\"").append(i + 1)
                    .append("\" width=\"").append(sh.widths()[i]).append("\" customWidth=\"1\"/>");
        }
        sb.append("</cols><sheetData>");
        int rowNum = 1;
        for (List<Cell> row : sh.rows()) {
            sb.append("<row r=\"").append(rowNum).append("\">");
            int col = 0;
            for (Cell c : row) {
                String ref = colName(col) + rowNum;
                col++;
                if (c.num()) {
                    sb.append("<c r=\"").append(ref).append("\" s=\"").append(c.style())
                            .append("\"><v>").append(c.v()).append("</v></c>");
                } else {
                    sb.append("<c r=\"").append(ref).append("\" s=\"").append(c.style())
                            .append("\" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                            .append(esc(c.v())).append("</t></is></c>");
                }
            }
            sb.append("</row>");
            rowNum++;
        }
        sb.append("</sheetData>");
        if (!sh.rows().isEmpty()) {
            sb.append("<autoFilter ref=\"A1:").append(colName(sh.widths().length - 1))
                    .append(sh.rows().size()).append("\"/>");
        }
        sb.append("</worksheet>");
        return sb.toString();
    }

    private static String colName(int i) {
        StringBuilder s = new StringBuilder();
        i++;
        while (i > 0) {
            int r = (i - 1) % 26;
            s.insert(0, (char) ('A' + r));
            i = (i - 1) / 26;
        }
        return s.toString();
    }

    // ------------------------------------------------------------------
    // OOXML-пакет
    // ------------------------------------------------------------------

    private static byte[] pack(List<Sheet> sheets) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            try (ZipOutputStream zip = new ZipOutputStream(bos)) {
                put(zip, "[Content_Types].xml", contentTypes(sheets.size()));
                put(zip, "_rels/.rels", ROOT_RELS);
                put(zip, "xl/workbook.xml", workbook(sheets));
                put(zip, "xl/_rels/workbook.xml.rels", workbookRels(sheets.size()));
                put(zip, "xl/styles.xml", STYLES);
                for (int i = 0; i < sheets.size(); i++) {
                    put(zip, "xl/worksheets/sheet" + (i + 1) + ".xml", sheetXml(sheets.get(i)));
                }
            }
            return bos.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось собрать Excel: " + e.getMessage(), e);
        }
    }

    private static void put(ZipOutputStream zip, String name, String content) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String contentTypes(int n) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">");
        sb.append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>");
        sb.append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>");
        sb.append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>");
        for (int i = 1; i <= n; i++) {
            sb.append("<Override PartName=\"/xl/worksheets/sheet").append(i)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
        }
        sb.append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>");
        sb.append("</Types>");
        return sb.toString();
    }

    private static String workbook(List<Sheet> sheets) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" ")
                .append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
        for (int i = 0; i < sheets.size(); i++) {
            sb.append("<sheet name=\"").append(esc(sheets.get(i).name())).append("\" sheetId=\"")
                    .append(i + 1).append("\" r:id=\"rId").append(i + 1).append("\"/>");
        }
        sb.append("</sheets></workbook>");
        return sb.toString();
    }

    private static String workbookRels(int n) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        for (int i = 1; i <= n; i++) {
            sb.append("<Relationship Id=\"rId").append(i)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
                    .append(i).append(".xml\"/>");
        }
        sb.append("<Relationship Id=\"rId").append(n + 1)
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>");
        sb.append("</Relationships>");
        return sb.toString();
    }

    private static final String ROOT_RELS =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                    + "</Relationships>";

    private static final String STYLES =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                    + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                    + "<fonts count=\"5\">"
                    + "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>"
                    + "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/></font>"
                    + "<font><sz val=\"11\"/><color rgb=\"FF12263F\"/><name val=\"Calibri\"/></font>"
                    + "<font><sz val=\"11\"/><color rgb=\"FF607D8B\"/><name val=\"Calibri\"/></font>"
                    + "<font><b/><sz val=\"11\"/><color rgb=\"FF0D47A1\"/><name val=\"Calibri\"/></font>"
                    + "</fonts>"
                    + "<fills count=\"6\">"
                    + "<fill><patternFill patternType=\"none\"/></fill>"
                    + "<fill><patternFill patternType=\"gray125\"/></fill>"
                    + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF1565C0\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                    + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFFFF3C4\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                    + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFE6F4EA\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                    + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFFDE7E9\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                    + "</fills>"
                    + "<borders count=\"2\">"
                    + "<border><left/><right/><top/><bottom/><diagonal/></border>"
                    + "<border><left style=\"thin\"><color rgb=\"FFD5DEEA\"/></left><right style=\"thin\"><color rgb=\"FFD5DEEA\"/></right><top style=\"thin\"><color rgb=\"FFD5DEEA\"/></top><bottom style=\"thin\"><color rgb=\"FFD5DEEA\"/></bottom><diagonal/></border>"
                    + "</borders>"
                    + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                    + "<cellXfs count=\"9\">"
                    + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
                    + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"center\" wrapText=\"1\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment horizontal=\"right\" vertical=\"top\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"3\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"4\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"2\" fillId=\"5\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"3\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                    + "<xf numFmtId=\"0\" fontId=\"4\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyBorder=\"1\" applyAlignment=\"1\"><alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                    + "</cellXfs>"
                    + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
                    + "</styleSheet>";

    // ------------------------------------------------------------------
    /**
     * Одна запись: те же пять колонок, что в таблице разбора на экране —
     * ID сущности · Поле · Было · Стало · Дата и время, плюс Статус и Ключ
     * для фильтрации в Excel. Секреты маскируются на уровне AuditDiff.display.
     */
    public static byte[] entity1(AuditLog a) {
        List<AuditDiff.Row> diff = AuditDiff.diff(a.getOldValue(), a.getNewValue());
        String entId = nz(a.getEntityType())
                + (a.getEntityId() != null ? " #" + a.getEntityId() : "");
        String ts = a.getTimestamp() != null ? TS.format(a.getTimestamp()) : "";

        List<List<Cell>> chg = new ArrayList<>();
        chg.add(List.of(h("ID сущности"), h("Поле"), h("Было"), h("Стало"),
                h("Дата и время"), h("Статус"), h("Ключ")));
        for (AuditDiff.Row r : diff) {
            int s = styleFor(r.kind());
            chg.add(List.of(
                    st(entId, s),
                    st(AuditDiff.label(r.key()), s),
                    st(AuditDiff.display(r.key(), r.before()), s),
                    st(AuditDiff.display(r.key(), r.after()), s),
                    st(ts, s),
                    st(AuditDiff.status(r.kind()), s),
                    st(r.key(), s)));
        }

        List<List<Cell>> meta = new ArrayList<>();
        meta.add(List.of(h("Параметр"), h("Значение")));
        meta.add(List.of(lbl("Аудит ID"), n(a.getId())));
        meta.add(List.of(lbl("Время"), t(ts)));
        meta.add(List.of(lbl("Пользователь"), t(nz(a.getActor()))));
        meta.add(List.of(lbl("Источник"), t(nz(a.getSource()))));
        meta.add(List.of(lbl("Действие"), t(nz(a.getAction()))));
        meta.add(List.of(lbl("Тип объекта"), t(nz(a.getEntityType()))));
        meta.add(List.of(lbl("ID объекта"), n(a.getEntityId())));
        meta.add(List.of(lbl("Имя на момент операции"), t(nz(a.getEntityName()))));
        meta.add(List.of(lbl("Операция (correlation_id)"), t(nz(a.getCorrelationId()))));
        meta.add(List.of(lbl("Детали"), t(nz(a.getDetails()))));
        meta.add(List.of(lbl("Изменено полей"), n(AuditDiff.changedCount(diff))));
        String name = "Сущность " + nz(a.getEntityType())
                + (a.getEntityId() != null ? " #" + a.getEntityId() : "");
        return pack(List.of(
                new Sheet("Изменения", new int[]{16, 32, 46, 46, 20, 16, 34}, chg),
                new Sheet(sheetName(name), new int[]{26, 60}, meta)));
    }
    private static String sheetName(String raw) {
        String s = raw.replaceAll("[\\[\\]:*?/\\\\]", " ").trim();
        if (s.isEmpty()) s = "Сущность";
        return s.length() > 31 ? s.substring(0, 31) : s;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&apos;");
                default -> {
                    if (c == '\t' || c == '\n' || c == '\r' || c >= 0x20) b.append(c);
                }
            }
        }
        return b.toString();
    }
}