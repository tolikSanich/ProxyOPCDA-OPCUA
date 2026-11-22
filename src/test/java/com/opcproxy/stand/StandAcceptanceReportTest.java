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
 * Генерирует артефакт приёмки (ТЗ §9: «критерий → факт → артефакт»):
 * target/stand-report.md — инвентарь стенда и кандидаты для проверок
 * historian (H-1/H-2), MQTT, симуляции, default value, CALC.
 */
class StandAcceptanceReportTest {

    private static final Set<String> NUMERIC =
            Set.of("INT16", "UINT16", "INT32", "UINT32", "BYTE", "SBYTE", "FLOAT", "DOUBLE");

    @Test
    @DisplayName("Отчёт по данным стенда сформирован")
    void generate_report() throws Exception {
        List<Csv> tagFiles = StandData.loadTagFiles();
        Csv servers = StandData.load(StandData.SERVERS).orElse(null);
        assumeTrue(servers != null || !tagFiles.isEmpty(),
                "Нет данных стенда в " + StandData.DIR.toAbsolutePath());

        List<Row> all = new ArrayList<>();
        for (Csv c : tagFiles) all.addAll(c.rows());

        Map<String, Integer> byType = new TreeMap<>();
        Map<String, Integer> bySource = new TreeMap<>();
        List<String> historyCandidates = new ArrayList<>();
        List<String> mqttCandidates = new ArrayList<>();
        List<String> simCandidates = new ArrayList<>();
        List<String> defaultCandidates = new ArrayList<>();
        List<String> calcRows = new ArrayList<>();
        List<String> booleanRows = new ArrayList<>();

        for (Row r : all) {
            String dt = r.s("dataType").toUpperCase(Locale.ROOT);
            String st = r.s("sourceType").toUpperCase(Locale.ROOT);
            byType.merge(dt, 1, Integer::sum);
            bySource.merge(st, 1, Integer::sum);

            boolean enabled = !Boolean.FALSE.equals(r.bool("enabled"));
            Integer refresh = r.i("refreshPeriodMs");

            if ("DA".equals(st) && NUMERIC.contains(dt) && enabled) {
                historyCandidates.add(r.s("tagName") + " (" + dt + ", refresh="
                        + (refresh == null ? "default" : refresh) + " ms)");
            }
            if (Boolean.TRUE.equals(r.bool("publishMqtt"))) {
                mqttCandidates.add(r.s("tagName") + " → "
                        + (r.has("mqttTopicOverride") && !r.s("mqttTopicOverride").isEmpty()
                        ? r.s("mqttTopicOverride") : "<baseTopic>/…")
                        + ", deadband=" + (r.s("mqttDeadband").isEmpty() ? "—" : r.s("mqttDeadband")));
            }
            if (Boolean.TRUE.equals(r.bool("simulated"))) {
                simCandidates.add(r.s("tagName") + " " + r.s("simulationConfig"));
            }
            if (Boolean.TRUE.equals(r.bool("useDefaultValue"))) {
                defaultCandidates.add(r.s("tagName") + " = " + r.s("defaultValue")
                        + " [" + r.s("defaultQualityMode") + "]");
            }
            if ("CALC".equals(st)) {
                calcRows.add(r.s("tagName") + " = " + r.s("expression"));
            }
            if ("BOOLEAN".equals(dt)) booleanRows.add(r.s("tagName") + " (" + st + ")");
        }

        StringBuilder md = new StringBuilder();
        md.append("# Отчёт по данным стенда\n\n");
        md.append("Файлы: `servers.csv`")
                .append(servers == null ? " (отсутствует)" : " (" + servers.rows().size() + " подключений)")
                .append(", tags-файлов: ").append(tagFiles.size())
                .append(", тегов: ").append(all.size()).append("\n\n");

        md.append("## Подключения\n\n");
        if (servers != null) {
            md.append("| Имя | Host | ProgID/CLSID | ReadMode | Refresh | Reconnect | Enabled |\n");
            md.append("|---|---|---|---|---|---|---|\n");
            for (Row r : servers.rows()) {
                md.append("| ").append(r.s("connectionName"))
                        .append(" | ").append(r.s("host"))
                        .append(" | `").append(r.s("progIdOrClsid")).append("`")
                        .append(" | ").append(r.s("defaultReadMode"))
                        .append(" | ").append(r.s("defaultRefreshPeriodMs"))
                        .append(" | ").append(r.s("reconnectIntervalMs"))
                        .append(" | ").append(r.s("enabled")).append(" |\n");
            }
        }

        md.append("\n## Теги по типу данных\n\n");
        byType.forEach((k, v) -> md.append("- ").append(k).append(": ").append(v).append('\n'));
        md.append("\n## Теги по источнику\n\n");
        bySource.forEach((k, v) -> md.append("- ").append(k).append(": ").append(v).append('\n'));

        section(md, "Кандидаты для historian / HistoryRead (H-1, H-2)", historyCandidates);
        section(md, "Кандидаты для MQTT-публикации", mqttCandidates);
        section(md, "Кандидаты для симуляции", simCandidates);
        section(md, "Кандидаты для default value (T-38)", defaultCandidates);
        section(md, "BOOLEAN-теги (проверка RANDOM/CONSTANT + probability)", booleanRows);
        section(md, "CALC-формулы (проверка ссылок и агрегатов)", calcRows);

        md.append("\n## Файлы\n\n");
        for (Csv c : tagFiles) {
            md.append("- `").append(c.fileName()).append("`: ").append(c.rows().size())
                    .append(" записей, разделитель `").append(c.delimiter() == '\t' ? "TAB" : c.delimiter())
                    .append("`, колонок ").append(c.header().size()).append('\n');
        }

        Path out = Path.of("target", "stand-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);

        assertTrue(Files.size(out) > 0, "Отчёт пуст: " + out.toAbsolutePath());
    }

    private static void section(StringBuilder md, String title, List<String> items) {
        md.append("\n## ").append(title).append(" (").append(items.size()).append(")\n\n");
        if (items.isEmpty()) {
            md.append("_нет подходящих тегов на стенде_\n");
            return;
        }
        for (String s : items) md.append("- ").append(s).append('\n');
    }
}