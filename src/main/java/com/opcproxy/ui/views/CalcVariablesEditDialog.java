package com.opcproxy.ui.views;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.persistence.entity.Tag;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.HeaderRow;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.theme.lumo.LumoUtility;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Диалог редактирования переменных CALC A..Z.
 * ТЗ: табличный редактор с автовыбором тега, фильтрами, автонумерацией
 * и обновлением формулы CALC-тега при переименовании.
 */
@Slf4j
public class CalcVariablesEditDialog extends Dialog {

    private static final List<String> ALLOWED_VARS =
            IntStream.rangeClosed('A', 'Z').mapToObj(c -> String.valueOf((char) c)).toList();

    private final Tag currentTag;
    private final List<String> allTagNames;
    private final ComboBox<String> tagCombo = new ComboBox<>("Тег");
    private final Consumer<String> onSave;
    private final ObjectMapper mapper = new ObjectMapper();

    private final List<CalcVarRow> rows = new ArrayList<>();
    private String varFilterValue = "";
    private String valFilterValue = "";


    // --- UI ---
    private final TextField filterField = new TextField("Фильтр");
    private final Checkbox autoSelectCheckbox = new Checkbox("Выбрать из справочника тегов");
    private final ComboBox<String> varCombo = new ComboBox<>("Переменная");
    private final TextField valueField = new TextField("Значение / #Тег");
    private final Button actionBtn = new Button("Добавить", new Icon(VaadinIcon.PLUS));
    private final Button secondaryBtn = new Button("Очистить", new Icon(VaadinIcon.CLOSE));

    private final Grid<CalcVarRow> grid = new Grid<>();
    private CalcVarRow editingRow = null;

    public CalcVariablesEditDialog(Tag currentTag, List<String> allTagNames, Consumer<String> onSave) {
        this.currentTag = currentTag;
        this.allTagNames = allTagNames != null ? allTagNames : List.of();
        this.onSave = onSave;

        setHeaderTitle("Переменные CALC: " + currentTag.getName());
        setWidth("900px");
        setCloseOnOutsideClick(false);

        loadRows();
        buildUI();
        refreshGrid();
        updateActionState();
    }

    // ------------------------------------------------------------------
    // Инициализация
    // ------------------------------------------------------------------

    private void loadRows() {
        String json = currentTag.getCalcVariables();
        if (json == null || json.isBlank()) return;
        try {
            Map<String, String> map = mapper.readValue(json, new TypeReference<>() {});
            map.forEach((k, v) -> rows.add(new CalcVarRow(k, v)));
        } catch (Exception e) {
            log.warn("Invalid calcVariables JSON: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUI() {
        VerticalLayout content = new VerticalLayout();
        content.setPadding(false);
        content.setSpacing(true);

        // --- Фильтр по тегам (глобальный) ---
        filterField.setPlaceholder("Поиск по имени тега...");
        filterField.setClearButtonVisible(true);
        filterField.setValueChangeMode(ValueChangeMode.LAZY);
        filterField.setWidthFull();
        filterField.addValueChangeListener(e -> refreshTagCombo());

        // --- Панель ввода ---
        varCombo.setItems(ALLOWED_VARS);
        varCombo.setWidth("100px");
        varCombo.setPlaceholder("A");

        tagCombo.setItems(allTagNames);
        tagCombo.setWidthFull();
        tagCombo.setVisible(false);
        tagCombo.setClearButtonVisible(true);

        valueField.setPlaceholder("100, 'HIGH' или #Tank1");
        valueField.setWidthFull();

        autoSelectCheckbox.addValueChangeListener(e -> {
            boolean auto = Boolean.TRUE.equals(e.getValue());
            tagCombo.setVisible(auto);
            valueField.setVisible(!auto);
            if (auto) valueField.clear(); else tagCombo.clear();
        });

        actionBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        actionBtn.addClickListener(e -> handleAction());

        secondaryBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        secondaryBtn.addClickListener(e -> handleSecondary());

        HorizontalLayout inputRow = new HorizontalLayout(
                varCombo, autoSelectCheckbox, tagCombo, valueField, actionBtn, secondaryBtn);
        inputRow.setAlignItems(FlexComponent.Alignment.END);
        inputRow.setWidthFull();
        inputRow.expand(autoSelectCheckbox.getValue() ? tagCombo : valueField);

        // --- Grid ---
        buildGrid();

        // --- Футер ---
        Button saveBtn = new Button("Сохранить", new Icon(VaadinIcon.CHECK), e -> doSave());
        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);

        Button cancelBtn = new Button("Отменить", new Icon(VaadinIcon.CLOSE), e -> close());
        cancelBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        Button autoNumBtn = new Button("Автонумерация (A, B, C…)", new Icon(VaadinIcon.SORT), e -> autoNumber());
        autoNumBtn.addThemeVariants(ButtonVariant.LUMO_CONTRAST);
        autoNumBtn.getElement().setProperty("title",
                "Сортирует по значению и переименовывает в A, B, C… с обновлением формулы");

        HorizontalLayout footer = new HorizontalLayout(cancelBtn, autoNumBtn, saveBtn);
        footer.setWidthFull();
        footer.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);

        content.add(filterField, inputRow, grid, footer);
        add(content);
    }

    private void buildGrid() {
        grid.setHeight("300px");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);

        // Колонка Переменная
        Grid.Column<CalcVarRow> varCol = grid.addColumn(CalcVarRow::getVariable)
                .setHeader("Переменная")
                .setFlexGrow(0).setWidth("100px").setSortable(true);

        // Колонка Значение
        Grid.Column<CalcVarRow> valCol = grid.addColumn(CalcVarRow::getValue)
                .setHeader("Значение / Тег")
                .setFlexGrow(2).setSortable(true);

        // Колонка статуса
        grid.addComponentColumn(this::statusBadge)
                .setHeader("Статус")
                .setFlexGrow(0).setWidth("90px");

        // Колонка действий
        grid.addComponentColumn(this::actionButtons)
                .setHeader("Действия")
                .setFlexGrow(0).setWidth("160px");

        // Фильтры над заголовками
        HeaderRow filterRow = grid.appendHeaderRow();
        TextField varFilter = new TextField();
        varFilter.setPlaceholder("Фильтр…");
        varFilter.setClearButtonVisible(true);
        varFilter.setValueChangeMode(ValueChangeMode.EAGER);
        filterRow.getCell(varCol).setComponent(varFilter);

        TextField valFilter = new TextField();
        valFilter.setPlaceholder("Фильтр…");
        valFilter.setClearButtonVisible(true);
        valFilter.setValueChangeMode(ValueChangeMode.EAGER);
        valFilter.addValueChangeListener(e -> applyGridFilter());
        filterRow.getCell(valCol).setComponent(valFilter);

        // При выборе — загружаем в форму
        grid.addSelectionListener(e -> {
            CalcVarRow selected = e.getFirstSelectedItem().orElse(null);
            if (java.util.Objects.equals(selected, editingRow)) {
                return; // защита: clearForm() → deselectAll() → listener
            }
            editingRow = selected;
            loadRowIntoForm(editingRow);
            updateActionState();
        });
        varFilter.addValueChangeListener(e -> {
            varFilterValue = e.getValue() != null ? e.getValue().toLowerCase() : "";
            applyGridFilter();
        });
        valFilter.addValueChangeListener(e -> {
            valFilterValue = e.getValue() != null ? e.getValue().toLowerCase() : "";
            applyGridFilter();
        });
    }

    // ------------------------------------------------------------------
    // Логика действий
    // ------------------------------------------------------------------

    private void handleAction() {
        String variable = varCombo.getValue();
        String value = resolveValue();

        if (variable == null || variable.isBlank()) {
            Notification.show("Выберите переменную (A–Z)", 2000, Notification.Position.MIDDLE);
            return;
        }
        if (value == null || value.isBlank()) {
            Notification.show("Введите значение или выберите тег", 2000, Notification.Position.MIDDLE);
            return;
        }

        if (editingRow != null) {
            boolean taken = rows.stream()
                    .anyMatch(r -> r != editingRow && r.getVariable().equals(variable));
            if (taken) {
                Notification.show("Переменная " + variable + " уже занята");
                return;
            }
            // Обновление существующей
            editingRow.setVariable(variable);
            editingRow.setValue(value);
            Notification.show("Обновлено " + variable, 1500, Notification.Position.BOTTOM_END);
        } else {
            // Создание новой
            if (rows.stream().anyMatch(r -> r.getVariable().equals(variable))) {
                Notification.show("Переменная " + variable + " уже занята", 2000,
                        Notification.Position.MIDDLE);
                return;
            }
            rows.add(new CalcVarRow(variable, value));
            Notification.show("Добавлена " + variable, 1500, Notification.Position.BOTTOM_END);
        }

        clearForm();
        refreshGrid();
        updateActionState();
    }

    private void handleSecondary() {
        if (editingRow != null) {
            rows.remove(editingRow);
            clearForm();
            refreshGrid();
            updateActionState();
            Notification.show("Удалено", 1500, Notification.Position.BOTTOM_END);
        } else {
            clearForm();
        }
    }

    private void loadRowIntoForm(CalcVarRow row) {
        if (row == null) { clearForm(); return; }
        varCombo.setValue(row.getVariable());
        String v = row.getValue();
        if (v != null && v.startsWith("#")) {
            autoSelectCheckbox.setValue(true);
            String name = v.substring(1).trim();
            if (allTagNames.contains(name)) tagCombo.setValue(name);
        } else {
            autoSelectCheckbox.setValue(false);
            valueField.setValue(v != null ? v : "");
        }
    }

    private void clearForm() {
        varCombo.clear();
        autoSelectCheckbox.setValue(false);
        tagCombo.clear();
        valueField.clear();
        editingRow = null;      // сначала сбрасываем — иначе listener зациклится
        grid.deselectAll();
    }

    private void updateActionState() {
        boolean editing = editingRow != null;
        actionBtn.setText(editing ? "Обновить" : "Добавить");
        actionBtn.setIcon(new Icon(editing ? VaadinIcon.CHECK : VaadinIcon.PLUS));

        secondaryBtn.setText(editing ? "Удалить" : "Очистить");
        secondaryBtn.setIcon(new Icon(editing ? VaadinIcon.TRASH : VaadinIcon.CLOSE));
        secondaryBtn.removeThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        secondaryBtn.addThemeVariants(editing ? ButtonVariant.LUMO_ERROR : ButtonVariant.LUMO_TERTIARY);

        // Доступные буквы: свободные + текущая (при редактировании)
        Set<String> used = rows.stream().map(CalcVarRow::getVariable).collect(Collectors.toSet());
        List<String> available = new ArrayList<>(ALLOWED_VARS);
        if (editingRow != null) available.add(editingRow.getVariable());
        varCombo.setItems(available.stream().filter(v -> !used.contains(v) || (editingRow != null && v.equals(editingRow.getVariable()))).sorted().toList());
    }

    private String resolveValue() {
        if (Boolean.TRUE.equals(autoSelectCheckbox.getValue())) {
            String name = tagCombo.getValue();
            return name != null ? "#" + name : null;
        }
        return valueField.getValue() != null ? valueField.getValue().trim() : null;
    }

    // ------------------------------------------------------------------
    // Grid helpers
    // ------------------------------------------------------------------

    private Span statusBadge(CalcVarRow row) {
        Span s = new Span();
        s.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.Padding.Vertical.XSMALL,
                LumoUtility.BorderRadius.MEDIUM, LumoUtility.FontSize.XSMALL,
                LumoUtility.FontWeight.BOLD);
        boolean ok = isValidValue(row.getValue());
        s.setText(ok ? "OK" : "?");
        s.getStyle().set("background-color",
                ok ? "var(--lumo-success-contrast-color)" : "var(--lumo-error-contrast-color)");
        s.getStyle().set("color",
                ok ? "var(--lumo-success-color)" : "var(--lumo-error-color)");
        if (!ok) {
            s.getElement().setProperty("title",
                    "Если это тег — добавьте # в начале (например, #Tank1). "
                            + "Если строка — заключите в кавычки ('HIGH'). "
                            + "Если число — введите без кавычек.");
        }
        return s;
    }

    /**
     * Валидные значения переменной:
     *   #TagName     — ссылка на существующий тег
     *   100, 3.14    — числовой литерал
     *   'HIGH', "OK" — строковый литерал (в кавычках)
     *   true / false — boolean
     * Голая строка без # и без кавычек НЕ считается валидной (в статусе «?»):
     * пользователь мог перепутать «имя тега» и «строку».
     */
    private boolean isValidValue(String v) {
        if (v == null || v.isBlank()) return false;
        String trimmed = v.trim();
        if (trimmed.startsWith("#")) {
            String name = trimmed.substring(1).trim();
            return !name.isEmpty() && allTagNames.contains(name);
        }
        if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) return true;
        if (trimmed.length() >= 2
                && ((trimmed.startsWith("'") && trimmed.endsWith("'"))
                || (trimmed.startsWith("\"") && trimmed.endsWith("\"")))) return true;
        try { Double.parseDouble(trimmed); return true; }
        catch (NumberFormatException ignored) { }
        // P5: Мини-ТЗ: имя тега можно вводить без '#'
        if (allTagNames.contains(trimmed)) return true;
        return false;
    }

    private HorizontalLayout actionButtons(CalcVarRow row) {
        Button edit = new Button(new Icon(VaadinIcon.EDIT));
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        edit.setTooltipText("Редактировать");
        edit.addClickListener(e -> {
            grid.select(row);        // Vaadin API: select(T), а не setSelectedItem(T, boolean)
            loadRowIntoForm(row);    // гарантируем заполнение формы, если строка уже была выбрана
            updateActionState();
        });

        Button copy = new Button(new Icon(VaadinIcon.COPY));
        copy.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        copy.setTooltipText("Копировать в новую переменную");
        copy.addClickListener(e -> {
            String nv = getNextFreeVar();
            if (nv == null) {
                Notification.show("Нет свободных букв A–Z", 2000, Notification.Position.MIDDLE);
                return;
            }

            String srcVal = row.getValue();
            String newVal = srcVal;
            if (srcVal != null && srcVal.startsWith("#") && srcVal.length() > 1) {
                newVal = "#" + srcVal.substring(1) + "_copy"; // P7: префикс _copy
            }
            rows.add(new CalcVarRow(nv, newVal));

            refreshGrid();
            Notification.show("Скопировано в " + nv, 1500, Notification.Position.BOTTOM_END);
        });

        Button del = new Button(new Icon(VaadinIcon.TRASH));
        del.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
        del.setTooltipText("Удалить");
        del.addClickListener(e -> {
            rows.remove(row);
            if (editingRow == row) clearForm();
            refreshGrid();
            updateActionState();
        });

        HorizontalLayout h = new HorizontalLayout(edit, copy, del);
        h.setSpacing(false);
        return h;
    }

    private void refreshGrid() {
        applyGridFilter();
    }

    private void applyGridFilter() {
        List<CalcVarRow> filtered = rows.stream()
                .filter(r -> varFilterValue.isEmpty()
                        || r.getVariable().toLowerCase().contains(varFilterValue))
                .filter(r -> valFilterValue.isEmpty()
                        || (r.getValue() != null
                        && r.getValue().toLowerCase().contains(valFilterValue)))
                .sorted(Comparator.comparing(CalcVarRow::getVariable))
                .toList();
        grid.setItems(filtered);
        updateActionState();
    }

    private void refreshTagCombo() {
        String f = filterField.getValue() != null ? filterField.getValue().toLowerCase() : "";
        List<String> filtered = allTagNames.stream()
                .filter(n -> n.toLowerCase().contains(f))
                .toList();
        String prev = tagCombo.getValue();
        tagCombo.setItems(filtered);
        if (prev != null && filtered.contains(prev)) tagCombo.setValue(prev);
    }

    private String getNextFreeVar() {
        Set<String> used = rows.stream().map(CalcVarRow::getVariable).collect(Collectors.toSet());
        return ALLOWED_VARS.stream().filter(v -> !used.contains(v)).findFirst().orElse(null);
    }

    // ------------------------------------------------------------------
    // Автонумерация + сохранение
    // ------------------------------------------------------------------

    private void autoNumber() {
        if (rows.isEmpty()) return;

        // Сортируем по значению
        rows.sort(Comparator.comparing(CalcVarRow::getValue,
                Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));

        // Строим мапу замен
        Map<String, String> rename = new HashMap<>();
        for (int i = 0; i < rows.size() && i < ALLOWED_VARS.size(); i++) {
            String old = rows.get(i).getVariable();
            String neu = ALLOWED_VARS.get(i);
            if (!old.equals(neu)) rename.put(old, neu);
            rows.get(i).setVariable(neu);
        }

        if (rename.isEmpty()) {
            Notification.show("Уже упорядочено", 1500, Notification.Position.BOTTOM_END);
            return;
        }

        // Обновляем формулу CALC-тега
        String expr = currentTag.getExpression();
        if (expr != null) {
            // Заменяем по убыванию длины ключа, чтобы #AB не сломало #A
            List<Map.Entry<String, String>> sorted = rename.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()))
                    .toList();
            final Map<String, String> renameMap = new HashMap<>(rename);
            String newExpr = expr;
            // P8: 1) #A..Z -> #Y
            newExpr = Pattern.compile("#([A-Z])\\b").matcher(newExpr).replaceAll(
                    m -> "#" + renameMap.getOrDefault(m.group(1), m.group(1)));
            // P8: 2) <fn>('X') -> <fn>('Y') для функций качества
            newExpr = Pattern.compile(
                            "(quality|isGood|isBad|isUncertain|timestamp)\\s*\\(\\s*(['\"])([A-Z])\\2\\s*\\)")
                    .matcher(newExpr)
                    .replaceAll(m -> m.group(1) + "(" + m.group(2)
                            + renameMap.getOrDefault(m.group(3), m.group(3)) + m.group(2) + ")");
            currentTag.setExpression(newExpr);
        }

        clearForm();
        refreshGrid();
        Notification.show("Автонумерация выполнена. Формула обновлена.", 3000,
                Notification.Position.BOTTOM_END);
    }

    private void doSave() {
        // Уникальность
        long distinct = rows.stream().map(CalcVarRow::getVariable).distinct().count();
        if (distinct != rows.size()) {
            Notification.show("Ошибка: дублирующиеся имена переменных", 3000,
                    Notification.Position.MIDDLE);
            return;
        }

        // Собираем JSON
        Map<String, String> map = new LinkedHashMap<>();
        rows.stream().sorted(Comparator.comparing(CalcVarRow::getVariable))
                .forEach(r -> map.put(r.getVariable(), r.getValue()));

        try {
            String json = mapper.writeValueAsString(map);
            onSave.accept(json);
            close();
            Notification.show("Переменные сохранены", 2000, Notification.Position.BOTTOM_END);
        } catch (Exception e) {
            Notification.show("Ошибка сериализации JSON: " + e.getMessage(), 4000,
                    Notification.Position.MIDDLE);
        }
    }

    // ------------------------------------------------------------------
    // Модель
    // ------------------------------------------------------------------

    private static class CalcVarRow {
        private String variable;
        private String value;

        CalcVarRow(String variable, String value) {
            this.variable = variable;
            this.value = value;
        }

        public String getVariable() { return variable; }
        public void setVariable(String variable) { this.variable = variable; }
        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
    }
}