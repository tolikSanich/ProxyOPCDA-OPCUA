#!/usr/bin/env bash
# =============================================================================
#  run-gateway.sh — Интерактивный запуск OPC DA → OPC UA Proxy Gateway
#
#  Использует JAVA_TOOL_OPTIONS для передачи JVM-параметров, что даёт:
#    - единый источник конфигурации (Linux/macOS/Windows Git Bash);
#    - минимум аргументов в командной строке java (только -jar + app args);
#    - возможность персистентного сохранения через ~/.bashrc / ~/.zshrc.
#
#  Логика:
#    1. Определяет ОС, RAM, CPU.
#    2. Проверяет наличие Java 21+.
#    3. Рассчитывает оптимальные параметры JVM.
#    4. Спрашивает: применить автоматически?
#         Y / Enter → запускает
#         n         → интерактивное меню правки параметров
#         q         → выход
# =============================================================================
set -uo pipefail
# ---------- UTF-8 console setup ----------
# Git Bash по умолчанию часто использует CP1251/CP866.
# Переключаем консоль и локаль на UTF-8.
if [[ "${OSTYPE:-}" =~ (msys|cygwin|win32) ]]; then
    # 1) Кодовая страница консоли Windows → UTF-8
    if command -v chcp.com >/dev/null 2>&1; then
        chcp.com 65001 >/dev/null 2>&1 || true
    fi

    # 2) Локаль → UTF-8 (в Git Bash обычно есть en_US.UTF-8 и ru_RU.UTF-8)
    export LANG="${LANG:-en_US.UTF-8}"
    export LC_ALL="${LC_ALL:-en_US.UTF-8}"

    # 3) Кодировка терминала
    export TERM="${TERM:-xterm-256color}"
fi

# ---------- Глобальное состояние ----------
XMS_MB=1024
XMX_MB=4096
VT_PARALLELISM=16
VT_MAXPOOL=64
VT_MINRUNNABLE=8
CUSTOM_PARAMS=()

declare -A P
P[useg1gc]="true"
P[stringdedup]="false"
P[softref]="50"
P[maxgcpause]="200"
P[alwayspretouch]="false"
P[oomdiag]="true"
P[encoding]="true"
P[addopens]="true"
P[ipv4]="true"
P[loglevel]="INFO"
P[profile]="dev"

# ---------- Директория скрипта и аргументы ----------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT_ARGS=("$@")

JAVA_TOOL_OPTIONS_VALUE=""

# =============================================================================
# 1. Определение ОС
# =============================================================================
detect_os() {
    case "${OSTYPE:-}" in
        linux-gnu*)           echo "linux"   ;;
        darwin*)              echo "macos"   ;;
        msys*|cygwin*|win32*) echo "windows" ;;
        *)
            case "$(uname -s 2>/dev/null | tr '[:upper:]' '[:lower:]')" in
                linux*)  echo "linux"   ;;
                darwin*) echo "macos"   ;;
                mingw*|msys*|cygwin*) echo "windows" ;;
                *)       echo "unknown" ;;
            esac
            ;;
    esac
}

# =============================================================================
# 2. Определение RAM (МБ)
# =============================================================================
detect_ram_mb() {
    local ram_mb=0
    case "${OS_FAMILY}" in
        linux)
            if [[ -r /proc/meminfo ]]; then
                local kb
                kb=$(awk '/^MemTotal:/ {print $2}' /proc/meminfo)
                ram_mb=$(( kb / 1024 ))
            elif command -v free >/dev/null 2>&1; then
                ram_mb=$(free -m | awk '/^Mem:/{print $2}')
            fi
            ;;
        macos)
            local bytes
            bytes=$(sysctl -n hw.memsize 2>/dev/null || echo 0)
            ram_mb=$(( bytes / 1024 / 1024 ))
            ;;
        windows)
            if command -v powershell.exe >/dev/null 2>&1; then
                local bytes
                bytes=$(powershell.exe -NoProfile -Command \
                    "(Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory" \
                    2>/dev/null | tr -d '\r' | tr -d '[:space:]')
                [[ "${bytes}" =~ ^[0-9]+$ ]] && ram_mb=$(( bytes / 1024 / 1024 ))
            fi
            ;;
    esac
    (( ram_mb <= 0 )) && ram_mb=2048
    echo "${ram_mb}"
}

# =============================================================================
# 3. Определение количества ядер
# =============================================================================
detect_cores() {
    local cores=1
    case "${OS_FAMILY}" in
        linux|macos)
            if command -v nproc >/dev/null 2>&1; then
                cores=$(nproc)
            elif command -v sysctl >/dev/null 2>&1; then
                cores=$(sysctl -n hw.ncpu 2>/dev/null || echo 1)
            fi
            ;;
        windows)
            if command -v nproc >/dev/null 2>&1; then
                cores=$(nproc)
            elif command -v powershell.exe >/dev/null 2>&1; then
                cores=$(powershell.exe -NoProfile -Command \
                    "(Get-CimInstance Win32_ComputerSystem).NumberOfLogicalProcessors" \
                    2>/dev/null | tr -d '\r' | tr -d '[:space:]')
            fi
            ;;
    esac
    [[ "${cores}" =~ ^[0-9]+$ ]] || cores=1
    echo "${cores}"
}

# =============================================================================
# 4. Проверка Java
# =============================================================================
check_java() {
    if ! command -v java >/dev/null 2>&1; then
        echo "[ERROR] Java не найдена в PATH. Установите JDK 21+." >&2
        exit 1
    fi
    local raw major
    raw=$(java -version 2>&1 | head -n1)
    major=$(echo "${raw}" | grep -oE '"[0-9]+' | head -n1 | tr -d '"')
    if [[ "${major}" == "1" ]]; then
        major=$(echo "${raw}" | grep -oE '"1\.[0-9]+' | head -n1 | cut -d. -f2)
    fi
    major=${major:-0}
    echo "[INFO] Java: ${raw}"
    if (( major < 21 )); then
        echo "[ERROR] Требуется Java 21+. Обнаружена версия ${major}." >&2
        exit 1
    fi
}

# =============================================================================
# 5. Расчёт оптимальных параметров
# =============================================================================
compute_defaults() {
    local ram=${TOTAL_RAM_MB}

    # ---- Heap ----
    if   (( ram < 4096 ));  then XMS_MB=512;  XMX_MB=1024
    elif (( ram < 8192 ));  then XMS_MB=1024; XMX_MB=2048
    elif (( ram < 16384 )); then XMS_MB=1024; XMX_MB=4096
    else                         XMS_MB=2048; XMX_MB=8192
    fi

    # ---- Виртуальные потоки ----
    local par=$(( CPU_CORES * 2 ))
    (( par < 2  )) && par=2
    (( par > 16 )) && par=16
    VT_PARALLELISM="${par}"

    VT_MAXPOOL=$(( VT_PARALLELISM * 4 ))
    (( VT_MAXPOOL < 64 )) && VT_MAXPOOL=64

    VT_MINRUNNABLE=8
}

# =============================================================================
# 6. Сборка списка JVM-опций (массив)
# =============================================================================
build_java_opts() {
    JAVA_OPTS=()
    JAVA_OPTS+=("-Xms${XMS_MB}m")
    JAVA_OPTS+=("-Xmx${XMX_MB}m")

    [[ "${P[useg1gc]}"        == "true" ]] && JAVA_OPTS+=("-XX:+UseG1GC")
    [[ "${P[stringdedup]}"    == "true" ]] && JAVA_OPTS+=("-XX:+UseStringDeduplication")
    [[ "${P[alwayspretouch]}" == "true" ]] && JAVA_OPTS+=("-XX:+AlwaysPreTouch")

    JAVA_OPTS+=("-XX:SoftRefLRUPolicyMSPerMB=${P[softref]}")
    JAVA_OPTS+=("-XX:MaxGCPauseMillis=${P[maxgcpause]}")

    if [[ "${P[oomdiag]}" == "true" ]]; then
        JAVA_OPTS+=("-XX:+HeapDumpOnOutOfMemoryError")
        JAVA_OPTS+=("-XX:+ExitOnOutOfMemoryError")
        JAVA_OPTS+=("-XX:HeapDumpPath=./heapdump.hprof")
    fi

    JAVA_OPTS+=("-Djdk.virtualThreadScheduler.parallelism=${VT_PARALLELISM}")
    JAVA_OPTS+=("-Djdk.virtualThreadScheduler.maxPoolSize=${VT_MAXPOOL}")
    JAVA_OPTS+=("-Djdk.virtualThreadScheduler.minRunnable=${VT_MINRUNNABLE}")

    if [[ "${P[encoding]}" == "true" ]]; then
        JAVA_OPTS+=("-Dfile.encoding=UTF-8")
        JAVA_OPTS+=("-Dsun.stdout.encoding=UTF-8")
        JAVA_OPTS+=("-Dsun.stderr.encoding=UTF-8")
    fi

    if [[ "${P[addopens]}" == "true" ]]; then
        JAVA_OPTS+=("--add-opens=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED")
        JAVA_OPTS+=("--add-opens=java.base/jdk.internal.org.objectweb.asm.tree=ALL-UNNAMED")
        JAVA_OPTS+=("--add-opens=java.base/java.lang=ALL-UNNAMED")
        JAVA_OPTS+=("--add-opens=java.base/java.io=ALL-UNNAMED")
        JAVA_OPTS+=("--add-opens=java.base/java.util=ALL-UNNAMED")
        JAVA_OPTS+=("--add-opens=java.base/java.net=ALL-UNNAMED")
    fi

    [[ "${P[ipv4]}" == "true" ]] && JAVA_OPTS+=("-Djava.net.preferIPv4Stack=true")

    if [[ -n "${P[profile]}" && "${P[profile]}" != "default" ]]; then
        JAVA_OPTS+=("-Dspring.profiles.active=${P[profile]}")
    fi

    if [[ -n "${P[loglevel]}" && "${P[loglevel]}" != "default" ]]; then
        JAVA_OPTS+=("-Dlogging.level.root=${P[loglevel]}")
        JAVA_OPTS+=("-Dlogging.level.com.opcproxy=${P[loglevel]}")
    fi

    if [[ -n "${JAVA_EXTRA_OPTS:-}" ]]; then
        # shellcheck disable=SC2206
        for w in ${JAVA_EXTRA_OPTS}; do
            [[ -n "${w}" ]] && JAVA_OPTS+=("${w}")
        done
    fi

    for c in "${CUSTOM_PARAMS[@]}"; do
        JAVA_OPTS+=("${c}")
    done
}

# =============================================================================
# 7. Поиск JAR
# =============================================================================
find_jar() {
    if [[ -n "${APP_JAR:-}" && -f "${APP_JAR}" ]]; then
        echo "${APP_JAR}"; return 0
    fi
    local base="${SCRIPT_DIR}"
    for c in "${base}"/target/*-exec.jar "${base}"/*.jar "${base}"/opc-da-ua-gateway-*.jar; do
        if [[ -f "${c}" ]]; then
            echo "${c}"; return 0
        fi
    done
    return 1
}

# =============================================================================
# 8. Установка JAVA_TOOL_OPTIONS в текущую сессию
# =============================================================================
set_java_tool_options() {
    build_java_opts
    JAVA_TOOL_OPTIONS_VALUE="${JAVA_OPTS[*]}"
    export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS_VALUE}"

    echo ""
    echo "[ENV] JAVA_TOOL_OPTIONS (process scope):"
    echo "      ${JAVA_TOOL_OPTIONS_VALUE}"
    echo ""
}

# =============================================================================
# 9. Печать сводки
# =============================================================================
print_summary() {
    echo ""
    echo "════════════════════════════════════════════════════════════"
    echo "  Обнаруженная конфигурация"
    echo "════════════════════════════════════════════════════════════"
    printf "  %-22s %s\n" "ОС:"                "${OS_FAMILY}"
    printf "  %-22s %s\n" "RAM:"               "${TOTAL_RAM_MB} МБ"
    printf "  %-22s %s\n" "Логических CPU:"    "${CPU_CORES}"
    echo "════════════════════════════════════════════════════════════"
    echo "  Оптимальные параметры JVM"
    echo "════════════════════════════════════════════════════════════"
    printf "  %-42s %s\n" "-Xms"                              "${XMS_MB}m"
    printf "  %-42s %s\n" "-Xmx"                              "${XMX_MB}m"
    printf "  %-42s %s\n" "-XX:+UseG1GC"                      "${P[useg1gc]}"
    printf "  %-42s %s\n" "-XX:+UseStringDeduplication"       "${P[stringdedup]}"
    printf "  %-42s %s\n" "-XX:SoftRefLRUPolicyMSPerMB"       "${P[softref]}"
    printf "  %-42s %s\n" "-XX:MaxGCPauseMillis"              "${P[maxgcpause]}"
    printf "  %-42s %s\n" "-XX:+AlwaysPreTouch"               "${P[alwayspretouch]}"
    printf "  %-42s %s\n" "OOM-диагностика"                   "${P[oomdiag]}"
    printf "  %-42s %s\n" "VT parallelism"                    "${VT_PARALLELISM}"
    printf "  %-42s %s\n" "VT maxPoolSize"                    "${VT_MAXPOOL}"
    printf "  %-42s %s\n" "VT minRunnable"                    "${VT_MINRUNNABLE}"
    printf "  %-42s %s\n" "UTF-8 флаги"                       "${P[encoding]}"
    printf "  %-42s %s\n" "--add-opens"                       "${P[addopens]}"
    printf "  %-42s %s\n" "-Djava.net.preferIPv4Stack"        "${P[ipv4]}"
    printf "  %-42s %s\n" "Spring profile"                    "${P[profile]}"
    printf "  %-42s %s\n" "Log level"                         "${P[loglevel]}"
    echo "════════════════════════════════════════════════════════════"
}

# =============================================================================
# 10. Запуск приложения
# =============================================================================
run_app() {
    local jar
    if ! jar=$(find_jar); then
        echo "[ERROR] JAR-файл не найден."
        echo "        Укажите явно: APP_JAR=./target/app-exec.jar $0"
        echo "        Script dir:   ${SCRIPT_DIR}"
        return 1
    fi

    set_java_tool_options

    echo "[RUN] java -jar ${jar} ${SCRIPT_ARGS[*]:-}"
    echo ""

    # Минимум аргументов → без проблем с буферизацией; параметры — через env.
    java -jar "${jar}" "${SCRIPT_ARGS[@]:-}"

    local rc=$?
    if (( rc != 0 )); then
        echo ""
        echo "[WARN] Приложение завершилось с кодом ${rc}."
        read -rp "Нажмите Enter для возврата в меню..." _
        return 1
    fi
    exit 0
}

# =============================================================================
# 11. Переключатель boolean
# =============================================================================
toggle_bool() {
    local key="$1"
    if [[ "${P[$key]}" == "true" ]]; then P[$key]="false"; else P[$key]="true"; fi
}

# =============================================================================
# 12. Интерактивное меню
# =============================================================================
menu() {
    while true; do
        clear 2>/dev/null || true
        print_summary
        echo ""
        echo "  Меню параметров (введите номер для правки):"
        echo ""
        printf "   1) -Xms                                   [%sm]\n"          "${XMS_MB}"
        printf "   2) -Xmx                                   [%sm]\n"          "${XMX_MB}"
        printf "   3) -XX:+UseG1GC                           [%s]\n"          "${P[useg1gc]}"
        printf "   4) -XX:+UseStringDeduplication            [%s]\n"          "${P[stringdedup]}"
        printf "   5) -XX:SoftRefLRUPolicyMSPerMB            [%s]\n"          "${P[softref]}"
        printf "   6) -XX:MaxGCPauseMillis                   [%s]\n"          "${P[maxgcpause]}"
        printf "   7) -XX:+AlwaysPreTouch                    [%s]\n"          "${P[alwayspretouch]}"
        printf "   8) OOM-диагностика                        [%s]\n"          "${P[oomdiag]}"
        printf "   9) VT parallelism                         [%s]\n"          "${VT_PARALLELISM}"
        printf "  10) VT maxPoolSize                         [%s]\n"          "${VT_MAXPOOL}"
        printf "  11) VT minRunnable                         [%s]\n"          "${VT_MINRUNNABLE}"
        printf "  12) UTF-8 флаги кодировки                  [%s]\n"          "${P[encoding]}"
        printf "  13) --add-opens (bundle)                   [%s]\n"          "${P[addopens]}"
        printf "  14) -Djava.net.preferIPv4Stack             [%s]\n"          "${P[ipv4]}"
        printf "  15) Spring profile                         [%s]\n"          "${P[profile]}"
        printf "  16) Log level (root+com.opcproxy)          [%s]\n"          "${P[loglevel]}"
        echo "   C) Свой параметр…"
        echo "   S) Показать JAVA_TOOL_OPTIONS"
        echo "   P) Сохранить JAVA_TOOL_OPTIONS в ~/.bashrc (или ~/.zshrc)"
        echo "   X) Удалить сохранённый JAVA_TOOL_OPTIONS"
        echo "   R) Запустить программу"
        echo "   E) Выход"
        echo ""
        read -rp "Выбор: " choice

        case "${choice}" in
            1)  read -rp "  Новое -Xms (МБ): " v
                [[ "${v}" =~ ^[0-9]+$ ]] && XMS_MB="${v}" && echo "  → -Xms${XMS_MB}m" || echo "  Некорректное значение" ;;
            2)  read -rp "  Новое -Xmx (МБ): " v
                [[ "${v}" =~ ^[0-9]+$ ]] && XMX_MB="${v}" && echo "  → -Xmx${XMX_MB}m" || echo "  Некорректное значение" ;;
            3)  toggle_bool useg1gc           && echo "  → -XX:+UseG1GC = ${P[useg1gc]}" ;;
            4)  toggle_bool stringdedup       && echo "  → -XX:+UseStringDeduplication = ${P[stringdedup]}" ;;
            5)  read -rp "  Новое SoftRefLRUPolicyMSPerMB: " v
                [[ "${v}" =~ ^[0-9]+$ ]] && P[softref]="${v}" ;;
            6)  read -rp "  Новое MaxGCPauseMillis: " v
                [[ "${v}" =~ ^[0-9]+$ ]] && P[maxgcpause]="${v}" ;;
            7)  toggle_bool alwayspretouch    && echo "  → -XX:+AlwaysPreTouch = ${P[alwayspretouch]}" ;;
            8)  toggle_bool oomdiag           && echo "  → OOM-диагностика = ${P[oomdiag]}" ;;
            9)  read -rp "  Новое VT parallelism: " v
                [[ "${v}" =~ ^[0-9]+$ ]] && VT_PARALLELISM="${v}" ;;
            10) read -rp "  Новое VT maxPoolSize: " v
                [[ "${v}" =~ ^[0-9]+$ ]] && VT_MAXPOOL="${v}" ;;
            11) read -rp "  Новое VT minRunnable: " v
                [[ "${v}" =~ ^[0-9]+$ ]] && VT_MINRUNNABLE="${v}" ;;
            12) toggle_bool encoding          && echo "  → UTF-8 флаги = ${P[encoding]}" ;;
            13) toggle_bool addopens          && echo "  → --add-opens = ${P[addopens]}" ;;
            14) toggle_bool ipv4              && echo "  → preferIPv4Stack = ${P[ipv4]}" ;;
            15) read -rp "  Spring profile (dev/prod/default): " v
                if [[ "${v}" =~ ^(dev|prod|default)$ ]]; then P[profile]="${v}"; echo "  → profile = ${v}"; else echo "  Некорректное значение"; fi ;;
            16) read -rp "  Log level (TRACE/DEBUG/INFO/WARN/ERROR/default): " v
                if [[ "${v}" =~ ^(TRACE|DEBUG|INFO|WARN|ERROR|default)$ ]]; then P[loglevel]="${v}"; echo "  → log level = ${v}"; else echo "  Некорректное значение"; fi ;;
            C|c) read -rp "  Свой параметр (полная строка, напр. -Dfoo=bar): " v
                 [[ -n "${v}" ]] && CUSTOM_PARAMS+=("${v}") && echo "  → добавлено: ${v}" ;;
            S|s) build_java_opts
                 echo ""
                 echo "JAVA_TOOL_OPTIONS=${JAVA_OPTS[*]}"
                 echo "" ;;
            P|p) build_java_opts
                 local rc_file
                 case "${SHELL:-}" in
                    *zsh) rc_file="$HOME/.zshrc" ;;
                    *)    rc_file="$HOME/.bashrc" ;;
                 esac
                 local export_line="export JAVA_TOOL_OPTIONS=\"${JAVA_OPTS[*]}\""
                 # Удаляем старую строку, если была
                 if [[ -f "${rc_file}" ]]; then
                     grep -v '^export JAVA_TOOL_OPTIONS=' "${rc_file}" > "${rc_file}.tmp" || true
                     mv "${rc_file}.tmp" "${rc_file}"
                 fi
                 echo "" >> "${rc_file}"
                 echo "# Added by run-gateway.sh on $(date '+%Y-%m-%d %H:%M:%S')" >> "${rc_file}"
                 echo "${export_line}" >> "${rc_file}"
                 echo "  → Сохранено в ${rc_file}"
                 echo "     Применится в новых сессиях. Для текущей: source ${rc_file}"
                 echo "     ⚠ ВНИМАНИЕ: влияет на ВСЕ Java-приложения в будущих сессиях!" ;;
            X|x) local rc_file
                 case "${SHELL:-}" in
                    *zsh) rc_file="$HOME/.zshrc" ;;
                    *)    rc_file="$HOME/.bashrc" ;;
                 esac
                 if [[ -f "${rc_file}" ]]; then
                     grep -v '^export JAVA_TOOL_OPTIONS=' "${rc_file}" \
                         | grep -v '^# Added by run-gateway.sh' > "${rc_file}.tmp" || true
                     mv "${rc_file}.tmp" "${rc_file}"
                     echo "  → Удалено из ${rc_file}"
                 else
                     echo "  Файл ${rc_file} не найден."
                 fi
                 unset JAVA_TOOL_OPTIONS
                 echo "  → Также очищено в текущей сессии." ;;
            R|r) run_app; return ;;
            E|e|exit|EXIT) echo "Выход."; exit 0 ;;
            *) echo "  Неизвестный выбор." ;;
        esac

        echo ""
        read -rp "Нажмите Enter для продолжения..." _
    done
}

# =============================================================================
# MAIN
# =============================================================================
main() {
    clear 2>/dev/null || true

    OS_FAMILY=$(detect_os)
    TOTAL_RAM_MB=$(detect_ram_mb)
    CPU_CORES=$(detect_cores)

    check_java
    compute_defaults

    print_summary
    echo ""
    echo "  Применить эти параметры автоматически?"
    echo "     [Y] да, запустить с ними"
    echo "     [n] нет, перейти к правке параметров"
    echo "     [q] выйти"
    echo ""
    read -rp "Ваш выбор [Y/n/q]: " answer

    case "${answer:-y}" in
        q|Q|quit|exit) echo "Выход."; exit 0 ;;
        y|Y|yes|YES|"") run_app ;;
        *)              menu ;;
    esac
}

main "$@"