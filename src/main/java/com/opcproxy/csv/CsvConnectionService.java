package com.opcproxy.csv;

import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.persistence.enums.ServerType;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionUserOpcRepository;
import com.opcproxy.persistence.repository.UserOpcRepository;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.UserOpcService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Импорт/экспорт ПОДКЛЮЧЕНИЙ CSV (ТЗ 4.2 §3.4).
 * Формат: ';' + UTF-8 + BOM; строки с '#' — комментарии.
 *
 * Отличия от CsvTagService:
 *  - строка ссылается на учётку UserOpc по (username, domain) — пароли в CSV НЕТ;
 *  - перед применением UI запрашивает пароль один раз на уникальную пару (T-06);
 *  - пароль сверяется с справочником (decrypt.equals);
 *  - require-user-in-directory=false + пароль => авто-создание UserOpc (И-14, T-07a);
 *  - применение через ConnectionService.saveWithBinding => события CREATED/UPDATED
 *    => lifecycle подключит всё асинхронно ПОСЛЕ коммита транзакции импорта.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CsvConnectionService {

    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    /** Колонки строго по ТЗ 4.2 §3.4. */
    private static final String[] HEADERS = {
            "connectionName", "host", "progIdOrClsid", "domain", "username", "serverType",
            "defaultReadMode", "defaultRefreshPeriodMs", "reconnectIntervalMs",
            "enabled", "description"
    };

    private final OpcDaConnectionRepository connectionRepository;
    private final UserOpcRepository userOpcRepository;
    private final OpcDaConnectionUserOpcRepository bindingRepository;
    private final PasswordCipher passwordCipher;
    private final ConnectionService connectionService;
    private final UserOpcService userOpcService;
    private final CsvFormatService csvFormatService;

    @Value("${app.csv.connection-import.require-user-in-directory:true}")
    private boolean requireUserInDirectory;

    public record ImportRow(int line, String connectionName, String error) {
        public boolean ok() { return error == null; }
    }

    /** Уникальная пара, для которой UI должен запросить пароль. */
    public record UserKey(String username, String domain) {}

    public record ImportReport(int total, int created, int updated,
                               List<ImportRow> errors,
                               Set<UserKey> usersRequiringPassword) {
        public boolean hasErrors() { return !errors.isEmpty(); }
        public boolean needsPasswords() { return !usersRequiringPassword.isEmpty(); }
    }

    /** Распарсенная строка (все поля провалидированы по формату). */
    private record Parsed(String name, String host, String progIdOrClsid, String domain,
                          String username, ReadMode readMode, Integer refreshMs,
                          Integer reconnectMs, boolean enabled, String description) {}

    /* print=true — для записи (header печатается, skip=false); print=false — для чтения. */
    private CSVFormat format(com.opcproxy.csv.CsvFormatService.CsvFormat fmt, boolean print) {
        var b = CSVFormat.DEFAULT.builder()
                .setDelimiter(fmt.delimiter())
                .setHeader(HEADERS)
                .setCommentMarker('#')
                .setTrim(true);
        return (print ? b.setSkipHeaderRecord(false) : b.setSkipHeaderRecord(true)).build();
    }

    // ------------------------------------------------------------------
    // Экспорт / шаблон
    // ------------------------------------------------------------------

    public byte[] exportAll() throws IOException { return exportAll(csvFormatService.current()); }

    public byte[] exportAll(com.opcproxy.csv.CsvFormatService.CsvFormat fmt) throws IOException {
        List<OpcDaConnection> conns = connectionRepository.findAll();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (fmt.bom()) out.write(BOM);
        try (var printer = new CSVPrinter(new OutputStreamWriter(out, fmt.charset()),format(fmt, true))) {
            printer.printComment("OPC DA-UA Proxy — Connection Export v1");
            for (OpcDaConnection c : conns) {
                String username = bindingRepository.findByConnectionId(c.getId())
                        .map(b -> b.getUserOpc().getUsername()).orElse(c.getUsername());
                String domain = bindingRepository.findByConnectionId(c.getId())
                        .map(b -> b.getUserOpc().getDomain()).orElse(c.getDomain());
                printer.printRecord(
                        c.getName(), c.getHost(), c.getProgIdOrClsid(),
                        domain != null ? domain : "",
                        username != null ? username : "",
                        "OPC_DA",
                        c.getDefaultReadMode() != null ? c.getDefaultReadMode().name() : "ASYNC",
                        c.getDefaultRefreshPeriodMs(),
                        c.getReconnectIntervalMs(),
                        Boolean.TRUE.equals(c.getEnabled()),
                        c.getDescription() != null ? c.getDescription() : "");
            }
        }
        return out.toByteArray();
    }

    public byte[] template() throws IOException { return template(csvFormatService.current()); }

    public byte[] template(com.opcproxy.csv.CsvFormatService.CsvFormat fmt) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (fmt.bom()) out.write(BOM);
        try (var printer = new CSVPrinter(new OutputStreamWriter(out, fmt.charset()), format(fmt,true))) {
            printer.printComment("OPC DA-UA Proxy — Connection Import Template v1");
            printer.printComment("username ДОЛЖЕН существовать в справочнике UserOPC (username+domain).");
            printer.printComment("Пароль в CSV НЕ хранится: запросит UI один раз на пару username+domain.");
            printer.printRecord("InSAT_Master", "192.168.56.10",
                    "InSAT.Multi-ProtocolMasterOPCServer.DA\\{CFC40368-8797-4F8D-A939-067A1534A246}",
                    "", "opcuser", "OPC_DA", "ASYNC", 1000, 5000, true, "МастерOPCServer ИнСАТ");
            printer.printRecord("TestServer_x64", "192.168.56.10",
                    "OPC.OpcTestServer_x64.1\\{F8582CF8-88FB-11DA-A5ED-0060B0692061}",
                    "", "opcuser", "OPC_DA", "ASYNC", 1000, 5000, true, "Тестовый x64");
            printer.printRecord("LocalSim", "127.0.0.1",
                    "opcserversim.Instance.1\\{CAE8D0E1-117B-11D5-924B-11C0F023E91C}",
                    "", "opcuser", "OPC_DA", "ASYNC", 1000, 5000, true, "Локальный симулятор");
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------
    // Импорт
    // ------------------------------------------------------------------

    /** Валидация без применения (предпросмотр; passwords может быть пустым). */
    public ImportReport validate(InputStream csv, Map<UserKey, String> userPasswords) throws IOException {
        return doImport(csv, userPasswords, false);
    }

    @Transactional
    public ImportReport importCsv(InputStream csv, Map<UserKey, String> userPasswords) throws IOException {
        return doImport(csv, userPasswords, true);
    }

    private ImportReport doImport(InputStream csv, Map<UserKey, String> passwords, boolean apply)
            throws IOException {
        List<ImportRow> errors = new ArrayList<>();
        Set<UserKey> needPassword = new LinkedHashSet<>();
        List<Parsed> parsed = new ArrayList<>();

        int line = 1; // заголовок
        String text = csvFormatService.decodeAuto(csv.readAllBytes());
        for (CSVRecord rec : format(csvFormatService.current(), false).parse(new StringReader(text))) {
            line++;
            String name = rec.get("connectionName");
            try {
                Parsed p = parseRow(rec);
                parsed.add(p);
            } catch (Exception e) {
                errors.add(new ImportRow(line, name, e.getMessage()));
            }
        }

        // Дубликаты имён внутри файла
        Set<String> seen = new HashSet<>();
        for (Parsed p : parsed) {
            if (!seen.add(p.name())) {
                errors.add(new ImportRow(0, p.name(), "Дубликат имени внутри файла"));
            }
        }

        // Учётки и пароли
        Map<UserKey, UserOpc> resolved = new HashMap<>();
        for (Parsed p : parsed) {
            UserKey key = new UserKey(p.username(), p.domain());
            var userOpt = userOpcRepository.findByUsernameAndDomainAndServerType(
                    p.username(), p.domain(), ServerType.OPC_DA);

            if (userOpt.isPresent()) {
                UserOpc user = userOpt.get();
                String entered = passwords.get(key);
                if (entered == null || entered.isBlank()) {
                    needPassword.add(key);                       // спросим один раз (T-06)
                    continue;
                }
                if (!user.getEnabled()) {
                    errors.add(new ImportRow(0, p.name(),
                            "Учётка '" + p.username() + "' отключена в справочнике"));
                    continue;
                }
                if (!passwordCipher.decrypt(user.getPasswordEncrypted()).equals(entered)) {
                    errors.add(new ImportRow(0, p.name(),
                            "Неверный пароль для пользователя '" + p.username() + "'"));
                    continue;
                }
                resolved.put(key, user);
            } else {
                // Учётки нет
                if (requireUserInDirectory) {
                    errors.add(new ImportRow(0, p.name(),
                            "Пользователь '" + p.username() + "' не найден в справочнике UserOPC")); // T-07
                } else {
                    String entered = passwords.get(key);
                    if (entered == null || entered.isBlank()) {
                        needPassword.add(key);                   // пароль нужен для авто-создания
                        continue;
                    }
                    // авто-создание отложено в apply (чтобы validate ничего не писал)
                    resolved.put(key, null);                     // маркер: создать
                }
            }
        }

        // Строки, чья учётка осталась без пароля — сами по себе не ошибка,
        // но применять их нельзя: помечаем, чтобы отчёт был честным
        if (!needPassword.isEmpty()) {
            for (Parsed p : parsed) {
                UserKey key = new UserKey(p.username(), p.domain());
                if (needPassword.contains(key)) {
                    errors.add(new ImportRow(0, p.name(),
                            "Не введён пароль для пользователя '" + p.username() + "'"));
                }
            }
        }

        int created = 0, updated = 0;
        if (apply && errors.isEmpty()) {
            // 1) авто-создание учёток (И-14) — до подключений
            Map<UserKey, UserOpc> finalUsers = new HashMap<>();
            resolved.forEach((key, user) -> {
                if (user == null) {
                    UserOpc nu = new UserOpc();
                    nu.setUsername(key.username());
                    nu.setDomain(key.domain());
                    nu.setServerType(ServerType.OPC_DA);
                    nu.setDescription("Автосоздано при CSV-импорта подключений");
                    finalUsers.put(key, userOpcService.save(nu, passwords.get(key))); // шифр + аудит
                } else {
                    finalUsers.put(key, user);
                }
            });

            // 2) подключения + привязки (saveWithBinding => событие => lifecycle AFTER_COMMIT)
            for (Parsed p : parsed) {
                UserOpc user = finalUsers.get(new UserKey(p.username(), p.domain()));
                OpcDaConnection conn = connectionRepository.findByName(p.name())
                        .orElseGet(OpcDaConnection::new);
                boolean isNew = conn.getId() == null;
                conn.setName(p.name());
                conn.setHost(p.host());
                conn.setProgIdOrClsid(p.progIdOrClsid());
                conn.setDefaultReadMode(p.readMode());
                conn.setDefaultRefreshPeriodMs(p.refreshMs());
                conn.setReconnectIntervalMs(p.reconnectMs());
                conn.setEnabled(p.enabled());
                conn.setDescription(p.description());
                connectionService.saveWithBinding(conn, user);
                if (isNew) created++; else updated++;
            }
            log.info("CSV connection import: created={}, updated={}, autoUsers={}",
                    created, updated,
                    resolved.entrySet().stream().filter(e -> e.getValue() == null).count());
        }

        return new ImportReport(parsed.size(), created, updated, errors, needPassword);
    }

    private Parsed parseRow(CSVRecord rec) {
        String name = require(rec, "connectionName");
        String host = require(rec, "host");
        String progId = require(rec, "progIdOrClsid");
        String username = require(rec, "username");
        if (!"OPC_DA".equalsIgnoreCase(require(rec, "serverType"))) {
            throw new IllegalArgumentException("serverType поддерживает только OPC_DA");
        }
        String domain = rec.get("domain");
        ReadMode rm = Optional.ofNullable(rec.get("defaultReadMode"))
                .filter(s -> !s.isBlank())
                .map(s -> ReadMode.valueOf(s.toUpperCase(Locale.ROOT)))
                .orElse(ReadMode.ASYNC);
        Integer refresh = optInt(rec.get("defaultRefreshPeriodMs"), 1000);
        Integer reconnect = optInt(rec.get("reconnectIntervalMs"), 5000);
        boolean enabled = optBool(rec.get("enabled"), true);
        String description = rec.get("description");
        return new Parsed(name, host, progId,
                domain != null ? domain.trim() : "",
                username, rm, refresh, reconnect, enabled, description);
    }

    private static String require(CSVRecord rec, String col) {
        String v = rec.get(col);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Обязательное поле: " + col);
        return v.trim();
    }

    private static Integer optInt(String v, int def) {
        try { return v == null || v.isBlank() ? def : Integer.parseInt(v.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Не число: " + v); }
    }

    private static boolean optBool(String v, boolean def) {
        return v == null || v.isBlank() ? def
                : v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("да");
    }
}