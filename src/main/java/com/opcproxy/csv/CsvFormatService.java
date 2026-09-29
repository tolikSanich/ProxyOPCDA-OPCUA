package com.opcproxy.csv;

import com.opcproxy.ui.services.SettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

/**
 * Настройки формата CSV: разделитель + кодировки по ОС шлюза (Этап 8-доработка).
 * Хранение: system_setting, секция "csv" (ключи delimiter / charset.windows /
 * charset.linux) — через generic getSettings/saveSettings SettingsService
 * (секционный паттерн как в SCADA-LTS SystemSettings, deepwiki.com).
 * Дефолты держим ЗДЕСЬ, а не очередным get*-методом SettingsService —
 * против God-class (github.com/tesshucom/jpsonic#2859).
 *
 * Зависимость csv -> ui.services допустима: прецедент — CsvConnectionService
 * уже использует ConnectionService/UserOpcService (вынести SettingsService
 * в core-пакет — бэклог рефакторинга).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CsvFormatService {

    public static final String SECTION = "csv";
    public static final String DEFAULT_DELIMITER = ";";
    public static final String DEFAULT_CHARSET_WIN = "windows-1251";
    public static final String DEFAULT_CHARSET_LINUX = "UTF-8";

    private static final Set<String> ALLOWED_DELIMITERS = Set.of(";", ",", "\t", "|");

    private final SettingsService settingsService;

    @Value("${app.os.family:windows}")
    private String osFamily;

    public record CsvFormat(String delimiter, Charset charset, boolean bom) {}

    /** Текущий формат: БД-настройки поверх дефолтов; невалидное — тихо к дефолту. */
    public CsvFormat current() {
        Map<String, String> s = settingsService.getSettings(SECTION);
        String delim = s.getOrDefault("delimiter", DEFAULT_DELIMITER);
        if (!ALLOWED_DELIMITERS.contains(delim)) {
            log.warn("csv.delimiter '{}' не разрешён, fallback ';'", delim);
            delim = DEFAULT_DELIMITER;
        }
        boolean windows = "windows".equalsIgnoreCase(osFamily);
        Charset cs = safeCharset(
                s.getOrDefault(windows ? "charset.windows" : "charset.linux",
                        windows ? DEFAULT_CHARSET_WIN : DEFAULT_CHARSET_LINUX),
                windows ? Charset.forName(DEFAULT_CHARSET_WIN) : StandardCharsets.UTF_8);
        // BOM нужен только Unicode-кодировкам (Excel-совместимость)
        boolean bom = cs.name().toUpperCase().startsWith("UTF");
        return new CsvFormat(delim, cs, bom);
    }

    /** Сохранение из SettingsView: строго валидируем (плохое — исключение в UI). */
    @Transactional
    public void save(String delimiter, String charsetWindows, String charsetLinux) {
        if (!ALLOWED_DELIMITERS.contains(delimiter)) {
            throw new IllegalArgumentException("Недопустимый разделитель: " + delimiter);
        }
        checkCharset(charsetWindows);
        checkCharset(charsetLinux);
        settingsService.saveSettings(SECTION, Map.of(
                "delimiter", delimiter,
                "charset.windows", charsetWindows,
                "charset.linux", charsetLinux));
    }

    /**
     * Автодетект кодировки при импорте: BOM -> UTF-8 (BOM срезаем);
     * иначе строгий UTF-8, при сбое -> windows-1251 (типичный Excel-файл).
     */
    public String decodeAuto(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        try {
            var dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return dec.decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (Exception e) {
            return new String(bytes, Charset.forName(DEFAULT_CHARSET_WIN));
        }
    }

    private void checkCharset(String name) {
        try { Charset.forName(name); }
        catch (Exception e) {
            throw new IllegalArgumentException("Неизвестная кодировка: " + name);
        }
    }

    private Charset safeCharset(String name, Charset fallback) {
        try { return Charset.forName(name); }
        catch (Exception e) {
            log.warn("Unknown charset '{}', fallback {}", name, fallback);
            return fallback;
        }
    }
}