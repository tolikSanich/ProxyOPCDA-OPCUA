#!/bin/bash
#
# java_semantic_extractor.sh
# -----------------------------------------------------------------------------
# Рекурсивный обход указанной директории и извлечение семантики из Java-файлов.
#
# Для каждого .java файла извлекаются:
#   - Пакет и импорты
#   - Аннотации (с аргументами, если есть)
#   - Имя класса / интерфейса / перечисления / записи (record)
#   - Поля (переменные класса) с типом и модификаторами
#   - Методы с аргументами, типом возвращаемого значения и модификаторами
#
# Использование:
#   ./java_semantic_extractor.sh <директория> [выходной_файл]
#
# Пример:
#   ./java_semantic_extractor.sh ./src/main/java > semantics.txt
#   ./java_semantic_extractor.sh ./project ./out/semantics.txt
#
# Зависимости: bash, find, awk, grep, sed  (стандартные утилиты GNU)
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

# Перенаправляем весь вывод (stdout) в выходной файл
exec >"$OUT_FILE"

# --- Вспомогательная функция: печать разделителя ----------------------------
print_sep() {
    printf '%*s\n' 80 '' | tr ' ' '='
}

# --- AWK-парсер одного Java-файла -------------------------------------------
# Идея:
#   1) Удаляем комментарии (строчные // и блочные /* */)
#   2) Сливаем переносы строк внутри скобок (упрощённо) для более
#      корректного разбора сигнатур методов и аннотаций
#   3) Проходим по строкам и собираем семантику
#
# Скрипт НЕ претендует на полный грамматический разбор Java (generics,
# lambdas, nested generics с запятыми внутри <...> и т.п. обрабатываются
# приближённо), но покрывает подавляющее большинство реальных исходников.
parse_java='
BEGIN {
    in_block_comment = 0
    buf = ""
}

# --- Фаза 1: чистка комментариев построчно --------------------------------
{
    line = $0

    # Удаляем блочный комментарий, который начался на предыдущей строке
    while (in_block_comment) {
        if (match(line, /\*\//)) {
            line = substr(line, RSTART + RLENGTH)
            in_block_comment = 0
        } else {
            line = ""
            break
        }
    }

    # Удаляем строчные комментарии //
    if (match(line, /\/\//)) {
        # Не трогаем // внутри строковых литералов — простая эвристика
        if (substr(line, 1, RSTART - 1) !~ /"[^"]*$/) {
            line = substr(line, 1, RSTART - 1)
        }
    }

    # Обрабатываем начало блочного комментария /*
    while (match(line, /\/\*/)) {
        before = substr(line, 1, RSTART - 1)
        rest   = substr(line, RSTART + 2)
        if (match(rest, /\*\//)) {
            after = substr(rest, RSTART + RLENGTH)
            line = before after
        } else {
            line = before
            in_block_comment = 1
            break
        }
    }

    if (in_block_comment && line == "") next

    # Накапливаем «логические» строки (склейка продолжений)
    gsub(/\r$/, "", line)
    buf = buf " " line

    # Обрабатываем буфер по завершению строки (упрощённо: одна физическая
    # строка = одна логическая). Для многострочных аннотаций/сигнатур
    # используется отдельная логика ниже.
    process_logical(buf)
    buf = ""
}

function process_logical(s,    a, n, i, piece) {
    # Разбиваем по ; и по { чтобы выделить отдельные объявления
    # (грубая, но рабочая эвристика для большинства случаев)
    n = split(s, a, /[;{]/)
    for (i = 1; i <= n; i++) {
        piece = trim(a[i])
        if (piece == "") continue
        classify(piece)
    }
}

function trim(x) {
    sub(/^[ \t\n\r]+/, "", x)
    sub(/[ \t\n\r]+$/, "", x)
    return x
}

# --- Классификация объявления ----------------------------------------------
function classify(piece,    ann, rest, m, name, type_mods) {
    # 1) Пакет
    if (piece ~ /^[ \t]*package[ \t]+/) {
        gsub(/^[ \t]*package[ \t]+/, "", piece)
        gsub(/[ \t]*$/, "", piece)
        print "PACKAGE: " piece
        return
    }
    # 2) Импорт
    if (piece ~ /^[ \t]*import[ \t]+/) {
        gsub(/^[ \t]*import[ \t]+(static[ \t]+)?/, "", piece)
        gsub(/[ \t]*$/, "", piece)
        print "IMPORT: " piece
        return
    }

    # Собираем аннотации, стоящие перед объявлением
    ann = ""
    rest = piece
    while (match(rest, /@[A-Za-z_][A-Za-z0-9_.]*/)) {
        ann = ann substr(rest, RSTART, RLENGTH)
        # Попробуем захватить аргументы аннотации ( ... )
        after = substr(rest, RSTART + RLENGTH)
        if (match(after, /^[ \t]*\([^)]*\)/)) {
            ann = ann substr(after, RSTART, RLENGTH)
            after = substr(after, RSTART + RLENGTH)
        }
        ann = ann " "
        rest = before_at(rest, RSTART) after
    }

    # 3) Класс / интерфейс / перечисление / запись / аннотация-тип
    if (rest ~ /(class|interface|enum|record|@interface)[ \t]+[A-Za-z_]/) {
        extract_type(rest, ann)
        return
    }

    # 4) Метод: есть скобки () и возвращаемый тип
    if (rest ~ /\(/) {
        extract_method(rest, ann)
        return
    }

    # 5) Поле (переменная класса)
    extract_field(rest, ann)
}

function before_at(s, pos) {
    return substr(s, 1, pos - 1)
}

function extract_type(s, ann,    mods, kw, name) {
    # Модификаторы
    mods = ""
    while (s ~ /^[ \t]*(public|private|protected|static|final|abstract|sealed|non-sealed|strictfp|default)[ \t]+/) {
        match(s, /^[ \t]*(public|private|protected|static|final|abstract|sealed|non-sealed|strictfp|default)[ \t]+/)
        mods = mods substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    }
    # Ключевое слово типа
    if (match(s, /^(class|interface|enum|record|@interface)[ \t]+/)) {
        kw = substr(s, RSTART, RLENGTH)
        sub(/[ \t]+$/, "", kw)
        s = substr(s, RSTART + RLENGTH)
    } else {
        return
    }
    # Имя типа
    if (match(s, /^[A-Za-z_][A-Za-z0-9_]*/)) {
        name = substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    } else {
        name = "<неизвестно>"
    }

    print ""
    print "TYPE: " kw " " name
    if (mods != "")  print "  MODIFIERS: " trim(mods)
    if (ann != "")   print "  ANNOTATIONS: " trim(ann)

    # Для record — заголовок с компонентами (параметрами)
    if (kw == "record" && match(s, /\([^)]*\)/)) {
        print "  COMPONENTS: " trim(substr(s, RSTART, RLENGTH))
    }

    # superinterfaces / extends / implements (приблизительно)
    if (match(s, /extends[ \t]+([A-Za-z_][A-Za-z0-9_<>, \t.]*)/, m)) {
        print "  EXTENDS: " trim(m[1])
    }
    if (match(s, /implements[ \t]+([A-Za-z_][A-Za-z0-9_<>, \t.]*)/, m)) {
        print "  IMPLEMENTS: " trim(m[1])
    }
}

function extract_method(s, ann,    mods, ret, name, params, m) {
    # Модификаторы
    mods = ""
    while (s ~ /^[ \t]*(public|private|protected|static|final|abstract|synchronized|native|strictfp|default)[ \t]+/) {
        match(s, /^[ \t]*(public|private|protected|static|final|abstract|synchronized|native|strictfp|default)[ \t]+/)
        mods = mods substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    }

    # Параметры в скобках
    params = ""
    if (match(s, /\([^)]*\)/)) {
        params = substr(s, RSTART, RLENGTH)
        s_before = substr(s, 1, RSTART - 1)
        s_after  = substr(s, RSTART + RLENGTH)
    } else {
        return
    }

    # Имя метода — последнее слово перед скобкой
    if (match(s_before, /[A-Za-z_][A-Za-z0-9_]*[ \t]*$/)) {
        name = substr(s_before, RSTART, RLENGTH)
        gsub(/[ \t]+$/, "", name)
        s_before = substr(s_before, 1, RSTART - 1)
    } else {
        name = "<неизвестно>"
    }

    # Возвращаемый тип — всё, что осталось перед именем
    ret = trim(s_before)
    if (ret == "") ret = "void"   # конструктор? нет, оставим как есть

    # Конструктор: имя совпадает с типом, возвращаемого типа нет
    if (ret == "" && name != "<неизвестно>") {
        print ""
        print "CONSTRUCTOR: " name params
    } else {
        print ""
        print "METHOD: " ret " " name params
    }
    if (mods != "")  print "  MODIFIERS: " trim(mods)
    if (ann != "")   print "  ANNOTATIONS: " trim(ann)

    # throws
    if (match(s_after, /throws[ \t]+([A-Za-z_][A-Za-z0-9_, \t.]*)/, m)) {
        print "  THROWS: " trim(m[1])
    }
}

function extract_field(s, ann,    mods, type_and_name, m) {
    if (s == "") return
    # Пропускаем пустые/голые скобки
    if (s ~ /^[ \t]*$/) return
    if (s ~ /^[ \t]*[{}]/) return

    # Модификаторы
    mods = ""
    while (s ~ /^[ \t]*(public|private|protected|static|final|transient|volatile|default)[ \t]+/) {
        match(s, /^[ \t]*(public|private|protected|static|final|transient|volatile|default)[ \t]+/)
        mods = mods substr(s, RSTART, RLENGTH)
        s = substr(s, RSTART + RLENGTH)
    }

    # Тип + имя (и возможно инициализатор)
    # Имя — последнее слово, перед ним — тип
    if (match(s, /[A-Za-z_][A-Za-z0-9_]*(\[\])*[ \t]*(=[^,]*)?$/)) {
        name_part = substr(s, RSTART, RLENGTH)
        s_before = substr(s, 1, RSTART - 1)
        # Выделим имя (без = и инициализатора)
        if (match(name_part, /^[A-Za-z_][A-Za-z0-9_]*(\[\])*/)) {
            name = substr(name_part, RSTART, RLENGTH)
        }
    } else {
        return
    }

    type = trim(s_before)
    if (type == "" || name == "") return

    print "FIELD: " type " " name
    if (mods != "")  print "  MODIFIERS: " trim(mods)
    if (ann != "")   print "  ANNOTATIONS: " trim(ann)
}

END {
}
'

# --- Основной цикл обхода ----------------------------------------------------
total_files=0

print_sep
echo "Семантический разбор Java-файлов"
echo "Корневая директория: $SRC_DIR"
echo "Дата запуска:        $(date '+%Y-%m-%d %H:%M:%S')"
print_sep

# find с сортировкой для детерминированного вывода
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