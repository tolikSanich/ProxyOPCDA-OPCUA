package com.opcproxy.stand;

import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.stand.StandData.Csv;
import com.opcproxy.stand.StandData.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Приёмка servers.csv стенда: контракт колонок + инварианты строк. */
class StandServersContractTest {

    private Csv csv;

    @BeforeEach
    void load() {
        csv = StandData.load(StandData.SERVERS).orElse(null);
        assumeTrue(csv != null, "Нет " + StandData.DIR.resolve(StandData.SERVERS)
                + " — положите экспорт стенда, тест будет активирован");
    }

    @Test
    @DisplayName("Заголовок servers.csv совпадает с CsvConnectionService.HEADERS")
    void header_matches_project_contract() {
        assertEquals(StandData.projectHeaders(StandData.CONNECTION_SERVICE), csv.header(),
                "Экспорт стенда разошёлся с контрактом импорта (порядок/имена колонок)");
    }

    @Test
    @DisplayName("Имена подключений уникальны")
    void connection_names_unique() {
        Set<String> seen = new HashSet<>();
        for (Row r : csv.rows()) {
            String n = r.s("connectionName");
            assertFalse(n.isEmpty(), r.label() + ": пустое connectionName");
            assertTrue(seen.add(n), "Дубликат connectionName: " + n);
        }
    }

    @TestFactory
    @DisplayName("Строки servers.csv валидны")
    Stream<DynamicTest> rows_are_valid() {
        Set<String> readModes = StandData.names(ReadMode.class);
        return csv.rows().stream().map(r -> DynamicTest.dynamicTest(r.label(), () -> {
            assertFalse(r.s("connectionName").isEmpty(), "connectionName обязателен");
            assertFalse(r.s("host").isEmpty(), "host обязателен");
            assertFalse(r.s("progIdOrClsid").isEmpty(), "progIdOrClsid обязателен");

            if (r.has("serverType")) {
                assertFalse(r.s("serverType").isEmpty(), "serverType пуст");
            }
            if (r.has("defaultReadMode")) {
                String rm = r.s("defaultReadMode");
                assertTrue(rm.isEmpty() || readModes.contains(rm.toUpperCase()),
                        "defaultReadMode вне ReadMode: " + rm + " (допустимо " + readModes + ")");
            }
            if (r.has("defaultRefreshPeriodMs")) {
                Integer v = r.i("defaultRefreshPeriodMs");
                assertTrue(v == null || v >= 100, "defaultRefreshPeriodMs < 100: " + v);
            }
            if (r.has("reconnectIntervalMs")) {
                Integer v = r.i("reconnectIntervalMs");
                assertTrue(v == null || v >= 1000, "reconnectIntervalMs < 1000: " + v);
            }
            if (r.has("enabled")) {
                assertDoesNotThrow(() -> r.bool("enabled"), "enabled не boolean");
            }
            String id = r.s("progIdOrClsid");
            if (id.contains("\\")) {
                String clsid = id.substring(id.indexOf('\\') + 1).replace("{", "").replace("}", "").trim();
                assertTrue(clsid.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"),
                        "CLSID в progIdOrClsid не канонический GUID: " + clsid);
            }
        }));
    }
}