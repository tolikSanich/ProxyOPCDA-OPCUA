# =============================================================================
#  run-gateway.ps1 - Interactive launcher for OPC DA -> OPC UA Proxy Gateway
#  Uses JAVA_TOOL_OPTIONS to avoid PowerShell 5.1 stdout buffering bug.
#  ASCII only.
# =============================================================================

# ---------------- Global state ----------------
# ---------------- UTF-8 console setup (Windows) ----------------
# Приводим консоль Windows к UTF-8, чтобы русский текст от Java и Spring
# не превращался в кракозябры.
try {
    # 1) Переключаем кодовую страницу консоли на UTF-8 (65001)
    & chcp.com 65001 | Out-Null

    # 2) Кодировка вывода/ввода PowerShell
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
    [Console]::InputEncoding  = [System.Text.Encoding]::UTF8

    # 3) Кодировка потока вывода в pipeline PowerShell
    $OutputEncoding = [System.Text.Encoding]::UTF8

    # 4) Для PowerShell 7+ — дополнительно
    if ($PSVersionTable.PSVersion.Major -ge 7) {
        $PSDefaultParameterValues['Out-File:Encoding']    = 'utf8'
        $PSDefaultParameterValues['Set-Content:Encoding'] = 'utf8'
        $PSDefaultParameterValues['Add-Content:Encoding'] = 'utf8'
    }
} catch {
    Write-Host "[WARN] Не удалось переключить консоль на UTF-8: $_" -ForegroundColor Yellow
}

$Global:XMS_MB         = 1024
$Global:XMX_MB         = 4096
$Global:VT_PARALLELISM = 16
$Global:VT_MAXPOOL     = 64
$Global:VT_MINRUNNABLE = 8
$Global:CUSTOM_PARAMS  = @()

$Global:ScriptDir  = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$Global:ScriptArgs = $args

$Global:P = @{
    useg1gc        = "true"
    stringdedup    = "false"
    softref        = "50"
    maxgcpause     = "200"
    alwayspretouch = "false"
    oomdiag        = "true"
    encoding       = "true"
    addopens       = "true"
    ipv4           = "true"
    loglevel       = "INFO"
    profile        = "dev"
}

$Global:JavaToolOptionsValue = ""

# =============================================================================
# Hardware detection
# =============================================================================
function Get-RamMB {
    try {
        $cs = Get-CimInstance -ClassName Win32_ComputerSystem -ErrorAction Stop
        return [int]($cs.TotalPhysicalMemory / 1MB)
    } catch {
        try {
            $bytes = (Get-WmiObject Win32_ComputerSystem).TotalPhysicalMemory
            return [int]($bytes / 1MB)
        } catch { return 2048 }
    }
}

function Get-Cores {
    try {
        return (Get-CimInstance -ClassName Win32_ComputerSystem).NumberOfLogicalProcessors
    } catch { return 1 }
}

function Test-Java {
    $java = Get-Command java -ErrorAction SilentlyContinue
    if (-not $java) {
        Write-Host "[ERROR] Java not found in PATH. Install JDK 21+." -ForegroundColor Red
        exit 1
    }
    $raw = (& java -version 2>&1 | Select-Object -First 1)
    Write-Host "[INFO] Java: $raw"
    if ($raw -match '"(\d+)') {
        $major = [int]$Matches[1]
        if ($major -eq 1 -and $raw -match '"1\.(\d+)') { $major = [int]$Matches[1] }
        if ($major -lt 21) {
            Write-Host "[ERROR] Java 21+ required. Detected: $major." -ForegroundColor Red
            exit 1
        }
    }
}

function Set-Defaults {
    param([int]$RamMB, [int]$Cores)

    if     ($RamMB -lt 4096)  { $Global:XMS_MB = 512;  $Global:XMX_MB = 1024 }
    elseif ($RamMB -lt 8192)  { $Global:XMS_MB = 1024; $Global:XMX_MB = 2048 }
    elseif ($RamMB -lt 16384) { $Global:XMS_MB = 1024; $Global:XMX_MB = 4096 }
    else                       { $Global:XMS_MB = 2048; $Global:XMX_MB = 8192 }

    $par = $Cores * 2
    if ($par -lt 2)  { $par = 2 }
    if ($par -gt 16) { $par = 16 }
    $Global:VT_PARALLELISM = $par

    $max = $par * 4
    if ($max -lt 64) { $max = 64 }
    $Global:VT_MAXPOOL = $max

    $Global:VT_MINRUNNABLE = 8
}

# =============================================================================
# Build JAVA_OPTS (JVM flags only - no -jar!)
# =============================================================================
function Get-JavaOpts {
    $opts = @()
    $opts += "-Xms${Global:XMS_MB}m"
    $opts += "-Xmx${Global:XMX_MB}m"

    if ($Global:P.useg1gc        -eq "true") { $opts += "-XX:+UseG1GC" }
    if ($Global:P.stringdedup    -eq "true") { $opts += "-XX:+UseStringDeduplication" }
    if ($Global:P.alwayspretouch -eq "true") { $opts += "-XX:+AlwaysPreTouch" }

    $opts += "-XX:SoftRefLRUPolicyMSPerMB=$($Global:P.softref)"
    $opts += "-XX:MaxGCPauseMillis=$($Global:P.maxgcpause)"

    if ($Global:P.oomdiag -eq "true") {
        $opts += "-XX:+HeapDumpOnOutOfMemoryError"
        $opts += "-XX:+ExitOnOutOfMemoryError"
        $opts += "-XX:HeapDumpPath=./heapdump.hprof"
    }

    $opts += "-Djdk.virtualThreadScheduler.parallelism=${Global:VT_PARALLELISM}"
    $opts += "-Djdk.virtualThreadScheduler.maxPoolSize=${Global:VT_MAXPOOL}"
    $opts += "-Djdk.virtualThreadScheduler.minRunnable=${Global:VT_MINRUNNABLE}"

    if ($Global:P.encoding -eq "true") {
        $opts += "-Dfile.encoding=UTF-8"
        $opts += "-Dsun.stdout.encoding=UTF-8"
        $opts += "-Dsun.stderr.encoding=UTF-8"
    }

    if ($Global:P.addopens -eq "true") {
        $opts += "--add-opens=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED"
        $opts += "--add-opens=java.base/jdk.internal.org.objectweb.asm.tree=ALL-UNNAMED"
        $opts += "--add-opens=java.base/java.lang=ALL-UNNAMED"
        $opts += "--add-opens=java.base/java.io=ALL-UNNAMED"
        $opts += "--add-opens=java.base/java.util=ALL-UNNAMED"
        $opts += "--add-opens=java.base/java.net=ALL-UNNAMED"
    }

    if ($Global:P.ipv4 -eq "true") {
        $opts += "-Djava.net.preferIPv4Stack=true"
    }

    if ($Global:P.profile -and $Global:P.profile -ne "default") {
        $opts += "-Dspring.profiles.active=$($Global:P.profile)"
    }

    if ($Global:P.loglevel -and $Global:P.loglevel -ne "default") {
        $opts += "-Dlogging.level.root=$($Global:P.loglevel)"
        $opts += "-Dlogging.level.com.opcproxy=$($Global:P.loglevel)"
    }

    if ($env:JAVA_EXTRA_OPTS) {
        foreach ($extra in ($env:JAVA_EXTRA_OPTS -split '\s+')) {
            if ($extra.Trim()) { $opts += $extra.Trim() }
        }
    }

    foreach ($c in $Global:CUSTOM_PARAMS) { $opts += $c }

    return $opts
}

# =============================================================================
# Find JAR
# =============================================================================
function Find-Jar {
    if ($env:APP_JAR -and (Test-Path $env:APP_JAR)) { return $env:APP_JAR }

    $base = $Global:ScriptDir
    $patterns = @(
        (Join-Path $base "target\*-exec.jar"),
        (Join-Path $base "*.jar"),
        (Join-Path $base "opc-da-ua-gateway-*.jar")
    )
    foreach ($pattern in $patterns) {
        $found = Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($found) { return $found.FullName }
    }
    return $null
}

# =============================================================================
# Set JAVA_TOOL_OPTIONS in current process
# =============================================================================
function Set-JavaToolOptions {
    $opts = Get-JavaOpts
    $Global:JavaToolOptionsValue = ($opts -join ' ')
    $env:JAVA_TOOL_OPTIONS = $Global:JavaToolOptionsValue

    Write-Host ""
    Write-Host "[ENV] JAVA_TOOL_OPTIONS (process scope):" -ForegroundColor DarkGray
    Write-Host "      $($Global:JavaToolOptionsValue)" -ForegroundColor DarkGray
    Write-Host ""
}

# =============================================================================
# Start application (SIMPLIFIED - only -jar and app args on command line)
# =============================================================================
function Start-App {
    $jar = Find-Jar
    if (-not $jar) {
        Write-Host "[ERROR] JAR not found. Set `$env:APP_JAR = '.\app.jar'" -ForegroundColor Red
        Write-Host "        Script dir: $Global:ScriptDir"
        return $false
    }

    Set-JavaToolOptions

    $cmdline = "java -jar `"$jar`" $($Global:ScriptArgs -join ' ')"
    Write-Host "[RUN] $cmdline" -ForegroundColor Green
    Write-Host ""

    # Minimal args -> no PowerShell 5.1 splat-buffering issue.
    & java.exe -jar $jar @Global:ScriptArgs

    $rc = $LASTEXITCODE
    if ($rc -ne 0) {
        Write-Host ""
        Write-Host "[WARN] Application exited with code $rc." -ForegroundColor Yellow
        Read-Host "Press Enter to return to menu..."
        return $false
    }
    exit 0
}

# =============================================================================
# Bool toggler
# =============================================================================
function Toggle-Bool {
    param([string]$Key)
    if ($Global:P[$Key] -eq "true") { $Global:P[$Key] = "false" }
    else                            { $Global:P[$Key] = "true" }
}

# =============================================================================
# Summary
# =============================================================================
function Show-Summary {
    param([int]$RamMB, [int]$Cores)

    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host "  Detected configuration" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host ("  {0,-22} {1}" -f "OS:",            "windows")
    Write-Host ("  {0,-22} {1}" -f "RAM:",           "$RamMB MB")
    Write-Host ("  {0,-22} {1}" -f "Logical CPU:",   "$Cores")
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host "  Optimal JVM parameters" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host ("  {0,-42} {1}" -f "-Xms",                        "${Global:XMS_MB}m")
    Write-Host ("  {0,-42} {1}" -f "-Xmx",                        "${Global:XMX_MB}m")
    Write-Host ("  {0,-42} {1}" -f "-XX:+UseG1GC",                $Global:P.useg1gc)
    Write-Host ("  {0,-42} {1}" -f "-XX:+UseStringDeduplication", $Global:P.stringdedup)
    Write-Host ("  {0,-42} {1}" -f "-XX:SoftRefLRUPolicyMSPerMB", $Global:P.softref)
    Write-Host ("  {0,-42} {1}" -f "-XX:MaxGCPauseMillis",       $Global:P.maxgcpause)
    Write-Host ("  {0,-42} {1}" -f "-XX:+AlwaysPreTouch",        $Global:P.alwayspretouch)
    Write-Host ("  {0,-42} {1}" -f "OOM diagnostics",            $Global:P.oomdiag)
    Write-Host ("  {0,-42} {1}" -f "VT parallelism",             $Global:VT_PARALLELISM)
    Write-Host ("  {0,-42} {1}" -f "VT maxPoolSize",             $Global:VT_MAXPOOL)
    Write-Host ("  {0,-42} {1}" -f "VT minRunnable",             $Global:VT_MINRUNNABLE)
    Write-Host ("  {0,-42} {1}" -f "UTF-8 flags",                $Global:P.encoding)
    Write-Host ("  {0,-42} {1}" -f "--add-opens",                $Global:P.addopens)
    Write-Host ("  {0,-42} {1}" -f "-Djava.net.preferIPv4Stack", $Global:P.ipv4)
    Write-Host ("  {0,-42} {1}" -f "Spring profile",             $Global:P.profile)
    Write-Host ("  {0,-42} {1}" -f "Log level",                  $Global:P.loglevel)
    Write-Host "============================================================" -ForegroundColor Cyan
}

# =============================================================================
# Interactive menu
# =============================================================================
function Show-Menu {
    param([int]$RamMB, [int]$Cores)

    while ($true) {
        Clear-Host
        Show-Summary -RamMB $RamMB -Cores $Cores
        Write-Host ""
        Write-Host "  Parameters menu (enter number to edit):" -ForegroundColor Yellow
        Write-Host ""
        Write-Host ("   1) -Xms                                   [{0}m]" -f $Global:XMS_MB)
        Write-Host ("   2) -Xmx                                   [{0}m]" -f $Global:XMX_MB)
        Write-Host ("   3) -XX:+UseG1GC                           [{0}]" -f $Global:P.useg1gc)
        Write-Host ("   4) -XX:+UseStringDeduplication            [{0}]" -f $Global:P.stringdedup)
        Write-Host ("   5) -XX:SoftRefLRUPolicyMSPerMB            [{0}]" -f $Global:P.softref)
        Write-Host ("   6) -XX:MaxGCPauseMillis                   [{0}]" -f $Global:P.maxgcpause)
        Write-Host ("   7) -XX:+AlwaysPreTouch                    [{0}]" -f $Global:P.alwayspretouch)
        Write-Host ("   8) OOM diagnostics                        [{0}]" -f $Global:P.oomdiag)
        Write-Host ("   9) VT parallelism                         [{0}]" -f $Global:VT_PARALLELISM)
        Write-Host ("  10) VT maxPoolSize                         [{0}]" -f $Global:VT_MAXPOOL)
        Write-Host ("  11) VT minRunnable                         [{0}]" -f $Global:VT_MINRUNNABLE)
        Write-Host ("  12) UTF-8 encoding flags                   [{0}]" -f $Global:P.encoding)
        Write-Host ("  13) --add-opens (bundle)                   [{0}]" -f $Global:P.addopens)
        Write-Host ("  14) -Djava.net.preferIPv4Stack             [{0}]" -f $Global:P.ipv4)
        Write-Host ("  15) Spring profile                         [{0}]" -f $Global:P.profile)
        Write-Host ("  16) Log level (root+com.opcproxy)          [{0}]" -f $Global:P.loglevel)
        Write-Host "   C) Custom parameter..."
        Write-Host "   S) Show JAVA_TOOL_OPTIONS value"
        Write-Host "   P) Persist JAVA_TOOL_OPTIONS to User env (affects ALL java apps!)"
        Write-Host "   X) Clear persisted JAVA_TOOL_OPTIONS"
        Write-Host "   R) Run application"
        Write-Host "   E) Exit"
        Write-Host ""

        $choice = Read-Host "Choice"

        switch ($choice) {
            "1" { $v = Read-Host "  New -Xms (MB)"
                  if ($v -match '^\d+$') { $Global:XMS_MB = [int]$v } else { Write-Host "Invalid" -ForegroundColor Red } }
            "2" { $v = Read-Host "  New -Xmx (MB)"
                  if ($v -match '^\d+$') { $Global:XMX_MB = [int]$v } else { Write-Host "Invalid" -ForegroundColor Red } }
            "3"  { Toggle-Bool "useg1gc" }
            "4"  { Toggle-Bool "stringdedup" }
            "5"  { $v = Read-Host "  New SoftRefLRUPolicyMSPerMB"; if ($v -match '^\d+$') { $Global:P.softref = $v } }
            "6"  { $v = Read-Host "  New MaxGCPauseMillis"; if ($v -match '^\d+$') { $Global:P.maxgcpause = $v } }
            "7"  { Toggle-Bool "alwayspretouch" }
            "8"  { Toggle-Bool "oomdiag" }
            "9"  { $v = Read-Host "  New VT parallelism";       if ($v -match '^\d+$') { $Global:VT_PARALLELISM = [int]$v } }
            "10" { $v = Read-Host "  New VT maxPoolSize";       if ($v -match '^\d+$') { $Global:VT_MAXPOOL = [int]$v } }
            "11" { $v = Read-Host "  New VT minRunnable";       if ($v -match '^\d+$') { $Global:VT_MINRUNNABLE = [int]$v } }
            "12" { Toggle-Bool "encoding" }
            "13" { Toggle-Bool "addopens" }
            "14" { Toggle-Bool "ipv4" }
            "15" { $v = Read-Host "  Spring profile (dev/prod/default)"
                   if ($v -match '^(dev|prod|default)$') { $Global:P.profile = $v } else { Write-Host "Invalid" -ForegroundColor Red } }
            "16" { $v = Read-Host "  Log level (TRACE/DEBUG/INFO/WARN/ERROR/default)"
                   if ($v -match '^(TRACE|DEBUG|INFO|WARN|ERROR|default)$') { $Global:P.loglevel = $v } else { Write-Host "Invalid" -ForegroundColor Red } }
            "C"  { $v = Read-Host "  Custom parameter"; if ($v) { $Global:CUSTOM_PARAMS += $v } }
            "c"  { $v = Read-Host "  Custom parameter"; if ($v) { $Global:CUSTOM_PARAMS += $v } }
            "S"  { $opts = Get-JavaOpts
                   Write-Host ""
                   Write-Host ("JAVA_TOOL_OPTIONS=" + ($opts -join ' ')) -ForegroundColor Cyan
                   Write-Host ""
                   Write-Host "Command line will be: java -jar <JAR> [app args]" }
            "s"  { $opts = Get-JavaOpts
                   Write-Host ""
                   Write-Host ("JAVA_TOOL_OPTIONS=" + ($opts -join ' ')) -ForegroundColor Cyan }
            "P"  { Set-JavaToolOptions
                   [Environment]::SetEnvironmentVariable('JAVA_TOOL_OPTIONS', $Global:JavaToolOptionsValue, 'User')
                   Write-Host ""
                   Write-Host "  -> Saved to User environment." -ForegroundColor Yellow
                   Write-Host "     This affects ALL Java apps in future sessions." -ForegroundColor Yellow
                   Write-Host "     Restart PowerShell to apply, or run: `$env:JAVA_TOOL_OPTIONS = '$($Global:JavaToolOptionsValue)'" }
            "p"  { Set-JavaToolOptions
                   [Environment]::SetEnvironmentVariable('JAVA_TOOL_OPTIONS', $Global:JavaToolOptionsValue, 'User')
                   Write-Host "  -> Saved to User environment." -ForegroundColor Yellow }
            "X"  { [Environment]::SetEnvironmentVariable('JAVA_TOOL_OPTIONS', $null, 'User')
                   Remove-Item env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue
                   Write-Host "  -> Cleared from User env and current session." }
            "x"  { [Environment]::SetEnvironmentVariable('JAVA_TOOL_OPTIONS', $null, 'User')
                   Remove-Item env:JAVA_TOOL_OPTIONS -ErrorAction SilentlyContinue
                   Write-Host "  -> Cleared." }
            "R"  { if (Start-App) { return } }
            "r"  { if (Start-App) { return } }
            "E"  { Write-Host "Bye."; exit 0 }
            "e"  { Write-Host "Bye."; exit 0 }
            default { Write-Host "  Unknown option." -ForegroundColor Red }
        }

        Write-Host ""
        Read-Host "Press Enter to continue..." | Out-Null
    }
}

# =============================================================================
# MAIN
# =============================================================================
function Main {
    Clear-Host
    Write-Host "OPC DA -> OPC UA Proxy Gateway - interactive launcher" -ForegroundColor Green
    Write-Host "Script dir: $Global:ScriptDir"
    Write-Host ""

    Test-Java

    $ram   = Get-RamMB
    $cores = Get-Cores
    Set-Defaults -RamMB $ram -Cores $cores

    Show-Summary -RamMB $ram -Cores $cores
    Write-Host ""
    Write-Host "  Apply these parameters automatically?" -ForegroundColor Yellow
    Write-Host "     [Y] yes, start now"
    Write-Host "     [n] no, open parameters editor"
    Write-Host "     [q] quit"
    Write-Host ""
    $answer = Read-Host "Your choice [Y/n/q]"

    switch -Regex ($answer) {
        "^(q|Q|quit|exit)$"  { Write-Host "Bye."; exit 0 }
        "^(y|Y|yes|YES|)$"   { Start-App | Out-Null }
        default              { Show-Menu -RamMB $ram -Cores $cores }
    }
}

Main