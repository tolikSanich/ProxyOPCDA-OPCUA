package com.opcproxy.opcda.discovery;

import com.opcproxy.opcda.async.OpcDaExecutorService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jinterop.dcom.core.JISession;
import org.openscada.opc.lib.list.Categories;
import org.openscada.opc.lib.list.Category;
import org.openscada.opc.dcom.list.ClassDetails;   // ФИКС B: правильный пакет
import org.openscada.opc.lib.list.ServerList;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Поиск OPC DA-серверов на удалённом хосте (ТЗ 4.2 §3.3, И-04: OpcEnum-first).
 *
 * Цепочка AUTO: OPCENUM (полный список по категориям CATID) -> WMI (по префиксам).
 * REGISTRY — заглушка до подтверждения API IJIWinReg (запрос отправлен).
 *
 * Безопасность (И-04/E-11): пароль WMI — ТОЛЬКО stdin (PSCredential);
 * command line и env для пароля запрещены. Хост/логин — через env.
 * Все вызовы — исключительно через OpcDaExecutorService (никогда из UI-потока,
 * никогда не ForkJoinPool — исправление эскиза ТЗ 4.1 §4.8).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpcDaDiscoveryService {


    /** Слот фоновой задачи discovery в executor'е (подключения — положительные id). */
    private static final long DISCOVERY_TASK_KEY = -999L;
    /**
     * Категории OPC DA-СЕРВЕРОВ (из подтверждённого Categories.java).
     * Ревизия-1 хардкодила GUID'ы с ошибкой (63D5F433/…7871FE4 — не существуют);
     * теперь только константы библиотеки. DA-категории не включают XML-DA —
     * фильтр «только DA» получается автоматически.
     */
    private static final Category[] DA_CATEGORIES = {
            Categories.OPCDAServer10, Categories.OPCDAServer20, Categories.OPCDAServer30
    };

    @Value("${app.os.family:windows}")
    private String osFamily;
    @Value("${app.opcda.discovery.method:auto}")
    private String method;
    @Value("${app.opcda.discovery.prog-id-prefixes:OPC.,InSAT.,arOPC.,opcserversim.,Matrikon.,Kepware.}")
    private String progIdPrefixes;
    @Value("${app.opcda.discovery.wmi-timeout-ms:10000}")
    private long wmiTimeoutMs;

    private final AtomicBoolean discoveryRunning =
            new AtomicBoolean(false);

    private final OpcDaExecutorService executor;

    /** Мини-пул DNS-резолва (Virtual) — изоляция зависаний getCanonicalHostName. */
    private final ExecutorService dnsExecutor = Executors.newVirtualThreadPerTaskExecutor();
    // ------------------------------------------------------------------
    // Этап 4-фикс A: PowerShell не в PATH / отсутствует — проходим по кандидатам.
    // Кандидаты покрывают: PATH (powershell), System32, 32-битную Java на x64
    // (редирект файловой системы ведёт System32 -> SysWOW64, поэтому оба пути),
    // и PowerShell 7 (pwsh), где CIM тоже есть.
    // ------------------------------------------------------------------
    private static final String[] POWERSHELL_CANDIDATES = {
            "powershell",
            "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
            "C:\\Windows\\SysWOW64\\WindowsPowerShell\\v1.0\\powershell.exe",
            "pwsh"
    };

    private volatile boolean powershellMissingWarned;

    private volatile PowershellInfo powershellInfo;

    /** Резолв PowerShell: команда + мажорная версия (выбор CIM/WMI-ветки для Win7). */
    private record PowershellInfo(String command, int majorVersion) {}

    private PowershellInfo resolvePowershell() {
        PowershellInfo info = powershellInfo;
        if (info != null) return info;
        for (String candidate : POWERSHELL_CANDIDATES) {
            try {
                // Проба + версия одним вызовом; PS 1.0 не имеет $PSVersionTable -> считаем 2
                Process p = new ProcessBuilder(candidate, "-NoProfile", "-NonInteractive",
                        "-Command",
                        "if ($PSVersionTable) { $PSVersionTable.PSVersion.Major } else { 2 }")
                        .start();
                if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    String out = new String(p.getInputStream().readAllBytes(),
                            StandardCharsets.UTF_8).trim();
                    int major;
                    try { major = Integer.parseInt(out.split("\\D")[0]); }
                    catch (Exception e) { major = 2; }
                    info = new PowershellInfo(candidate, major);
                    powershellInfo = info;
                    log.info("PowerShell resolved: {} (v{}.x) -> WMI-ветка: {}",
                            candidate, major, major >= 3 ? "CIM/DCOM" : "Get-WmiObject");
                    return info;
                }
                p.destroyForcibly();
            } catch (Exception ignore) {
                // кандидат недоступен (не в PATH / файла нет) — следующий
            }
        }
        if (!powershellMissingWarned) {
            powershellMissingWarned = true;
            log.warn("PowerShell не найден (кандидаты: {}) — WMI-discovery отключён. "
                    + "Основной метод OpcEnum работает без него.", Arrays.toString(POWERSHELL_CANDIDATES));
        }
        return null;
    }
    // ------------------------------------------------------------------
    // Публичный API
    // ------------------------------------------------------------------

    /** Асинхронный поиск (UI вызывает только этот метод; T-08).
     *  ФИКС: одна попытка одновременно — иначе параллельные DCOM-сессии OPCEnum
     *  (в логе шли 4 шт. concurrently) + шторм health-check'ов. */
    public CompletableFuture<List<OpcServerDescriptor>> discoverAsync(
            String host, String username, String password, String domain) {
        if (!"windows".equalsIgnoreCase(osFamily)) {
            // T-18: пустой список + WARN — семантика сохранена; в текст добавлен
            // путь обхода, чтобы WARN в логе был не «просто запретом»
            log.warn("OPC DA discovery отключён на этой ОС (app.os.family={}, T-18). "
                            + "Подключения настраиваются вручную в формате ProgID\\\\{{CLSID}} "
                            + "(И-18) или импортируются из CSV (Import/Export).",
                    osFamily);
            return CompletableFuture.completedFuture(List.of());
        }

        if (!discoveryRunning.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Поиск уже выполняется — дождитесь завершения"));
        }

        return executor.submitBackground(DISCOVERY_TASK_KEY, "discovery", () -> {
            try {
                return discover(host, username, password, domain);
            } finally {
                discoveryRunning.set(false);   // сброс по ФАКТИЧЕСКОМУ завершению задачи
            }
        });
    }

    /** Асинхронный резолв домена хоста: DNS (бюджет 3 c) -> WMI -> empty (T-10). */
    public CompletableFuture<Optional<String>> resolveDomainAsync(String host) {
        if (!"windows".equalsIgnoreCase(osFamily) || host == null || host.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return executor.submitBackground(DISCOVERY_TASK_KEY, "resolve-domain",
                () -> resolveDomain(host.trim()));
    }

    // ------------------------------------------------------------------
    // Диспетчеризация методов
    // ------------------------------------------------------------------

    private List<OpcServerDescriptor> discover(String host, String user, String pass, String domain) {
        try {
            List<OpcServerDescriptor> r = switch (resolveMethod()) {
                case OPCENUM -> discoverViaOpcEnum(host, user, pass, domain);
                case REGISTRY -> discoverViaRegistry(host, user, pass, domain);
                case WMI -> discoverViaWmi(host, user, pass, domain);
                case AUTO -> tryAll(host, user, pass, domain);
            };
            log.info("Discovery '{}': {} server(s) via {}", host, r.size(), resolveMethod());
            return r;
        } catch (Exception e) {
            log.error("Discovery failed for {}: {}", host, e.getMessage());
            return List.of();
        }
    }

    /** AUTO: OpcEnum -> WMI (до первого непустого; Registry встанет в цепочку после подтверждения API). */
    private List<OpcServerDescriptor> tryAll(String host, String user, String pass, String domain) {
        List<OpcServerDescriptor> r = discoverViaOpcEnum(host, user, pass, domain);
        if (!r.isEmpty()) return r;
        r = discoverViaRegistry(host, user, pass, domain);
        if (!r.isEmpty()) return r;
        return discoverViaWmi(host, user, pass, domain);
    }

    private DiscoveryMethod resolveMethod() {
        return "auto".equalsIgnoreCase(method)
                ? DiscoveryMethod.AUTO
                : DiscoveryMethod.valueOf(method.toUpperCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------
    // Метод 1 (основной): OpcEnum / IOPCServerList — полный список по CATID
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Метод 1 (основной): OpcEnum / IOPCServerList
    // ------------------------------------------------------------------

    /**
     * Основной метод: IOPCServerList (OPCEnum).
     * ФИКС-1: required = new Category[0] (НЕ null) — в стеке Utgard есть
     * чтение required.length без guard (NPE из лога 27.09, 11:36).
     * ФИКС-2: обходим listServersWithDetails (баг: CLSID -> getCLSIDFromProgID);
     * сами listServers() -> getDetailsByClsId().
     */
    private List<OpcServerDescriptor> discoverViaOpcEnum(String host, String user, String pass, String domain) {
        JISession session = null;
        try {
            session = JISession.createSession(domain, user, pass);
            // Session security — тем же глобальным ключом, что и подключение (app.opcda.session-security).
            // Хардкод true ломал активацию OpcEnum (0x80010111) на тех же хостах,
            // где sign/seal не работает и для самого сервера DA.
            session.useSessionSecurity(Boolean.getBoolean("app.opcda.session-security"));
            session.useNTLMv2(true);
            session.setGlobalSocketTimeout(Integer.getInteger("rpc.socketTimeout", 15000));

            ServerList list = new ServerList(session, host);

            Map<String, OpcServerDescriptor> byKey = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Category cat : DA_CATEGORIES) {
                for (String clsidRaw : list.listServers(new Category[]{cat}, new Category[0])) {
                    String clsid = stripBraces(clsidRaw);
                    if (clsid == null) continue;
                    String progId, desc;
                    try {
                        ClassDetails d = list.getDetailsByClsId(clsid);
                        progId = d.getProgId();
                        desc = d.getDescription();
                    } catch (Exception perServer) {
                        // Детали недоступны (права/версия сервера) — не теряем сам сервер:
                        // показываем CLSID как имя, пользователь опознает по списку §7 ТЗ.
                        log.debug("getDetails failed for CLSID {}: {}", clsid, perServer.getMessage());
                        progId = null; desc = null;
                    }
                    String key = clsid;
                    String label = progId != null && !progId.isBlank() ? progId : clsid;
                    byKey.putIfAbsent(key, new OpcServerDescriptor(label, clsid, desc));
                }
            }
            return byKey.values().stream()
                    .sorted(Comparator.comparing(OpcServerDescriptor::progId, String.CASE_INSENSITIVE_ORDER))
                    .toList();
        } catch (Exception e) {
            log.debug("OpcEnum discovery failed for {}: {} ({})", host,
                    e.getMessage(), e.getClass().getSimpleName());
            return List.of();
        } finally {
            if (session != null) {
                try { JISession.destroySession(session); }
                catch (Exception ignore) { /* уже разрушена */ }
            }
        }
    }
    // ------------------------------------------------------------------
    // Метод 2: Registry — ЗАГЛУШКА до подтверждения IJIWinReg (запрос отправлен)
    // ------------------------------------------------------------------

    private List<OpcServerDescriptor> discoverViaRegistry(String host, String user, String pass, String domain) {
        // Требует winreg_Enumerate* (листинг IJIWinReg не предоставлен — правило №5).
        // OpcEnum ставится вместе с OPC Core Components на любом хосте с DA-серверами,
        // поэтому заглушка не блокирует функциональность.
        log.debug("Registry discovery: not implemented (pending IJIWinReg API confirmation)");
        return List.of();
    }

    // ------------------------------------------------------------------
    // Метод 3 (fallback): WMI через PowerShell, DCOM-транспорт, пароль через stdin
    // ------------------------------------------------------------------

    private List<OpcServerDescriptor> discoverViaWmi(String host, String user, String pass, String domain) {
        String wql = wqlPrefixFilter();
        if (wql == null) return List.of();
        PowershellInfo ps = resolvePowershell();
        if (ps == null) return List.of();

        // ФИКС loopback: -ComputerName 127.0.0.1 + явный -Credential запрещён Windows
        // (обратная петля) -> exit 2 из лога. Локально опрашиваем без сессии/кредов.
        boolean local = isLocalHost(host);
        String script = local
                ? (ps.majorVersion() >= 3 ? localWmiCim(wql) : localWmiLegacy(wql))
                : (ps.majorVersion() >= 3 ? wmiScriptCim(wql) : wmiScriptLegacy(wql));
        try {
            ProcessBuilder pb = new ProcessBuilder(ps.command(), "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-Command", script);
            // stderr -> stdout: exit!=0 теперь с текстом ошибки (диагностика exit=2)
            pb.redirectErrorStream(true);
            if (!local) {
                pb.environment().put("TARGET_HOST", host);
                if (user != null && !user.isBlank()) pb.environment().put("TARGET_USER", user);
            }

            Process p = pb.start();
            if (!local && pass != null && !pass.isBlank()) {
                p.getOutputStream().write(pass.getBytes(StandardCharsets.UTF_8));
            }
            p.getOutputStream().close();

            if (!p.waitFor(wmiTimeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                log.warn("WMI discovery timeout ({} ms) for {}", wmiTimeoutMs, host);
                return List.of();
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.exitValue() != 0) {
                // Диагностика вместо слепого exit-кода: первая строка ошибки PS
                String firstErr = out.lines().filter(s -> !s.isBlank()).findFirst().orElse("нет вывода");
                log.warn("WMI discovery exit={} for {}: {}", p.exitValue(), host, firstErr);
                return List.of();
            }
            return parseWmiPipeFormat(out);
        } catch (Exception e) {
            log.debug("WMI discovery failed for {}: {}", host, e.getMessage());
            return List.of();
        }
    }

    /** Локальный CIM (PS>=3): без -ComputerName/-Credential — права процесса. */
    private String localWmiCim(String wql) {
        return """
                $ErrorActionPreference='Stop'
                Get-CimInstance -ClassName Win32_ClassicCOMClassSetting -Filter '%s' |
                  ForEach-Object { if($_.ProgId){ '{0}|{1}|{2}' -f $_.ProgId,$_.ComponentId,$_.Description } }
                """.formatted(wql);
    }

    /** Локальный WMI (PS 2.0/Win7). */
    private String localWmiLegacy(String wql) {
        return """
                $ErrorActionPreference='Stop'
                Get-WmiObject -Class Win32_ClassicCOMClassSetting -Filter '%s' |
                  ForEach-Object { if($_.ProgId){ '{0}|{1}|{2}' -f $_.ProgId,$_.ComponentId,$_.Description } }
                """.formatted(wql);
    }

    private boolean isLocalHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1")) return true;
        try {
            java.net.InetAddress a = java.net.InetAddress.getByName(host);
            return a.isLoopbackAddress()
                    || java.net.NetworkInterface.getByInetAddress(a) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** PS >= 3 (Win8+): CIM-командлеты, транспорт DCOM (135/RPC — WinRM не нужен). */
    private String wmiScriptCim(String wql) {
        return """
                $ErrorActionPreference='Stop'
                $plain=[Console]::In.ReadToEnd()
                try {
                  $cred=$null
                  if(-not [string]::IsNullOrWhiteSpace($plain)) {
                    $sec=ConvertTo-SecureString $plain -AsPlainText -Force
                    $cred=New-Object System.Management.Automation.PSCredential($env:TARGET_USER,$sec)
                  }
                  $opt=New-CimSessionOption -Protocol Dcom
                  $s=New-CimSession -ComputerName $env:TARGET_HOST -Credential $cred -SessionOption $opt
                  Get-CimInstance -CimSession $s -ClassName Win32_ClassicCOMClassSetting -Filter '%s' |
                    ForEach-Object { if($_.ProgId){ '{0}|{1}|{2}' -f $_.ProgId,$_.ComponentId,$_.Description } }
                  Remove-CimSession $s
                } catch { exit 2 }
                """.formatted(wql);
    }

    /** PS 2.0 (Win7/2008R2): CIM-командлетов нет -> Get-WmiObject + splatting
     *  (-Credential подставляется ТОЛЬКО при наличии пароля: пустой $cred в
     *  позиционном вызове у PS2 падает). Пароль — по-прежнему stdin (E-11). */
    private String wmiScriptLegacy(String wql) {
        return """
                $ErrorActionPreference='Stop'
                $plain=[Console]::In.ReadToEnd()
                try {
                  $cred=$null
                  if(-not [string]::IsNullOrWhiteSpace($plain)) {
                    $sec=ConvertTo-SecureString $plain -AsPlainText -Force
                    $cred=New-Object System.Management.Automation.PSCredential($env:TARGET_USER,$sec)
                  }
                  $params=@{Class='Win32_ClassicCOMClassSetting';Filter='%s';ComputerName=$env:TARGET_HOST}
                  if($cred){ $params.Credential=$cred }
                  Get-WmiObject @params |
                    ForEach-Object { if($_.ProgId){ '{0}|{1}|{2}' -f $_.ProgId,$_.ComponentId,$_.Description } }
                } catch { exit 2 }
                """.formatted(wql);
    }
    /** "ProgId|ComponentId|Description" — по строке; описание может содержать '|'. */
    private List<OpcServerDescriptor> parseWmiPipeFormat(String out) {
        if (out == null || out.isBlank()) return List.of();
        Map<String, OpcServerDescriptor> byClsid = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String line : out.split("\\R")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\|", 3);
            String progId = parts[0];
            String clsid = parts.length > 1 ? stripBraces(parts[1]) : null;
            String desc  = parts.length > 2 && !"null".equals(parts[2]) ? parts[2] : null;
            if (progId != null && !progId.isBlank()) {
                byClsid.putIfAbsent(clsid != null ? clsid : progId,
                        new OpcServerDescriptor(progId, clsid, desc));
            }
        }
        return byClsid.values().stream()
                .sorted(Comparator.comparing(OpcServerDescriptor::progId, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /** WQL-фильтр по настраиваемым префиксам; префиксы санитизируются allow-list'ом. */
    private String wqlPrefixFilter() {
        String or = Arrays.stream(progIdPrefixes.split(","))
                .map(String::trim)
                .filter(p -> !p.isEmpty())
                .filter(p -> p.matches("[A-Za-z0-9._\\-]+"))       // инъекции в WQL исключены
                .map(p -> "ProgId LIKE '" + p + "%'")
                .collect(Collectors.joining(" OR "));
        return or.isEmpty() ? null : "(" + or + ")";
    }

    // ------------------------------------------------------------------
    // Резолв домена
    // ------------------------------------------------------------------

    private Optional<String> resolveDomain(String host) {
        // 1) DNS с бюджетом 3 c (риск ТЗ §12: getCanonicalHostName может виснуть)
        try {
            Future<String> f = dnsExecutor.submit(() ->
                    InetAddress.getByName(host).getCanonicalHostName());
            try {
                String canonical = f.get(3, TimeUnit.SECONDS);
                if (canonical != null && canonical.contains(".")) {
                    return Optional.of(canonical.substring(canonical.indexOf('.') + 1));
                }
            } catch (TimeoutException te) {
                f.cancel(true);
                log.debug("DNS lookup timeout for {}", host);
            }
        } catch (Exception e) {
            log.debug("DNS lookup failed for {}: {}", host, e.getMessage());
        }
        // 2) WMI-fallback без учётки (текущая учётка процесса) — обычно только для доменных хостов
        return resolveDomainViaWmi(host);
    }

    private Optional<String> resolveDomainViaWmi(String host) {
        PowershellInfo ps = resolvePowershell();
        if (ps == null) return Optional.empty();
        // Win7: без -Credential (текущая учётка); явный пароль здесь не запрашиваем —
        // домен по IP обычно резолвится DNS-веткой, WMI — вспомогательная
        String query = ps.majorVersion() >= 3
                ? "(Get-CimInstance -ClassName Win32_ComputerSystem -Property Domain "
                + "-ComputerName $env:TARGET_HOST).Domain"
                : "(Get-WmiObject -Class Win32_ComputerSystem "
                + "-ComputerName $env:TARGET_HOST).Domain";
        try {
            ProcessBuilder pb = new ProcessBuilder(ps.command(), "-NoProfile", "-NonInteractive",
                    "-Command", query);
            pb.environment().put("TARGET_HOST", host);
            Process p = pb.start();
            if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); return Optional.empty(); }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return (out.isEmpty() || "WORKGROUP".equalsIgnoreCase(out))
                    ? Optional.empty() : Optional.of(out);
        } catch (Exception e) {
            log.debug("WMI domain resolve failed for {}: {}", host, e.getMessage());
            return Optional.empty();
        }
    }


    /**
     * НЕПОДТВЕРЖДЕНО: геттеры ClassDetails.
     * Ожидание: getProgId() и getDescription() (структура CLASSDETAILS OPC: szProgId/szDescription).
     */
    // используются в discoverViaOpcEnum: d.getProgId(), d.getDescription()

    // ------------------------------------------------------------------

    private static String stripBraces(String s) {
        if (s == null) return null;
        String r = s.trim();
        if (r.startsWith("{")) r = r.substring(1);
        if (r.endsWith("}")) r = r.substring(0, r.length() - 1);
        return r.isBlank() ? null : r.toUpperCase(Locale.ROOT);
    }

    @PreDestroy
    public void shutdown() {
        dnsExecutor.shutdownNow();
    }

    public enum DiscoveryMethod { AUTO, OPCENUM, REGISTRY, WMI }

    /**
     * Дескриптор найденного сервера. combinedId() отдаёт формат стенда/И-18:
     * "OPC.OpcTestServer_x64.1\{F8582CF8-...}" — им заполняется progIdField,
     * OpcDaClient.connect() возьмёт из него CLSID (без SMB-резолва ProgID).
     */
    public record OpcServerDescriptor(String progId, String clsId, String description) {
        public String displayName() {
            String base = progId + (description != null && !description.isBlank()
                    ? " — " + description : "");
            return clsId != null ? base : base + " (без CLSID)";
        }
        public String combinedId() {
            return clsId != null ? progId + "\\{" + clsId + "}" : progId;
        }
    }
}