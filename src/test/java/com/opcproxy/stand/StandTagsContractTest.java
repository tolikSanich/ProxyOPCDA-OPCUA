package com.opcproxy.stand;

import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.simulation.SimulationConfig;
import com.opcproxy.simulation.SimulationMode;
import com.opcproxy.stand.StandData.Csv;
import com.opcproxy.stand.StandData.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Приёмка tags-*.csv стенда: контракт колонок и все семантические правила,
 * которые шлюз применяет при импорте/редактировании (в т.ч. deadband по типу,
 * default value + quality mode, симуляция, MQTT-топики, ссылки CALC).
 */
class StandTagsContractTest {

    private static final Pattern REF = Pattern.compile("#([A-Za-z_][A-Za-z0-9_]*)\\s*(\\()?");
    private static final Set<String> INTEGRAL =
            Set.of("INT16", "UINT16", "INT32", "UINT32", "BYTE", "SBYTE");
    private static final Set<String> NON_NUMERIC = Set.of("BOOLEAN", "STRING", "DATETIME");

    private List<Csv> files;
    private Set<String> allTagNames;

    @BeforeEach
    void load() {
        files = StandData.loadTagFiles();
        assumeTrue(!files.isEmpty(), "Нет tags-*.csv в " + StandData.DIR.toAbsolutePath()
                + " — положите экспорт стенда, тест будет активирован");
        allTagNames = new LinkedHashSet<>();
        for (Csv c : files) {
            for (Row r : c.rows()) allTagNames.add(r.s("tagName"));
        }
    }

    @Test
    @DisplayName("Заголовок каждого tags-*.csv совпадает с CsvTagService.HEADERS")
    void headers_match_project_contract() {
        List<String> expected = StandData.projectHeaders(StandData.TAG_SERVICE);
        for (Csv c : files) {
            assertEquals(expected, c.header(),
                    c.fileName() + ": экспорт стенда разошёлся с контрактом импорта");
        }
    }

    @Test
    @DisplayName("Имена тегов уникальны во всех файлах стенда")
    void tag_names_unique_globally() {
        Set<String> seen = new HashSet<>();
        for (Csv c : files) {
            for (Row r : c.rows()) {
                String n = r.s("tagName");
                assertFalse(n.isEmpty(), c.fileName() + " " + r.label() + ": пустое tagName");
                assertTrue(n.length() <= 255, "tagName длиннее 255: " + n);
                assertTrue(seen.add(n), "Дубликат tagName между файлами: " + n);
            }
        }
    }

    @TestFactory
    @DisplayName("Строки tags-*.csv валидны")
    Stream<DynamicTest> rows_are_valid() {
        Set<String> sourceTypes = StandData.names(SourceType.class);
        Set<String> dataTypes = StandData.names(DataType.class);
        Set<String> readModes = StandData.names(ReadMode.class);
        Set<String> qualityModes = StandData.names(DefaultQualityMode.class);
        Set<String> simModes = StandData.names(SimulationMode.class);

        List<DynamicTest> tests = new ArrayList<>();
        for (Csv c : files) {
            for (Row r : c.rows()) {
                tests.add(DynamicTest.dynamicTest(c.fileName() + " :: " + r.label(), () -> {
                    // --- источник ---
                    String st = r.s("sourceType").toUpperCase(Locale.ROOT);
                    assertTrue(sourceTypes.contains(st),
                            "sourceType вне SourceType: '" + st + "' " + sourceTypes);
                    if ("DA".equals(st)) {
                        assertFalse(r.s("connectionName").isEmpty(), "DA: connectionName обязателен");
                        assertFalse(r.s("sourceItemId").isEmpty(), "DA: sourceItemId обязателен");
                    }
                    if ("CALC".equals(st)) {
                        assertFalse(r.s("expression").isEmpty(), "CALC: expression обязателен");
                    }

                    // --- тип и опрос ---
                    String dt = r.s("dataType").toUpperCase(Locale.ROOT);
                    assertTrue(dataTypes.contains(dt), "dataType вне DataType: '" + dt + "' " + dataTypes);
                    String rm = r.s("readMode").toUpperCase(Locale.ROOT);
                    assertTrue(rm.isEmpty() || readModes.contains(rm), "readMode вне ReadMode: " + rm);
                    Integer refresh = r.i("refreshPeriodMs");
                    assertTrue(refresh == null || refresh >= 100, "refreshPeriodMs < 100: " + refresh);
                    Integer ua = r.i("uaSamplingIntervalMs");
                    assertTrue(ua == null || ua > 0, "uaSamplingIntervalMs должен быть > 0: " + ua);

                    // --- флаги ---
                    Boolean publish = r.bool("publishMqtt");
                    Boolean useDef = r.bool("useDefaultValue");
                    Boolean sim = r.bool("simulated");
                    r.bool("mqttTopicAutoGenerated");   // ← было r.bool("enabled"): такой колонки в tags-*.csv нет

                    // --- default value ---
                    if (Boolean.TRUE.equals(useDef)) {
                        assertFalse(r.s("defaultValue").isEmpty(),
                                "useDefaultValue=true, но defaultValue пуст");
                        String qm = r.s("defaultQualityMode").toUpperCase(Locale.ROOT);
                        assertTrue(qm.isEmpty() || qualityModes.contains(qm),
                                "defaultQualityMode вне DefaultQualityMode: " + qm);
                    }

                    // --- симуляция ---
                    if (Boolean.TRUE.equals(sim)) {
                        assertEquals("DA", st, "Имитация доступна только для DA-тегов");
                        String json = r.s("simulationConfig");
                        assertFalse(json.isEmpty(), "simulated=true, но simulationConfig пуст");
                        SimulationConfig cfg = SimulationConfig.parse(json);
                        assertNotNull(cfg.mode(), "simulationConfig.mode не разобран: " + json);
                        assertTrue(simModes.contains(cfg.mode().name()), "неизвестный режим: " + cfg.mode());
                        Integer period = cfg.periodMs();
                        assertTrue(period == null || period >= 100, "periodMs < 100: " + period);
                        if (cfg.mode() == SimulationMode.RANDOM || cfg.mode() == SimulationMode.RAMP) {
                            if (cfg.min() != null && cfg.max() != null) {
                                assertTrue(cfg.min() < cfg.max(),
                                        "RANDOM/RAMP: min должен быть < max (" + cfg.min() + ", " + cfg.max() + ")");
                            }
                        }
                        if (cfg.mode() == SimulationMode.CONSTANT && "BOOLEAN".equals(dt)) {
                            String v = cfg.value() == null ? "" : cfg.value().trim();
                            assertTrue(v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false"),
                                    "BOOLEAN + CONSTANT: значение должно быть true/false, получено '" + v + "'");
                        }
                    }

                    // --- MQTT deadband по типу данных ---
                    Double deadband = r.d("mqttDeadband");
                    if (deadband != null) {
                        assertTrue(deadband >= 0, "mqttDeadband < 0: " + deadband);
                        if (NON_NUMERIC.contains(dt)) {
                            fail("mqttDeadband запрещён для " + dt + " (значение " + deadband + ")");
                        }
                        if (INTEGRAL.contains(dt)) {
                            assertEquals(Math.floor(deadband), deadband,
                                    "mqttDeadband для " + dt + " должен быть целым: " + deadband);
                        }
                    }

                    // --- MQTT topic override ---
                    String topic = r.s("mqttTopicOverride");
                    if (!topic.isEmpty()) {
                        assertTrue(Boolean.TRUE.equals(publish),
                                "mqttTopicOverride задан, но publishMqtt != true");
                        assertFalse(topic.startsWith("/") || topic.endsWith("/"),
                                "Топик не должен начинаться/заканчиваться '/': " + topic);
                        assertFalse(topic.contains(" ") || topic.contains("+") || topic.contains("#"),
                                "Недопустимые символы в топике (пробел/+/#): " + topic);
                    }

                    // --- ссылки CALC ---
                    if ("CALC".equals(st)) {
                        Matcher m = REF.matcher(r.s("expression"));
                        while (m.find()) {
                            String name = m.group(1);
                            boolean functionCall = m.group(2) != null;
                            if (functionCall) continue;                 // #abs(...) — функция
                            if (name.length() == 1 && name.charAt(0) >= 'A' && name.charAt(0) <= 'Z') continue;
                            assertTrue(allTagNames.contains(name),
                                    "Ссылка на несуществующий тег: #" + name);
                        }
                    }
                }));
            }
        }
        return tests.stream();
    }
}