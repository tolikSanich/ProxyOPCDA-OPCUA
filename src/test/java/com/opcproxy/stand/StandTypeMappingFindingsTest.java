package com.opcproxy.stand;

import com.opcproxy.stand.StandData.Csv;
import com.opcproxy.stand.StandData.Row;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Проверка соответствия dataType стенда типу ItemID по суффиксу симулятора.
 *
 * <p>Не «валит» сборку: несоответствия — это находки к автоимпорту
 * (mapVariantType / probe), а не нарушение контракта CSV. Результат —
 * артефакт target/stand-type-findings.md.
 *
 * <p>Специальные item'ы симулятора (Read Error.*, Write Only.*, Write Error.*)
 * исключены: они намеренно отдают ошибку/не читаются.
 */
class StandTypeMappingFindingsTest {

    /** Пустое множество = категория REVIEW (массив/валюта/неизвестный шаблон). */
    static Set<String> expected(String itemId) {
        String s = itemId == null ? "" : itemId.toLowerCase(Locale.ROOT);
        if (s.contains("arrayof") || s.endsWith(".qualities") || s.endsWith(".money")) return Set.of();
        if (s.endsWith(".boolean") || s.equals("booleanvalue")) return Set.of("BOOLEAN");
        if (s.endsWith(".string") || s.equals("stringvalue")) return Set.of("STRING");
        if (s.endsWith(".time") || s.equals("timevalue")) return Set.of("DATETIME");
        if (s.endsWith(".real4") || s.equals("floatvalue")) return Set.of("FLOAT", "DOUBLE");
        if (s.endsWith(".real8") || s.equals("doublevalue")) return Set.of("DOUBLE");
        if (s.endsWith(".int1")) return Set.of("SBYTE", "INT16");
        if (s.endsWith(".int2")) return Set.of("INT16");
        if (s.endsWith(".int4") || s.equals("integervalue")) return Set.of("INT32");
        if (s.endsWith(".int8") || s.equals("int64value")) return Set.of("DOUBLE"); // 64-бит в DataType нет
        if (s.endsWith(".uint1") || s.equals("bytevalue")) return Set.of("BYTE", "UINT16", "INT16");
        if (s.endsWith(".uint2") || s.equals("wordvalue")) return Set.of("UINT16", "INT32");
        if (s.endsWith(".uint4") || s.equals("longwordvalue")) return Set.of("UINT32", "DOUBLE");
        if (s.endsWith(".uint8")) return Set.of("DOUBLE");
        return Set.of();
    }

    static boolean special(String itemId) {
        String s = itemId == null ? "" : itemId.toLowerCase(Locale.ROOT);
        return s.startsWith("read error.") || s.startsWith("write only.") || s.startsWith("write error.");
    }

    @Test
    @DisplayName("Отчёт по типам автоимпорта сформирован")
    void report_type_findings() throws Exception {
        List<Csv> files = StandData.loadTagFiles();
        assumeTrue(!files.isEmpty(), "Нет tags-*.csv в " + StandData.DIR.toAbsolutePath());

        List<String> mismatch = new ArrayList<>();
        List<String> review = new ArrayList<>();
        List<String> spaced = new ArrayList<>();
        int checked = 0;
        int skipped = 0;

        for (Csv c : files) {
            for (Row r : c.rows()) {
                if (!"DA".equalsIgnoreCase(r.s("sourceType"))) continue;
                String itemId = r.s("sourceItemId");
                String actual = r.s("dataType").toUpperCase(Locale.ROOT);
                String name = r.s("tagName");

                if (name.contains(" ")) spaced.add(name + "  ← " + itemId);

                if (special(itemId)) {
                    skipped++;
                    continue;
                }
                Set<String> exp = expected(itemId);
                if (exp.isEmpty()) {
                    review.add("| " + name + " | `" + itemId + "` | " + actual
                            + " | массив / VT_CY / неизвестный шаблон |");
                    continue;
                }
                checked++;
                if (!exp.contains(actual)) {
                    mismatch.add("| " + name + " | `" + itemId + "` | **" + actual
                            + "** | " + String.join(" / ", new TreeSet<>(exp)) + " |");
                }
            }
        }

        StringBuilder md = new StringBuilder();
        md.append("# Находки: типы автоимпорта (стенд)\n\n");
        md.append("Проверено по шаблону: ").append(checked)
                .append(", исключено (Read Error/Write Only/Write Error): ").append(skipped)
                .append(", на ревью: ").append(review.size())
                .append(", несоответствий: ").append(mismatch.size()).append("\n\n");

        md.append("## Несоответствия типа (к исправлению в автоимпорте)\n\n");
        if (mismatch.isEmpty()) {
            md.append("_нет_\n");
        } else {
            md.append("| Тег | ItemID | Факт | Ожидалось |\n|---|---|---|---|\n");
            mismatch.forEach(s -> md.append(s).append('\n'));
        }

        md.append("\n## На ревью (массивы / валюта / прочее)\n\n");
        if (review.isEmpty()) {
            md.append("_нет_\n");
        } else {
            md.append("| Тег | ItemID | Факт | Причина |\n|---|---|---|---|\n");
            review.forEach(s -> md.append(s).append('\n'));
        }

        md.append("\n## Имена с пробелами (нельзя ссылаться из CALC как #Name)\n\n");
        if (spaced.isEmpty()) {
            md.append("_нет_\n");
        } else {
            spaced.forEach(s -> md.append("- ").append(s).append('\n'));
        }

        Path out = Path.of("target", "stand-type-findings.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);

        System.out.println("[stand] типов проверено=" + checked
                + ", несоответствий=" + mismatch.size()
                + ", на ревью=" + review.size()
                + " → " + out.toAbsolutePath());

        assertTrue(Files.size(out) > 0, "Отчёт пуст");
    }
}