#!/bin/bash
#
# java_semantic_extractor.sh
# -----------------------------------------------------------------------------
# Рекурсивный обход указанной директории и извлечение семантики из Java-файлов.
#
# Для каждого .java файла извлекаются:
#   - Пакет и импорты
#   - Аннотации (с аргументами, если есть)
#   - Имя класса / интерфейса / перечисления / записи (record) + extends/implements
#   - Поля (переменные класса) с типом и модификаторами
#   - Методы и конструкторы с аргументами, типом возвращаемого значения,
#     модификаторами и throws
#
# Использование:
#   ./java_semantic_extractor.sh <директория> [выходной_файл]
#
# Пример:
#   ./java_semantic_extractor.sh ./src/main/java > semantics.txt
#   ./java_semantic_extractor.sh ./project ./out/semantics.txt
#
# Принцип работы:
#   1) Посимвольный обход файла с учётом строковых/символьных литералов и
#      комментариев (строчные // и блочные /* */).
#   2) Отслеживание глубины фигурных скобок и КОНТЕКСТА каждой открытой { }:
#        - "class"  — тело класса/интерфейса/enum/record
#        - "method" — тело метода/конструктора/инициализатора
#        - "block"  — управляющая конструкция (if/for/while/try/...)
#      Объявления извлекаются ТОЛЬКО на верхнем уровне и внутри контекста
#      "class". Таким образом, тела методов и блоки кода не порождают
#      ложных «полей» и «методов».
#   3) Аннотации, стоящие на отдельной строке перед объявлением,
#      автоматически присоединяются к нему (т.к. накопление буфера
#      идёт до точки с запятой или открывающей скобки).
#
# Зависимости: bash, find, awk (mawk/gawk — используются только базовые фичи)
# -----------------------------------------------------------------------------

set -u

# --- Проверка аргументов -----------------------------------------------------
if [ $# -lt 1 ] || [ $# -gt 2 ]; then
    echo "Использование: $0 <директория> [выходной_файл]" >&2
    exit 1
fi

SRC_DIR="$1"
OUT_FILE="${2:-/dev/stdout}"

if [ ! -d "$SRC_DIR" ]; then
    echo "Ошибка: директория '$SRC_DIR' не найдена" >&2
    exit 1
fi

exec >"$OUT_FILE"

print_sep() {
    printf '%*s\n' 80 '' | tr ' ' '='
}

# --- AWK-парсер: посимвольный обход с контекстным стеком скобок -------------
parse_java='
BEGIN {
    depth = 0           # текущая глубина { }
    paren = 0           # текущая глубина ( )
    in_str = 0          # внутри строкового литерала "..."
    in_char = 0         # внутри символьного литерала '"'"'...'"'"'
    in_block_cmt = 0    # внутри /* ... */
    buf = ""            # накапливаемый текст объявления
    # stack_ctx[1..depth] — контекст каждой открытой {
}

function trim(x) {
    gsub(/^[ \t\n\r]+/, "", x)
    sub(/[ \t\n\r]+$/, "", x)
    gsub(/[ \t]+/, " ", x)
    return x
}

# Пропускает сбалансированные угловые скобки <...> в начале строки.
# Учитывает вложенность <> и круглые скобки () внутри (для аннотаций на
# параметрах типа, например <@Nullable T>).
function skip_generics(s,    gdepth, pdepth, i, c, n) {
    if (substr(s, 1, 1) != "<") return s
    gdepth = 0
    pdepth = 0
    n = length(s)
    for (i = 1; i <= n; i++) {
        c = substr(s, i, 1)
        if (c == "(") pdepth++
        else if (c == ")") { if (pdepth > 0) pdepth-- }
        else if (pdepth == 0) {
            if (c == "<") gdepth++
            else if (c == ">") {
                gdepth--
                if (gdepth == 0) return substr(s, i + 1)
            }
        }
    }
    return s   # на случай несбалансированности — возвращаем как есть
}

# Определить контекст открывающей скобки по накопленному буферу
function brace_context(b,    bb) {
    bb = trim(b)
    if (bb ~ /(class|interface|enum|record|@interface)[ \t]+[A-Za-z_]/) return "class"
    if (bb ~ /\)/) return "method"        # была закрывающая скобка параметров → метод
    if (bb == "") return "block"          # пусто → static/instance init block или анонимный
    return "block"                        # if/for/while/try/switch/...
}

# Истинно, если текущий контекст позволяет извлекать объявления
function in_class_context(    top) {
    if (depth == 0) return 1
    top = stack_ctx[depth]
    return (top == "class")
}

# Обработать накопленный буфер как объявление
function emit_decl(b,    s) {
    s = trim(b)
    if (s == "") return
    classify(s)
}

# --- Классификация объявления ----------------------------------------------
function classify(piece,    clean) {
    if (piece == "") return

    # 1) Пакет
    if (piece ~ /^package[ \t]+/) {
        sub(/^package[ \t]+/, "", piece)
        print "PACKAGE: " trim(piece)
        return
    }
    # 2) Импорт
    if (piece ~ /^import[ \t]+/) {
        sub(/^import[ \t]+(static[ \t]+)?/, "", piece)
        print "IMPORT: " trim(piece)
        return
    }

    # Убираем аннотации, запоминая их в ANN_BUF
    clean = strip_annotations(piece)
    if (clean == "") return

    # 3) Тип: class / interface / enum / record / @interface
    if (clean ~ /(class|interface|enum|record|@interface)[ \t]+[A-Za-z_]/) {
        extract_type(clean)
        return
    }
    # 4) Метод или поле?
    #    В сигнатуре метода НЕТ знака "=" до скобок (). Если "=" встречается
    #    раньше "(", то это поле с инициализатором (например,
    #    "Map<K,V> x = new HashMap<>()"), и его нельзя путать с методом.
    sig = clean
    if (match(clean, /=/)) {
        sig = substr(clean, 1, RSTART - 1)
    }
    if (sig ~ /\(/) {
        extract_method(sig)
        return
    }
    # 5) Поле
    extract_field(clean)
}

# Извлекает аннотации из начала объявления, возвращает остаток.
# Аннотации складываются в глобальную ANN_BUF.
function strip_annotations(s,    found, ann_name, after, ann_args) {
    found = ""
    while (match(s, /@[A-Za-z_][A-Za-z0-9_.]*/)) {
        ann_name = substr(s, RSTART, RLENGTH)
        after = substr(s, RSTART + RLENGTH)
        ann_args = ""
        # Скобки с аргументами аннотации ( ... ) — в т.ч. многострочные,
        # но на этом этапе буфер уже склеен, так что достаточно жадного \(...\)
        if (match(after, /^[ \t]*\([^)]*\)/)) {
            ann_args = substr(after, RSTART, RLENGTH)
            after = substr(after, RSTART + RLENGTH)
        }
        found = found ann_name ann_args " "
        s = substr(s, 1, RSTART - 1) after
    }
    ANN_BUF = trim(found)
    return trim(s)
}

function extract_type(s,    mods, kw, name) {
    mods = ""
    while (s ~ /^(public|private|protected|static|final|abstract|sealed|non-sealed|strictfp|default)[ \t]+/) {
        match(s, /^(public|private|protected|static|final|abstract|sealed|non-sealed|strictfp|default)[ \t]+/)
        mods = mods substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    }
    if (match(s, /^(class|interface|enum|record|@interface)[ \t]+/)) {
        kw = substr(s, RSTART, RLENGTH)
        sub(/[ \t]+$/, "", kw)
        s = substr(s, RSTART + RLENGTH)
    } else {
        return
    }
    if (match(s, /^[A-Za-z_][A-Za-z0-9_]*/)) {
        name = substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    } else {
        name = "<неизвестно>"
    }

    # Пропускаем generic-параметры класса <T extends Comparable<T>>, чтобы
    # не спутать "extends" внутри угловых скобок с наследованием класса.
    if (substr(s, 1, 1) == "<") {
        s = skip_generics(s)
    }

    print ""
    print "TYPE: " kw " " name
    if (mods != "")    print "  MODIFIERS: " trim(mods)
    if (ANN_BUF != "") print "  ANNOTATIONS: " ANN_BUF

    if (kw == "record" && match(s, /\([^)]*\)/)) {
        print "  COMPONENTS: " substr(s, RSTART, RLENGTH)
    }

    if (match(s, /extends[ \t]+/)) {
        tail = substr(s, RSTART + RLENGTH)
        if (match(tail, /[ \t]+implements[ \t]+/)) {
            ext = substr(tail, 1, RSTART - 1)
        } else if (match(tail, /[ \t]*{/)) {
            ext = substr(tail, 1, RSTART - 1)
        } else {
            ext = tail
        }
        print "  EXTENDS: " trim(ext)
    }
    if (match(s, /implements[ \t]+/)) {
        tail = substr(s, RSTART + RLENGTH)
        if (match(tail, /[ \t]*{/)) {
            impl = substr(tail, 1, RSTART - 1)
        } else {
            impl = tail
        }
        print "  IMPLEMENTS: " trim(impl)
    }
}

function extract_method(s,    mods, params, s_before, s_after, name, ret) {
    mods = ""
    while (s ~ /^(public|private|protected|static|final|abstract|synchronized|native|strictfp|default)[ \t]+/) {
        match(s, /^(public|private|protected|static|final|abstract|synchronized|native|strictfp|default)[ \t]+/)
        mods = mods substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    }

    if (!match(s, /\([^)]*\)/)) return
    params = substr(s, RSTART, RLENGTH)
    s_before = substr(s, 1, RSTART - 1)
    s_after  = substr(s, RSTART + RLENGTH)

    name = ""
    if (match(s_before, /[A-Za-z_][A-Za-z0-9_]*[ \t]*$/)) {
        name = substr(s_before, RSTART, RLENGTH)
        gsub(/[ \t]+$/, "", name)
        s_before = substr(s_before, 1, RSTART - 1)
    }

    ret = trim(s_before)

    print ""
    if (ret == "" && name != "") {
        print "CONSTRUCTOR: " name params
    } else {
        if (ret == "") ret = "<неизвестно>"
        print "METHOD: " ret " " name params
    }
    if (mods != "")    print "  MODIFIERS: " trim(mods)
    if (ANN_BUF != "") print "  ANNOTATIONS: " ANN_BUF

    if (match(s_after, /throws[ \t]+/)) {
        tail = substr(s_after, RSTART + RLENGTH)
        # обрежем до конца строки/фигурной скобки
        if (match(tail, /[ \t]*$/)) {
            tail = substr(tail, 1, RSTART - 1)
        }
        print "  THROWS: " trim(tail)
    }
}

function extract_field(s,    mods, name, type_part) {
    if (s == "") return
    if (s ~ /^[ \t]*[{}]/) return

    mods = ""
    while (s ~ /^(public|private|protected|static|final|transient|volatile|default)[ \t]+/) {
        match(s, /^(public|private|protected|static|final|transient|volatile|default)[ \t]+/)
        mods = mods substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    }
    s = trim(s)
    if (s == "") return

    # Отрезаем инициализатор
    if (match(s, /=/)) {
        s = substr(s, 1, RSTART - 1)
    }
    s = trim(s)
    if (s == "") return

    # Имя — последнее слово (с возможными [] перед/после)
    name = ""
    type_part = ""
    if (match(s, /[A-Za-z_][A-Za-z0-9_]*[ \t]*$/)) {
        name = substr(s, RSTART, RLENGTH)
        type_part = trim(substr(s, 1, RSTART - 1))
    }

    if (name == "" || type_part == "") return
    # Отсекаем явный мусор: control-flow keywords и пр.
    if (type_part ~ /^(return|if|for|while|switch|case|break|continue|new|throw|try|catch|finally|do|else|assert|yield|this|super)$/) return
    if (name ~ /^(return|if|for|while|switch|case|break|continue|new|throw|try|catch|finally|do|else|assert|yield|this|super)$/) return

    print "FIELD: " type_part " " name
    if (mods != "")    print "  MODIFIERS: " trim(mods)
    if (ANN_BUF != "") print "  ANNOTATIONS: " ANN_BUF
}

# --- Посимвольная обработка входного потока --------------------------------
{
    line = $0
    n = length(line)
    for (i = 1; i <= n; i++) {
        c = substr(line, i, 1)
        c2 = substr(line, i + 1, 1)

        # Блочный комментарий
        if (in_block_cmt) {
            if (c == "*" && c2 == "/") {
                in_block_cmt = 0
                i++
            }
            continue
        }
        # Строчный комментарий
        if (c == "/" && c2 == "/") {
            break  # дальше до конца строки — комментарий
        }
        # Начало блочного комментария
        if (c == "/" && c2 == "*") {
            in_block_cmt = 1
            i++
            continue
        }
        # Внутри строкового литерала
        if (in_str) {
            buf = buf c
            if (c == "\\") {
                buf = buf c2
                i++
                continue
            }
            if (c == "\"") in_str = 0
            continue
        }
        # Внутри символьного литерала
        if (in_char) {
            buf = buf c
            if (c == "\\") {
                buf = buf c2
                i++
                continue
            }
            if (c == "'"'"'") in_char = 0
            continue
        }
        # Открытие строкового литерала
        if (c == "\"") { in_str = 1; buf = buf c; continue }
        # Открытие символьного литерала
        if (c == "'"'"'") { in_char = 1; buf = buf c; continue }

        # Отслеживание круглых скобок
        if (c == "(") { paren++; buf = buf c; continue }
        if (c == ")") { if (paren > 0) paren--; buf = buf c; continue }

        # Открывающая фигурная скобка
        if (c == "{") {
            # Скобка внутри () — это инициализатор массива в аннотации и т.п.,
            # не тело класса/метода. Игнорируем для учёта глубины.
            if (paren > 0) { buf = buf c; continue }
            ctx = brace_context(buf)
            if (in_class_context()) {
                emit_decl(buf)
            }
            buf = ""
            depth++
            stack_ctx[depth] = ctx
            continue
        }
        # Закрывающая фигурная скобка
        if (c == "}") {
            if (paren > 0) { buf = buf c; continue }
            if (depth > 0) {
                delete stack_ctx[depth]
                depth--
            }
            buf = ""   # отбрасываем содержимое закрываемого блока
            continue
        }
        # Точка с запятой — конец объявления
        if (c == ";") {
            if (in_class_context() && paren == 0) {
                emit_decl(buf)
            }
            buf = ""
            continue
        }
        # Прочие символы
        buf = buf c
    }
    # Перевод строки превращаем в пробел (продолжение объявления)
    if (buf != "" && substr(buf, length(buf)) != " ") buf = buf " "
}

END {
    # Если что-то осталось в буфере (нет ; в конце) — обрабатываем
    if (buf != "" && in_class_context()) emit_decl(buf)
}
'

# --- Основной цикл обхода ----------------------------------------------------
total_files=0

print_sep
echo "Семантический разбор Java-файлов"
echo "Корневая директория: $SRC_DIR"
echo "Дата запуска:        $(date '+%Y-%m-%d %H:%M:%S')"
print_sep

while IFS= read -r file; do
    [ -z "$file" ] && continue
    total_files=$((total_files + 1))

    print_sep
    echo "ФАЙЛ: $file"
    print_sep

    awk "$parse_java" "$file"

    echo ""

done < <(find "$SRC_DIR" -type f -name '*.java' | sort)

print_sep
echo "ГОТОВО. Обработано Java-файлов: $total_files"
print_sep
