package com.opcproxy.calc;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Валидатор CALC-формул (ТЗ FR-CALC-03) + переменные A..Z (FR-CALC-07).
 *
 * ФИКС: распознаёт вызовы функций качества #quality('TagName'), #isGood('TagName') и т.д.
 * как валидные ссылки на теги. Извлекает имена тегов из аргументов функций.
 */
@Component
@RequiredArgsConstructor
public class CalcDependencyValidator {
    private static final Pattern TAG_REF = Pattern.compile("#([A-Za-z_][A-Za-z0-9_]*)");
    /** Паттерн для вызовов функций качества: #quality('TagName'), #isGood("TagName") */
    private static final Pattern QUALITY_FUNC_CALL = Pattern.compile(
            "#(?:quality|isGood|isBad|isUncertain|timestamp)\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final int MAX_DEPTH = 10;
    private final TagRepository tagRepository;

    public record ValidationResult(List<String> errors) {
        public boolean ok() { return errors.isEmpty(); }
    }

    public ValidationResult validate(Tag calcTag) {
        List<String> errors = new ArrayList<>();
        String expr = calcTag.getExpression();

        if (expr == null || expr.isBlank()) {
            errors.add("Формула пуста");
            return new ValidationResult(errors);
        }
        if (expr.length() > 2000) {
            errors.add("Формула длиннее 2000 символов");
        }

        try {
            new SpelExpressionParser().parseExpression(ExpressionNormalizer.normalize(expr));
        } catch (Exception e) {
            errors.add("Синтаксическая ошибка: " + e.getMessage());
            return new ValidationResult(errors);
        }

        String varsJson = calcTag.getCalcVariables();
        Map<String, String> vars = CalcVariables.parse(varsJson);
        if (varsJson != null && !varsJson.isBlank() && vars.isEmpty()) {
            errors.add("Переменные CALC: невалидный JSON");
            return new ValidationResult(errors);
        }
        for (String key : vars.keySet()) {
            if (!CalcVariables.isValidKey(key)) {
                errors.add("Ключ переменной должен быть одной заглавной буквой A–Z: '" + key + "'");
            }
        }

        List<String> refs = extractRefs(expr);
        List<String> deps = dependenciesOf(calcTag);   // ← УЖЕ включает теги из #quality()
        //   (с resolve алиасов) — см. ниже

        // Проверка «нет ссылок вообще» (vars непуст — валидно, даже если все литералы)
        List<String> refs0 = extractRefs(expr);
        boolean hasFunctionCall = refs0.stream().anyMatch(CalcVariables::isFunction);
        if (deps.isEmpty() && vars.isEmpty() && !hasFunctionCall) {
            errors.add("Формула не содержит ссылок на теги (#ИмяТега), переменных (#A..#Z), " +
                    "вызовов #функций или #quality(...)");
        }

        // НОВОЕ: явная диагностика для #quality('A'), где A — литерал (не #TagName)
        for (String arg : extractFunctionTagRefs(expr)) {
            if (vars.containsKey(arg) && CalcVariables.tagNameOf(vars.get(arg)) == null) {
                errors.add("#quality('" + arg + "'): переменная " + arg
                        + " не является ссылкой на тег (значение: " + vars.get(arg)
                        + "). Функции качества принимают имя тега или переменную вида #TagName.");
            }
        }

        Set<String> allNames = new HashSet<>(tagRepository.findAllNames());
        for (String dep : deps) {
            if (dep.equals(calcTag.getName())) {
                errors.add("Циклическая зависимость: тег ссылается сам на себя");
            } else if (!allNames.contains(dep)) {
                errors.add("Неизвестный тег в формуле: #" + dep);
            }
        }

        // Прямые #X в формуле: если X ни переменная, ни тег, ни функция — подсказка
        for (String ref : refs) {
            if (!vars.containsKey(ref) && !allNames.contains(ref) && !CalcVariables.isFunction(ref)) {
                errors.add("Неизвестная переменная или тег: #" + ref
                        + ". Добавьте переменную '" + ref + "' в редакторе переменных CALC");
            }
        }

        if (!errors.isEmpty()) {
            return new ValidationResult(new ArrayList<>(new LinkedHashSet<>(errors)));
        }

        Map<String, Tag> calcByName = tagRepository.findBySourceType(SourceType.CALC).stream()
                .collect(Collectors.toMap(Tag::getName, t -> t, (a, b) -> a));
        Deque<String> path = new ArrayDeque<>();
        dfs(calcTag.getName(), calcTag, calcByName, new HashSet<>(), path, errors, 0);
        return new ValidationResult(errors);
    }

    /**
     * ПОЛНЫЕ теги-зависимости CALC-тега — для валидации и DFS-детекции циклов:
     * 1) #TagName прямо в формуле; 2) значения переменных A..Z вида "#TagName";
     * 3) аргументы функций качества #quality('TagName') и т.д.
     */
    public List<String> dependenciesOf(Tag tag) {
        Set<String> out = new LinkedHashSet<>(valueDependenciesOf(tag));
        Map<String, String> vars = CalcVariables.parse(tag.getCalcVariables());
        for (String arg : extractFunctionTagRefs(tag.getExpression())) {
            if (vars.containsKey(arg)) {
                String tagName = CalcVariables.tagNameOf(vars.get(arg));
                if (tagName != null && !tagName.isBlank()) out.add(tagName);
            } else {
                out.add(arg);
            }
        }
        return new ArrayList<>(out);
    }
    /**
     * FIX §2.1: ТОЛЬКО входы-ЗНАЧЕНИЯ (без аргументов функций качества).
     * Потребитель — каскад качества CalcEngineService (FR-CALC-04).
     * Семантика: #quality('X') / #isGood('X') — это запрос МЕТАДАННЫХ тега X,
     * а не его значения; формула обязана вычислиться при любом качестве X,
     * иначе #isGood физически не может вернуть false.
     */
    public List<String> valueDependenciesOf(Tag tag) {
        Map<String, String> vars = CalcVariables.parse(tag.getCalcVariables());
        Set<String> out = new LinkedHashSet<>();
        for (String ref : extractRefs(tag.getExpression())) {
            if (vars.containsKey(ref) || CalcVariables.isFunction(ref)) continue;
            out.add(ref);
        }
        for (String raw : vars.values()) {
            String name = CalcVariables.tagNameOf(raw);
            if (name != null && !name.isBlank()) out.add(name);
        }
        return new ArrayList<>(out);
    }

    /**
     * Извлекает имена тегов из вызовов функций качества.
     * Пример: #quality('Tank1_Level') -> ["Tank1_Level"]
     *         #isGood("Tank1_Temp") -> ["Tank1_Temp"]
     */
    private List<String> extractFunctionTagRefs(String expression) {
        if (expression == null) return List.of();
        List<String> refs = new ArrayList<>();
        Matcher m = QUALITY_FUNC_CALL.matcher(expression);
        while (m.find()) {
            String tagName = m.group(1);
            if (tagName != null && !tagName.isBlank()) {
                refs.add(tagName);
            }
        }
        return refs.stream().distinct().toList();
    }

    private void dfs(String current, Tag currentTag, Map<String, Tag> byName,
                     Set<String> visited, Deque<String> path,
                     List<String> errors, int depth) {
        if (depth > MAX_DEPTH) {
            errors.add("Превышена глубина цепочки CALC-тегов (> " + MAX_DEPTH + "): "
                    + String.join(" -> ", path));
            return;
        }
        if (current != null && path.contains(current)) {
            errors.add("Циклическая зависимость: "
                    + String.join(" -> ", path) + " -> " + current);
            return;
        }

        Tag tag = (depth == 0) ? currentTag : byName.get(current);
        if (tag == null || tag.getSourceType() != SourceType.CALC) return;

        path.push(current != null ? current : "<новый тег>");
        for (String dep : dependenciesOf(tag)) {
            if (!visited.contains(dep) || path.contains(dep)) {
                dfs(dep, null, byName, visited, path, errors, depth + 1);
            }
        }
        if (current != null) visited.add(current);
        path.pop();
    }

    /** Ссылки формулы (публично — используется CalcEngineService). */
    public List<String> extractRefs(String expression) {
        if (expression == null) return List.of();
        List<String> refs = new ArrayList<>();
        Matcher m = TAG_REF.matcher(expression);
        while (m.find()) refs.add(m.group(1));
        return refs.stream().distinct().toList();
    }
}