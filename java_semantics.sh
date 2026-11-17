#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────
#  java_semantics.sh — экстрактор семантики Java-кода
# ──────────────────────────────────────────────────────────────
#
#  Рекурсивно обходит каталог и для каждого *.java файла
#  формирует семантическую сводку:
#    • название класса / интерфейса / enum / record (+ extends/implements)
#    • аннотации (класса, полей, методов)
#    • переменные класса (поля / члены класса)
#    • методы и конструкторы с аргументами
#
#  Использование:
#    chmod +x java_semantics.sh
#    ./java_semantics.sh <каталог>            # печать на экран
#    ./java_semantics.sh <каталог> > report.txt
#
#  Зависимости: bash, awk, find, sort, date — есть в любой *nix-системе.

set -u   # обращение к неопределённой переменной = ошибка

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
    echo "Использование: $0 [каталог]"
    echo "  каталог — с чего начать рекурсивный обход (по умолч: текущий)"
    exit 0
fi

ROOT_DIR="${1:-.}"   # стартовый каталог: аргумент №1 или текущий

if [[ ! -d "$ROOT_DIR" ]]; then
    echo "Ошибка: каталог «$ROOT_DIR» не найден." >&2
    echo "Использование: $0 <каталог>" >&2
    exit 1
fi

ABS_ROOT="$(cd "$ROOT_DIR" && pwd)"

echo "╔══════════════════════════════════════════════════════════╗"
echo "║        СЕМАНТИЧЕСКИЙ АНАЛИЗ JAVA-ФАЙЛОВ                  ║"
echo "╚══════════════════════════════════════════════════════════╝"
echo "Корень обхода : $ABS_ROOT"
echo "Дата анализа  : $(date '+%Y-%m-%d %H:%M:%S')"
echo

file_count=0

# Обход: find печатает все *.java, sort упорядочивает, а
# подстановка процесса < <(...) запускает цикл БЕЗ подоболочки —
# счётчик file_count и другие переменные не теряются.
while IFS= read -r JAVA_FILE; do
    file_count=$((file_count + 1))

    echo "──────────────────────────────────────────────────────────"
    echo "ФАЙЛ: $JAVA_FILE"

    # ── парсер на awk: конечный автомат с учётом глубины {} ──
    awk '
        # ── утилиты ─────────────────────────────────────────
        # Маскируем строковые и символьные литералы («"..."» → «""»),
        # чтобы { } ( ) ; внутри них не ломали разбор.
        function mask_strings(s,   q, pat) {
            gsub(/"(\\.|[^"\\])*"/, "\"\"", s)          # строки
            q   = sprintf("%c", 39)                     # одинарная кавычка
            pat = q "(\\\\.|[^\\\\" q "])*" q           # литерал символа
            gsub(pat, "\"\"", s)
            return s
        }

        function trim(s) {
            sub(/^[ \t]+/, "", s)
            sub(/[ \t]+$/, "", s)
            return s
        }

        function occurrences(str, ch,   parts) {
            return split(str, parts, "[" ch "]") - 1
        }

        function parens_balanced(s) {
            return occurrences(s, "(") <= occurrences(s, ")")
        }

        # вывод буфера аннотаций с префиксом + очистка буфера
        function flush_annots(prefix,   i) {
            for (i = 1; i <= acount; i++)
                printf "%s%s\n", prefix, annots[i]
            acount = 0
        }

        # Число аргументов метода: сканируем посимвольно, запятые
        # считаем только на нулевой глубине <> и () — generics
        # вида Map<String, Integer> не раздувают счётчик.
        function args_count(sig,   i, n, ch, pd, start, fin, inside, commas, ang) {
            n = length(sig); pd = 0; start = 0; fin = 0
            for (i = 1; i <= n; i++) {
                ch = substr(sig, i, 1)
                if (ch == "(")      { pd++; if (start == 0) start = i }
                else if (ch == ")") { pd--; if (pd == 0) { fin = i; break } }
            }
            if (start == 0 || fin == 0) return -1
            inside = trim(substr(sig, start + 1, fin - start - 1))
            if (inside == "") return 0
            commas = 1; ang = 0; pd = 0
            n = length(inside)
            for (i = 1; i <= n; i++) {
                ch = substr(inside, i, 1)
                if      (ch == "<") ang++
                else if (ch == ">") ang--
                else if (ch == "(") pd++
                else if (ch == ")") pd--
                else if (ch == "," && ang <= 0 && pd <= 0) commas++
            }
            return commas
        }

        function print_method(line,   sig, n, tail) {
            sig = line
            sub(/[ \t]*\{?[ \t]*$/, "", sig)    # убрать «{» в конце
            sub(/[ \t]*;[ \t]*$/, "", sig)      # убрать «;» (interface)
            gsub(/[ \t]+/, " ", sig)
            n = args_count(sig)

            flush_annots("      аннотация : ")

            if (n < 0)       tail = ""
            else if (n == 0) tail = "   # без аргументов"
            else             tail = "   # аргументов: " n

            printf "    МЕТОД : %s%s\n", sig, tail
        }

        function print_field(line,   sig) {
            sig = line
            sub(/[ \t]*=.*$/, "", sig)          # отрезать инициализацию
            sub(/[ \t]*[,;][ \t]*$/, "", sig)   # убрать «,» или «;»
            sig = trim(sig)

            flush_annots("      аннотация : ")
            printf "    ПОЛЕ  : %s\n", sig
        }

        # присваивание в поле: «=» встречается раньше «(»
        function is_field_assignment(line,   eq, op) {
            eq = index(line, "=")
            op = index(line, "(")
            return (eq > 0 && (op == 0 || eq < op))
        }

        # пересчёт глубины фигурных скобок + выталкивание
        # из стека закрывшихся классов
        function update_depth(line,   i, n, chars, p) {
            p = mask_strings(line)
            n = split(p, chars, "")
            for (i = 1; i <= n; i++) {
                if      (chars[i] == "{") depth++
                else if (chars[i] == "}") depth--
            }
            while (clevel > 0 && depth < cstack[clevel]) clevel--
        }

        function current_class_depth() {
            return (clevel > 0) ? cstack[clevel] : -1
        }

        BEGIN {
            depth      = 0    # текущая глубина {}
            clevel     = 0    # вершина стека классов (вложенные!)
            acount     = 0    # буфер аннотаций
            pending    = ""   # накопитель многострочной сигнатуры
            in_comment = 0    # внутри блочного комментария
        }

        {
            raw  = trim($0)

            line = mask_strings($0)
            gsub(/\/\*.*\*\//, "", line)        # однострочные /* ... */
            sub(/\/\/.*$/, "", line)            # // комментарий
            line = trim(line)
        }

        # ── пропуски ─────────────────────────────────────────
        in_comment       { if (line ~ /\*\//) in_comment = 0; next }
        line ~ /^\/\*/   { in_comment = 1; next }
        line == ""       { next }

        # ── пакет и import ───────────────────────────────────
        line ~ /^package[ \t]/ { printf "ПАКЕТ: %s\n", raw; next }
        line ~ /^import[ \t]/  { next }

        # ── объявление типа: class | interface | enum | record
        line ~ /^((public|protected|private|abstract|final|static|sealed)[ \t]+)*(class|interface|enum|record)[ \t]/ || line ~ /^@interface[ \t]/ {
            sig = raw
            sub(/[ \t]*\{[ \t]*$/, "", sig)
            if (sig ~ /^@interface/) {
                sub(/^@interface[ \t]+/, "", sig)
                sig = "interface " sig "   (объявление аннотации)"
            }
            printf "\nКЛАСС : %s\n", sig
            flush_annots("  АННОТАЦИЯ КЛАССА: ")
            cstack[++clevel] = depth + 1
            estack[clevel]   = (sig ~ /(^|[ \t])enum[ \t]/) ? 1 : 0
            update_depth(line)
            next
        }

        # ── продолжение многострочной сигнатуры ──────────────
        pending != "" {
            pending = pending " " line
            if (parens_balanced(pending)) {
                print_method(pending)
                pending = ""
            }
            update_depth(line)
            next
        }

        # ── аннотации копим в буфер ──────────────────────────
        line ~ /^@/ {
            annots[++acount] = raw
            update_depth(line)
            next
        }

        # ── члены класса — только на глубине тела класса ─────
        current_class_depth() > 0 && depth == current_class_depth() {

            # константы enum: NEW(0), PAID(1);
            if (estack[clevel] && line ~ /^[A-ZА-Я0-9_$]/ && line !~ /[ \t]+[a-zA-Z_$]/) {
                sub(/\(.*/, "", line)
                sub(/[,;][ \t]*$/, "", line)
                flush_annots("      аннотация : ")
                printf "    КОНСТАНТА ENUM : %s\n", trim(line)
                update_depth(line)
                next
            }

            if (line ~ /\(/) {
                # исключаем управляющие конструкции и локальные new
                if (line !~ /^(if|for|while|switch|catch|return|new|throw|assert|do|else|synchronized)([^a-zA-Z0-9_]|$)/) {
                    if      (is_field_assignment(line)) print_field(line)
                    else if (parens_balanced(line))     print_method(line)
                    else                                pending = line
                }
            } else if (line ~ /[,;][ \t]*$/) {
                # переменная класса (объявление завершается «;» или «,»)
                print_field(line)
            }
        }

        # пересчёт глубины для всех строк, не ушедших в next
        { update_depth(line) }
    ' "$JAVA_FILE"

    echo

done < <(find "$ROOT_DIR" -type f -name "*.java" | sort)

echo "──────────────────────────────────────────────────────────"
echo "ИТОГО: проанализировано файлов: $file_count"

if [[ $file_count -eq 0 ]]; then
    echo "Подсказка: java-файлы не найдены — проверьте путь: $ABS_ROOT"
fi
