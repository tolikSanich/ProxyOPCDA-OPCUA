#!/bin/bash

# Декомпиляция .class файлов и объединение результата в один текстовый файл.
# По умолчанию использует cfr-0.152.jar из папки скрипта.

GREEN='\033[0;32m'
BLUE='\033[0;34m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
NC='\033[0m'

# Папка, где лежит сам скрипт (для поиска cfr-0.152.jar по умолчанию)
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

show_help() {
    echo "Использование: $0 [ПУТЬ] [ИМЕНА_ФАЙЛОВ]"
    echo ""
    echo "Декомпилирует .class файлы из указанной папки и объединяет результат в один файл."
    echo ""
    echo "Аргументы:"
    echo "  ПУТЬ            Путь для поиска .class файлов (по умолчанию: .)"
    echo "  ИМЕНА_ФАЙЛОВ    Имена файлов для обработки (разделитель: запятая)"
    echo ""
    echo "Опции:"
    echo "  -o, --output ФАЙЛ      Выходной файл (по умолчанию: decompiled_output.txt)"
    echo "  -j, --jar ПУТЬ         Путь к jar-файлу CFR (по умолчанию: cfr-0.152.jar в папке скрипта)"
    echo "  -t, --type ТИП         Тип декомпилятора: cfr | procyon | javap (по умолчанию: cfr)"
    echo "  -r, --recursive        Рекурсивный поиск (по умолчанию включен)"
    echo "  -n, --no-recursive     Без рекурсии"
    echo "  -p, --prefix           Добавлять префикс с именем исходного .class файла"
    echo "  -d, --dry-run          Только показать, что будет обработано"
    echo "  -h, --help             Показать эту справку"
    echo ""
    echo "Примеры:"
    echo "  $0"
    echo "  $0 target/classes"
    echo "  $0 target/classes \"Main.class,Config.class\""
    echo "  $0 -j /path/to/cfr-0.152.jar"
    echo "  $0 -t javap          # без внешнего jar, использует JDK"
    exit 0
}

# ---------- Значения по умолчанию ----------
SEARCH_PATH="."
FILE_NAMES=""
OUTPUT_FILE="decompiled_output.txt"
DECOMPILER_JAR=""          # если пусто и type=cfr — ищем cfr-0.152.jar в SCRIPT_DIR
DECOMPILER_TYPE="cfr"
RECURSIVE=true
PREFIX=false
DRY_RUN=false

# ---------- Парсинг аргументов ----------
while [[ $# -gt 0 ]]; do
    case $1 in
        -h|--help)
            show_help
            ;;
        -o|--output)
            OUTPUT_FILE="$2"; shift 2 ;;
        -j|--jar)
            DECOMPILER_JAR="$2"; shift 2 ;;
        -t|--type)
            DECOMPILER_TYPE="$2"; shift 2 ;;
        -r|--recursive)
            RECURSIVE=true; shift ;;
        -n|--no-recursive)
            RECURSIVE=false; shift ;;
        -p|--prefix)
            PREFIX=true; shift ;;
        -d|--dry-run)
            DRY_RUN=true; shift ;;
        -*)
            echo -e "${RED}Неизвестная опция: $1${NC}"
            echo "Используйте -h для справки"
            exit 1
            ;;
        *)
            if [[ -z "$SEARCH_PATH_SET" ]]; then
                SEARCH_PATH="$1"
                SEARCH_PATH_SET=true
            else
                FILE_NAMES="$1"
            fi
            shift
            ;;
    esac
done

# ---------- Проверка пути ----------
if [[ ! -d "$SEARCH_PATH" ]]; then
    echo -e "${RED}Ошибка: Папка '$SEARCH_PATH' не найдена${NC}"
    exit 1
fi

# ---------- Выбор декомпилятора ----------
if [[ "$DECOMPILER_TYPE" == "cfr" ]]; then
    # 1. Если -j не задан — ищем cfr-0.152.jar в папке скрипта
    if [[ -z "$DECOMPILER_JAR" ]]; then
        if [[ -f "$SCRIPT_DIR/cfr-0.152.jar" ]]; then
            DECOMPILER_JAR="$SCRIPT_DIR/cfr-0.152.jar"
        else
            # На случай, если пользователь положил jar с другим именем версии
            for candidate in "$SCRIPT_DIR"/cfr-*.jar; do
                [[ -f "$candidate" ]] && { DECOMPILER_JAR="$candidate"; break; }
            done
        fi
    fi
    if [[ -z "$DECOMPILER_JAR" || ! -f "$DECOMPILER_JAR" ]]; then
        echo -e "${RED}Ошибка: cfr-0.152.jar не найден.${NC}"
        echo "  Ожидался путь: $SCRIPT_DIR/cfr-0.152.jar"
        echo "  Укажите jar явно через -j /path/to/cfr.jar"
        exit 1
    fi
    DECOMPILE_CMD=(java -jar "$DECOMPILER_JAR" --silent true --comments false)

elif [[ "$DECOMPILER_TYPE" == "procyon" ]]; then
    if [[ -z "$DECOMPILER_JAR" ]]; then
        for candidate in "$SCRIPT_DIR"/procyon*.jar; do
            [[ -f "$candidate" ]] && { DECOMPILER_JAR="$candidate"; break; }
        done
    fi
    if [[ -z "$DECOMPILER_JAR" || ! -f "$DECOMPILER_JAR" ]]; then
        echo -e "${RED}Ошибка: Procyon jar не найден. Укажите путь через -j.${NC}"
        exit 1
    fi
    DECOMPILE_CMD=(java -jar "$DECOMPILER_JAR")

elif [[ "$DECOMPILER_TYPE" == "javap" ]]; then
    if ! command -v javap &>/dev/null; then
        echo -e "${RED}Ошибка: javap не найден в PATH (нужен JDK).${NC}"
        exit 1
    fi
    DECOMPILE_CMD=(javap -c -p -constants)
else
    echo -e "${RED}Неизвестный тип декомпилятора: $DECOMPILER_TYPE (cfr | procyon | javap)${NC}"
    exit 1
fi

# ---------- Формирование find ----------
FIND_CMD=(find "$SEARCH_PATH" -type f -name "*.class")
if [[ "$RECURSIVE" == false ]]; then
    FIND_CMD+=(-maxdepth 1)
fi

# Фильтр по именам файлов
if [[ -n "$FILE_NAMES" ]]; then
    IFS=',' read -ra names <<< "$FILE_NAMES"
    NAME_EXPR=()
    for name in "${names[@]}"; do
        name=$(echo "$name" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')
        [[ -z "$name" ]] && continue
        if [[ ${#NAME_EXPR[@]} -gt 0 ]]; then
            NAME_EXPR+=(-o)
        fi
        NAME_EXPR+=(-name "$name")
    done
    if [[ ${#NAME_EXPR[@]} -gt 0 ]]; then
        FIND_CMD+=(\( "${NAME_EXPR[@]}" \))
    fi
fi

FIND_CMD+=(| sort)

# ---------- Вывод настроек ----------
echo -e "${BLUE}Настройки:${NC}"
echo "  Путь поиска:       $SEARCH_PATH"
echo "  Выходной файл:     $OUTPUT_FILE"
echo "  Декомпилятор:      $DECOMPILER_TYPE"
[[ -n "$DECOMPILER_JAR" ]] && echo "  Jar:               $DECOMPILER_JAR"
[[ -n "$FILE_NAMES" ]] && echo "  Имена файлов:      $FILE_NAMES"
echo "  Рекурсивно:        $RECURSIVE"
echo "  Префикс:           $PREFIX"
echo "  Dry run:           $DRY_RUN"
echo "----------------------------------------"

# ---------- Сбор списка файлов ----------
mapfile -t FILES < <(eval "${FIND_CMD[*]}")
total_files=${#FILES[@]}

if [[ "$DRY_RUN" == true ]]; then
    echo -e "${YELLOW}Файлы, которые будут обработаны:${NC}"
    for file in "${FILES[@]}"; do
        echo "  $file"
    done
    echo "----------------------------------------"
    echo -e "${BLUE}Всего файлов: $total_files${NC}"
    exit 0
fi

if [[ $total_files -eq 0 ]]; then
    echo -e "${RED}Ошибка: Нет .class файлов для обработки${NC}"
    exit 1
fi

echo -e "${GREEN}Найдено $total_files .class файлов${NC}"

# ---------- Очистка выходного файла ----------
> "$OUTPUT_FILE"

count=0
errors=0
TMP_ERR="/tmp/decompile_err.$$"

# ---------- Декомпиляция и объединение ----------
for file in "${FILES[@]}"; do
    count=$((count + 1))

    rel_path="${file#$SEARCH_PATH/}"
    [[ "$rel_path" == "$file" ]] && rel_path="$file"

    if [[ $count -gt 1 ]]; then
        echo "" >> "$OUTPUT_FILE"
        echo "============================================================" >> "$OUTPUT_FILE"
        echo "" >> "$OUTPUT_FILE"
    fi

    if [[ "$PREFIX" == true ]]; then
        echo "// ============================================================" >> "$OUTPUT_FILE"
        echo "// Файл: $rel_path" >> "$OUTPUT_FILE"
        echo "// ============================================================" >> "$OUTPUT_FILE"
        echo "" >> "$OUTPUT_FILE"
    fi

    if "${DECOMPILE_CMD[@]}" "$file" >> "$OUTPUT_FILE" 2>>"$TMP_ERR"; then
        if [[ -s "$TMP_ERR" ]]; then
            echo "// WARN: stderr при декомпиляции $rel_path:" >> "$OUTPUT_FILE"
            sed 's/^/\/\/ /' "$TMP_ERR" >> "$OUTPUT_FILE"
            : > "$TMP_ERR"
        fi
    else
        errors=$((errors + 1))
        echo "// ❌ ОШИБКА декомпиляции: $rel_path" >> "$OUTPUT_FILE"
        if [[ -s "$TMP_ERR" ]]; then
            sed 's/^/\/\/ /' "$TMP_ERR" >> "$OUTPUT_FILE"
        fi
        echo "" >> "$OUTPUT_FILE"
    fi

    if [[ $((count % 10)) -eq 0 ]]; then
        echo -e "${YELLOW}Обработано: $count/$total_files${NC}"
    fi
done

rm -f "$TMP_ERR"

echo "----------------------------------------"
echo -e "${GREEN}Готово!${NC}"
echo "  Обработано .class файлов: $total_files"
echo "  Ошибок декомпиляции:     $errors"
echo "  Выходной файл:           $OUTPUT_FILE"
echo "  Размер:                  $(du -h "$OUTPUT_FILE" | cut -f1)"