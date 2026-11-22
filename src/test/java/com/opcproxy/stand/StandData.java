package com.opcproxy.stand;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Загрузка данных стенда (servers.csv / tags-*.csv) для приёмочных тестов.
 *
 * <p>Ни одно значение стенда не хардкодится: тесты проверяют инварианты,
 * а состав тегов/серверов берётся из файлов. Разделитель определяется по
 * первой значимой строке (';' / ',' / TAB), BOM снимается, строки '#' — комментарии.
 */
public final class StandData {

    public static final Path DIR = Path.of("src", "test", "resources", "stand");
    public static final String SERVERS = "servers.csv";

    public static final String TAG_SERVICE = "com.opcproxy.csv.CsvTagService";
    public static final String CONNECTION_SERVICE = "com.opcproxy.csv.CsvConnectionService";

    private StandData() {}

    /** Одна запись CSV. index — номер записи данных (без заголовка/комментариев). */
    public record Row(long index, Map<String, String> cells) {

        public String s(String col) {
            String v = cells.get(col);
            return v == null ? "" : v.trim();
        }

        public boolean has(String col) {
            return !s(col).isEmpty();
        }

        /** null = пусто; Boolean = распознано; IllegalArgumentException = мусор. */
        public Boolean bool(String col) {
            String v = s(col);
            if (v.isEmpty()) return null;
            if (v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("да")) return Boolean.TRUE;
            if (v.equalsIgnoreCase("false") || v.equals("0") || v.equalsIgnoreCase("нет")) return Boolean.FALSE;
            throw new IllegalArgumentException("Колонка '" + col + "' не boolean: '" + v + "'");
        }

        public Integer i(String col) {
            String v = s(col);
            return v.isEmpty() ? null : Integer.valueOf(v);
        }

        public Double d(String col) {
            String v = s(col);
            return v.isEmpty() ? null : Double.valueOf(v);
        }

        public String label() {
            String n = s("tagName");
            if (n.isEmpty()) n = s("connectionName");
            return "запись " + index + (n.isEmpty() ? "" : " [" + n + "]");
        }
    }

    public record Csv(String fileName, char delimiter, List<String> header, List<Row> rows) {
        public boolean hasColumn(String col) {
            return header.contains(col);
        }
    }

    // ------------------------------------------------------------------

    public static Optional<Csv> load(String fileName) {
        Path p = DIR.resolve(fileName);
        if (!Files.isRegularFile(p)) return Optional.empty();
        return Optional.of(parse(fileName, readText(p)));
    }

    public static List<Csv> loadTagFiles() {
        if (!Files.isDirectory(DIR)) return List.of();
        try (Stream<Path> s = Files.list(DIR)) {
            return s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> {
                        String l = n.toLowerCase(Locale.ROOT);
                        return l.startsWith("tags-") && l.endsWith(".csv");
                    })
                    .sorted()
                    .map(StandData::load)
                    .flatMap(Optional::stream)
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать каталог " + DIR.toAbsolutePath(), e);
        }
    }

    public static Csv parse(String fileName, String text) {
        String clean = stripBom(text);
        char delim = detectDelimiter(clean);
        CSVFormat fmt = CSVFormat.DEFAULT.builder()
                .setDelimiter(delim)
                .setHeader()                 // заголовок — первая значимая строка
                .setSkipHeaderRecord(true)
                .setCommentMarker('#')
                .setIgnoreEmptyLines(true)
                .setTrim(true)
                .build();
        try (Reader r = new StringReader(clean); CSVParser parser = fmt.parse(r)) {
            List<String> header = List.copyOf(parser.getHeaderNames());
            List<Row> rows = new ArrayList<>();
            for (CSVRecord rec : parser) {
                Map<String, String> cells = new LinkedHashMap<>();
                for (String h : header) {
                    cells.put(h, rec.isMapped(h) ? rec.get(h) : "");
                }
                rows.add(new Row(rec.getRecordNumber(), cells));
            }
            return new Csv(fileName, delim, header, rows);
        } catch (IOException e) {
            throw new IllegalStateException("Не разобран CSV " + fileName + ": " + e.getMessage(), e);
        }
    }

    /** Эталонный порядок колонок — из самого проекта, а не из головы. */
    public static List<String> projectHeaders(String serviceFqcn) {
        try {
            Class<?> c = Class.forName(serviceFqcn);
            Field f = c.getDeclaredField("HEADERS");
            f.setAccessible(true);
            return List.of((String[]) f.get(null));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Не удалось прочитать HEADERS из " + serviceFqcn
                    + " — проверьте имя класса/поля", e);
        }
    }

    public static <E extends Enum<E>> Set<String> names(Class<E> type) {
        Set<String> out = new LinkedHashSet<>();
        for (E e : type.getEnumConstants()) out.add(e.name());
        return out;
    }

    public static String readText(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Не прочитан " + p.toAbsolutePath(), e);
        }
    }

    public static String stripBom(String s) {
        return s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF' ? s.substring(1) : s;
    }

    static char detectDelimiter(String text) {
        for (String line : text.split("\r?\n")) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int semi = count(t, ';');
            int comma = count(t, ',');
            int tab = count(t, '\t');
            if (semi > 0 && semi >= comma && semi >= tab) return ';';
            if (tab > 0 && tab >= comma) return '\t';
            return ',';
        }
        return ';';
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }
}