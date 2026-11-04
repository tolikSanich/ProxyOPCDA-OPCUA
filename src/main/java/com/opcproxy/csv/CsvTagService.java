package com.opcproxy.csv;

import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.ui.services.TagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.*;
import java.util.*;

/**
 * Импорт/экспорт тегов CSV (ТЗ §5.7).
 * Формат: ; UTF-8; кавычки и экранирование — Apache Commons CSV.
 * Режимы импорта: merge (update+insert) и replace (транзакционная замена).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CsvTagService {
    /**
     * UTF-8 Byte Order Mark — для корректного открытия в Excel с кириллицей.
     */
    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    private final TagRepository tagRepository;
    private final TagService tagService;
    private final OpcDaConnectionRepository connectionRepository;
    private final CsvFormatService csvFormatService;
    private final IntervalProfileRepository profileRepository;

    /**
     * Колонки строго по ТЗ §5.7.3.
     */
    private static final String[] HEADERS = {
            "tagName", "sourceType", "connectionName", "sourceItemId", "expression",
            "dataType", "readMode", "refreshPeriodMs", "uaSamplingIntervalMs",
            "intervalProfileName", "publishMqtt", "mqttDeadband", "mqttTopicOverride",
            "useDefaultValue", "defaultValue", "defaultQualityMode", "calcVariables",
            "description"
    };


    private CSVFormat format(CsvFormatService.CsvFormat fmt) {
        return CSVFormat.DEFAULT.builder()
                .setDelimiter(fmt.delimiter())
                .setHeader(HEADERS).setSkipHeaderRecord(true).setTrim(true)
                .build();
    }

    // ------------------------------------------------------------------
    // Экспорт
    // ------------------------------------------------------------------
    // ------------------------------------------------------------------
    // Экспорт (параметризованный формат; старые безаргументные — делегаты
    // для совместимости с ImportExportView)
    // ------------------------------------------------------------------
    // ------------------------------------------------------------------
    // Экспорт (параметризованный формат; старые безаргументные — делегаты
    // для совместимости с ImportExportView)
    // ------------------------------------------------------------------

    public byte[] exportAll() throws IOException {
        return exportAll(csvFormatService.current());
    }

    public byte[] exportAll(com.opcproxy.csv.CsvFormatService.CsvFormat fmt) throws IOException {
        return printTags(tagRepository.findAll(), fmt, "Tag Export");
    }
// В format() НИЧЕГО не меняем — заголовок колонок остаётся первой распознаваемой строкой.
// Комментарии фильтруются ВРУЧНУЮ до парсинга, т.к. Commons CSV не умеет skip-комментарии
// при произвольном первом символе (setCommentMarker требует фиксированный символ в начале записи).

    /**
     * Экспорт тегов ОДНОГО подключения (пункт меню MasterDetailView).
     */
    public byte[] exportOfConnection(String connectionName,
                                     com.opcproxy.csv.CsvFormatService.CsvFormat fmt)
            throws IOException {
        List<Tag> tags = tagRepository.findAll().stream()
                .filter(t -> t.getConnection() != null
                        && connectionName.equals(t.getConnection().getName()))
                .toList();
        return printTags(tags, fmt, "Tag Export [" + connectionName + "]");
    }


    // === printTags: 18 значений + заголовки ===
    private byte[] printTags(List<Tag> tags, CsvFormatService.CsvFormat fmt,
                             String title) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (fmt.bom()) out.write(BOM);
        try (var printer = new CSVPrinter(new OutputStreamWriter(out, fmt.charset()), format(fmt))) {
            printer.printComment("OPC DA-UA Proxy — " + title + " v1");
            printer.printComment("Generated: " + java.time.LocalDateTime.now()
                    + "; tags: " + tags.size()
                    + "; delimiter: '" + fmt.delimiter() + "'; encoding: " + fmt.charset().name());
//            printer.printHeaders();                                     // ← ФИКС: пишем заголовок
            for (Tag t : tags) {
                printer.printRecord(
                        t.getName(),
                        t.getSourceType() != null ? t.getSourceType().name() : "",
                        t.getConnection() != null ? t.getConnection().getName() : "",
                        nvl(t.getSourceItemId()),
                        nvl(t.getExpression()),
                        t.getDataType() != null ? t.getDataType().name() : "",
                        t.getReadMode() != null ? t.getReadMode().name() : "ASYNC",
                        nvl(t.getRefreshPeriodMs()),
                        nvl(t.getUaSamplingIntervalMs()),
                        t.getIntervalProfile() != null ? t.getIntervalProfile().getName() : "",
                        t.getPublishMqtt() != null ? t.getPublishMqtt() : false,
                        nvl(t.getMqttDeadband()),
                        nvl(t.getMqttTopicOverride()),
                        t.getUseDefaultValue() != null ? t.getUseDefaultValue() : false,
                        nvl(t.getDefaultValue()),
                        t.getDefaultQualityMode() != null ? t.getDefaultQualityMode().name() : "",
                        nvl(t.getCalcVariables()),
                        nvl(t.getDescription()));
            }
        }
        return out.toByteArray();
    }


    public byte[] template() throws IOException {
        return template(csvFormatService.current());
    }

    // === template(): заголовки + 18-значные примеры ===
    public byte[] template(CsvFormatService.CsvFormat fmt) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (fmt.bom()) out.write(BOM);
        try (var printer = new CSVPrinter(new OutputStreamWriter(out, fmt.charset()), format(fmt))) {
            printer.printComment("OPC DA-UA Proxy — Tag Import Template v1");
            printer.printComment("Строки, начинающиеся с '#', игнорируются. Разделитель: '" + fmt.delimiter() + "'.");
//            printer.printHeaders();                                     // ← ФИКС
            printer.printRecord("Tank1_Volume", "CALC", "", "", "#A * 2.5", "DOUBLE", "SYNC",
                    1000, "", "", false, "", "", false, "", "", "{\"A\":\"#Tank1_Level\"}",
                    "Объём через переменную A");
            printer.printRecord("Tank1_SafeLevel", "CALC", "", "", "#isGood('Tank1_Level') ? #A : 0",
                    "DOUBLE", "SYNC", 1000, "", "", false, "", "", false, "", "",
                    "{\"A\":\"#Tank1_Level\"}", "Пример #isGood() в формуле");
            printTemplateRecords(printer);
        }
        return out.toByteArray();
    }

    /**
     * Примеры шаблона (перенесены из template() без правок).
     */
    // === printTemplateRecords: расширяем каждую строку с 13 до 18 полей ===
    private void printTemplateRecords(CSVPrinter printer) throws IOException {
        // tagName, sourceType, connName, itemId, expr, dataType, readMode, refreshMs,
        // uaSampling, profileName, publishMqtt, mqttDeadband, mqttTopicOverride,
        // useDefaultValue, defaultValue, defaultQualityMode, calcVariables, description
        printer.printRecord("Tank1_Level", "DA", "OPC.OpcTestServer_x86.1", "Test/Float", "",
                "FLOAT", "ASYNC", 1000, "", "", false, "", "", false, "", "", "", "Уровень в танке (сырой тег)");
        printer.printRecord("Tank1_Temp", "DA", "OPC.OpcTestServer_x86.1", "Test/Int32", "",
                "INT32", "ASYNC", 1000, "", "", false, "", "", false, "", "", "", "Температура, °C");
        printer.printRecord("Motor_Running", "DA", "opcserversim.Instance.1", "BooleanValue", "",
                "BOOLEAN", "ASYNC", 500, "", "", false, "", "", false, "", "", "", "Двигатель работает");
        // ... остальные 17 примеров — аналогично (дописать ", "", false, \"\", \"\", \"\"" перед description)
        // ... + пример с useDefaultValue:
        printer.printRecord("Tank1_LevelSafe", "DA", "OPC.OpcTestServer_x86.1", "Test/Float", "",
                "FLOAT", "ASYNC", 1000, "", "", false, "", "", true, "0", "FORCE_GOOD", "",
                "Уровень с default value + качество Good");
        printer.printRecord("Tank1_LevelUncert", "DA", "OPC.OpcTestServer_x86.1", "Test/Float", "",
                "FLOAT", "ASYNC", 1000, "", "", false, "", "", true, "0", "UNCERTAIN_SUBSTITUTED", "",
                "Уровень: default value + Uncertain_Substituted");
        // ... и остальные CALC-примеры (переписать printTemplateRecords полностью)
    }
//    private void printTemplateRecords(CSVPrinter printer) throws IOException {
//        printer.printRecord("Tank1_Level", "DA", "OPC.OpcTestServer_x86.1", "Test/Float", "", "FLOAT", "ASYNC", 1000, "", "", false, "", "Уровень в танке (сырой тег)");
//        printer.printRecord("Tank1_Temp", "DA", "OPC.OpcTestServer_x86.1", "Test/Int32", "", "INT32", "ASYNC", 1000, "", "", false, "", "Температура, °C");
//        printer.printRecord("Motor_Running", "DA", "opcserversim.Instance.1", "BooleanValue", "", "BOOLEAN", "ASYNC", 500, "", "", false, "", "Двигатель работает");
//        printer.printRecord("Tank1_Volume", "CALC", "", "", "#Tank1_Level * 2.5", "DOUBLE", "SYNC", 1000, "", "", false, "", "Объём = уровень * коэффициент");
//        printer.printRecord("Tank1_LevelPercent", "CALC", "", "", "#Tank1_Level / 100 * 100", "DOUBLE", "SYNC", 1000, "", "", false, "", "Процент заполнения");
//        printer.printRecord("TempFahrenheit", "CALC", "", "", "#Tank1_Temp * 1.8 + 32", "DOUBLE", "SYNC", 1000, "", "", false, "", "Конвертация в °F");
//        printer.printRecord("Sum2Tags", "CALC", "", "", "#Tank1_Level + #Tank1_Temp", "DOUBLE", "SYNC", 1000, "", "", false, "", "Сумма двух тегов");
//        printer.printRecord("Tank1_HighAlarm", "CALC", "", "", "#Tank1_Level > 80", "BOOLEAN", "SYNC", 1000, "", "", false, "", "Верхняя уставка");
//        printer.printRecord("Tank1_LowAlarm", "CALC", "", "", "#Tank1_Level < 20", "BOOLEAN", "SYNC", 1000, "", "", false, "", "Нижняя уставка");
//        printer.printRecord("TempNormalRange", "CALC", "", "", "#Tank1_Temp >= 18 and #Tank1_Temp <= 25", "BOOLEAN", "SYNC", 1000, "", "", false, "", "В норме (диапазон)");
//        printer.printRecord("AnyAlarm", "CALC", "", "", "#Tank1_HighAlarm or #Tank1_LowAlarm", "BOOLEAN", "SYNC", 500, "", "", false, "", "Хотя бы одна тревога");
//        printer.printRecord("AllOk", "CALC", "", "", "#TempNormalRange and #Motor_Running", "BOOLEAN", "SYNC", 1000, "", "", false, "", "Всё в норме");
//        printer.printRecord("NotRunning", "CALC", "", "", "not #Motor_Running", "BOOLEAN", "SYNC", 1000, "", "", false, "", "Инверсия");
//        printer.printRecord("LevelStatus", "CALC", "", "", "#Tank1_Level > 80 ? 'HIGH' : (#Tank1_Level < 20 ? 'LOW' : 'OK')", "STRING", "SYNC", 1000, "", "", false, "", "Текстовый статус");
//        printer.printRecord("AlarmCode", "CALC", "", "", "#Tank1_HighAlarm ? 1 : (#Tank1_LowAlarm ? 2 : 0)", "INT32", "SYNC", 500, "", "", false, "", "Код тревоги");
//        printer.printRecord("LevelText", "CALC", "", "", "'Level=' + #Tank1_Level", "STRING", "SYNC", 2000, "", "", false, "", "Конкатенация для отображения");
//        printer.printRecord("TempAbs", "CALC", "", "", "T(java.lang.Math).abs(#Tank1_Temp)", "INT32", "SYNC", 1000, "", "", false, "", "Модуль значения");
//        printer.printRecord("LevelRounded", "CALC", "", "", "T(java.lang.Math).round(#Tank1_Level)", "INT32", "SYNC", 1000, "", "", false, "", "Округление");
//        printer.printRecord("LevelRoot", "CALC", "", "", "T(java.lang.Math).sqrt(#Tank1_Level)", "DOUBLE", "SYNC", 2000, "", "", false, "", "Квадратный корень");
//        printer.printRecord("LevelIntCast", "CALC", "", "", "#Tank1_Level.intValue()", "INT32", "SYNC", 1000, "", "", false, "", "Cast Double->Int");
//        printer.printRecord("MotorText", "CALC", "", "", "#Motor_Running.toString()", "STRING", "SYNC", 2000, "", "", false, "", "Boolean->String");
//    }

    /**
     * Пропускать строки-комментарии, начинающиеся с '#'.
     */
    private static boolean isComment(String firstCell) {
        return firstCell != null && firstCell.startsWith("#");
    }

    // ------------------------------------------------------------------
    // Импорт
    // ------------------------------------------------------------------

    public record ImportRow(int line, String tagName, String error) {
        public boolean ok() {
            return error == null;
        }
    }

    public record ImportReport(int total, int created, int updated, List<ImportRow> errors) {
        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    /**
     * Валидация без применения (предпросмотр).
     */
    public ImportReport validate(InputStream csv) throws IOException {
        return doImport(csv, null, false);
    }

    @Transactional
    public ImportReport importCsv(InputStream csv, boolean replace) throws IOException {
        return doImport(csv, replace, true);
    }

    private ImportReport doImport(InputStream csv, Boolean replace, boolean apply) throws IOException {
        List<ImportRow> errors = new ArrayList<>();
        List<Tag> parsed = new ArrayList<>();
        Map<String, OpcDaConnection> connByName = new HashMap<>();
        connectionRepository.findAll().forEach(c -> connByName.put(c.getName(), c));

        int line = 1; // заголовок
        String text = csvFormatService.decodeAuto(csv.readAllBytes());
        for (CSVRecord rec : format(csvFormatService.current()).parse(new StringReader(text))) {
            line++;
            if (rec.size() > 0 && isComment(rec.get(0))) continue;   // шапка/комментарии
            String tag = rec.get("tagName");
            try {
                Tag t = parseRow(rec, connByName);
                parsed.add(t);
            } catch (Exception e) {
                errors.add(new ImportRow(line, tag, e.getMessage()));
            }
        }

        // Дубликаты имен внутри файла
        Set<String> seen = new HashSet<>();
        // no-op для читаемости
        for (Tag t : parsed) {
            if (!seen.add(t.getName())) {
                errors.add(new ImportRow(0, t.getName(), "Дубликат имени внутри файла"));
            }
        }

        int created = 0, updated = 0;
        if (apply && !errors.isEmpty()) {
            return new ImportReport(parsed.size(), 0, 0, errors); // валидация до применения
        }
        if (apply) {
            if (Boolean.TRUE.equals(replace)) {
                tagService.deleteAll();   // P2-10: одна транзакция + одно событие (Q-18)
            }
            // S-9: батчи по 200 через saveAll — было tagService.save(t) на строку
            // (7000 одиночных INSERT + 7000 событий конфигурации)
            for (int i = 0; i < parsed.size(); i += 200) {
                List<Tag> chunk = new ArrayList<>();
                for (Tag t : parsed.subList(i, Math.min(i + 200, parsed.size()))) {
                    Optional<Tag> existing = tagRepository.findByName(t.getName());
                    if (existing.isPresent()) {
                        t.setId(existing.get().getId());
                        t.setVersion(existing.get().getVersion());
                        updated++;
                    } else {
                        created++;
                    }
                    chunk.add(t);
                }
                tagService.saveAll(chunk);   // одна транзакция + одно событие на батч
            }
            log.info("CSV import: created={}, updated={}, replace={}", created, updated, replace);
        }
        return new ImportReport(parsed.size(), created, updated, errors);
    }

    // === parseRow: читаем все новые поля, tolerantly (старые файлы — тоже работают) ===
    private Tag parseRow(CSVRecord rec, Map<String, OpcDaConnection> connByName) {
        Tag t = new Tag();
        t.setName(require(rec, "tagName"));
        SourceType st = SourceType.valueOf(require(rec, "sourceType").toUpperCase(Locale.ROOT));
        t.setSourceType(st);

        String connName = opt(rec, "connectionName");
        if (st == SourceType.DA) {
            if (connName == null || connName.isBlank()) {
                throw new IllegalArgumentException("Для DA-тега обязателен connectionName");
            }
            OpcDaConnection conn = connByName.get(connName);
            if (conn == null) throw new IllegalArgumentException("Подключение не найдено: " + connName);
            t.setConnection(conn);
            t.setSourceItemId(require(rec, "sourceItemId"));
        } else {
            t.setExpression(require(rec, "expression"));
        }

        t.setDataType(DataType.valueOf(require(rec, "dataType").toUpperCase(Locale.ROOT)));
        String rm = opt(rec, "readMode");
        t.setReadMode(rm == null || rm.isBlank() ? ReadMode.ASYNC
                : ReadMode.valueOf(rm.toUpperCase(Locale.ROOT)));
        t.setRefreshPeriodMs(parseInt(opt(rec, "refreshPeriodMs"), 1000));
        String usi = opt(rec, "uaSamplingIntervalMs");
        t.setUaSamplingIntervalMs(usi == null || usi.isBlank() ? null : Integer.parseInt(usi.trim()));

        // ← НОВОЕ: восстановление профиля интервала по имени
        String ipn = opt(rec, "intervalProfileName");
        if (ipn != null && !ipn.isBlank()) {
            profileRepository.findByName(ipn).ifPresent(t::setIntervalProfile);
        }

        t.setPublishMqtt(parseBool(opt(rec, "publishMqtt"), false));
        String db = opt(rec, "mqttDeadband");
        t.setMqttDeadband(db == null || db.isBlank() ? null : Float.parseFloat(db.trim()));
        t.setMqttTopicOverride(opt(rec, "mqttTopicOverride"));                 // ← НОВОЕ
        t.setUseDefaultValue(parseBool(opt(rec, "useDefaultValue"), false));
        t.setDefaultValue(opt(rec, "defaultValue"));
        String dqm = opt(rec, "defaultQualityMode");
        if (dqm != null && !dqm.isBlank()) {
            t.setDefaultQualityMode(DefaultQualityMode.valueOf(dqm.toUpperCase(Locale.ROOT)));
        }
        t.setCalcVariables(opt(rec, "calcVariables"));
        t.setDescription(opt(rec, "description"));
        t.setEnabled(true);
        return t;
    }

    // === opt(): толерантное чтение — старые 13-колоночные файлы не падают ===
    private static String opt(CSVRecord rec, String col) {
        try {
            return rec.isMapped(col) ? rec.get(col) : null;
        } catch (Exception e) {
            return null;   // запись короче заголовка (легаси-файл) — вернуть null
        }
    }

    private static String require(CSVRecord rec, String col) {
        String v = rec.get(col);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Обязательное поле: " + col);
        return v.trim();
    }

    private static Integer parseInt(String v, int def) {
        try {
            return v == null || v.isBlank() ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Не число: " + v);
        }
    }

    private static boolean parseBool(String v, boolean def) {
        return v == null || v.isBlank() ? def
                : v.equalsIgnoreCase("true") || v.equalsIgnoreCase("да") || v.equals("1");
    }

    private static String nvl(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}