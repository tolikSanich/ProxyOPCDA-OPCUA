package com.opcproxy.stand;

import com.opcproxy.stand.StandData.Csv;
import com.opcproxy.stand.StandData.Row;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Ссылочная целостность стенда: каждый DA-тег должен ссылаться на подключение
 * из servers.csv. CsvTagService.parseRow ищет подключение ПО ИМЕНИ
 * (connByName.get(connectionName)) — ProgID в этой колонке импорт не примет.
 */
class StandCrossReferenceTest {

    private List<Csv> tagFiles;
    private Set<String> connectionNames;
    private Set<String> progIds;

    @BeforeEach
    void load() {
        Csv servers = StandData.load(StandData.SERVERS).orElse(null);
        tagFiles = StandData.loadTagFiles();
        assumeTrue(servers != null && !tagFiles.isEmpty(),
                "Нужны servers.csv и tags-*.csv в " + StandData.DIR.toAbsolutePath());

        connectionNames = new LinkedHashSet<>();
        progIds = new LinkedHashSet<>();
        for (Row r : servers.rows()) {
            connectionNames.add(r.s("connectionName"));
            String id = r.s("progIdOrClsid");
            progIds.add(id);
            int slash = id.indexOf('\\');
            if (slash > 0) progIds.add(id.substring(0, slash));
        }
    }

    @TestFactory
    @DisplayName("DA-теги ссылаются на существующие подключения")
    Stream<DynamicTest> da_tags_resolve_to_connections() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Csv c : tagFiles) {
            for (Row r : c.rows()) {
                if (!"DA".equalsIgnoreCase(r.s("sourceType"))) continue;
                tests.add(DynamicTest.dynamicTest(c.fileName() + " :: " + r.label(), () -> {
                    String ref = r.s("connectionName");
                    if (connectionNames.contains(ref)) return;
                    String hint = progIds.contains(ref)
                            ? " Это ProgID/CLSID: колонка connectionName должна содержать ИМЯ подключения"
                            + " из servers.csv (parseRow ищет по name), а не ProgID."
                            : " В servers.csv нет подключения с таким именем.";
                    assertTrue(false, "Не разрешается подключение '" + ref + "'." + hint
                            + " Доступные имена: " + connectionNames);
                }));
            }
        }
        return tests.stream();
    }
}