package com.opcproxy.ui.views;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.history.HistoryQueryService.FlaggedSample;
import com.opcproxy.history.HistoryQueryService.Processed;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.ui.TagValueFormatter;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.datetimepicker.DateTimePicker;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Image;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.FlexLayout;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * H-4/H-4c: ретроспектива тега в трёх независимых аккордеон-панелях (Details).
 *
 * <p>Раскладка:
 * <ol>
 *   <li><b>Данные</b> — Период, Режим, Макс. точек;</li>
 *   <li><b>График</b> — Стиль, Уставки, Имитация, Качество, Сетка, Заливка,
 *       Сброс вида, CSV, SVG, диаграмма, легенда;</li>
 *   <li><b>Таблица и выгрузка</b> — Начало/Конец, Агрегат, Интервал,
 *       статистика, таблица, CSV-текст, Копировать.</li>
 * </ol>
 *
 * <p>Details вместо Accordion: несколько панелей открыты одновременно,
 * поэтому график виден при правке настроек. Заголовки панелей живые —
 * свёрнутая секция всё равно показывает текущее состояние.
 * «Обновить»/«Закрыть» вынесены в постоянную панель действий.
 */
public class HistoryChartDialog extends Dialog {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String REAL_COLOR = "#1e88e5";
    private static final String SIM_COLOR = "#8e24aa";
    private static final String UNCERTAIN_COLOR = "#fb8c00";
    private static final String BAD_COLOR = "#e53935";
    private static final String DEFAULT_HIGH = "#e53935";
    private static final String DEFAULT_LOW = "#1e88e5";



    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter AXIS_TIME =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter AXIS_DAY =
            DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());

    private static final int CHART_W = 980;
    private static final int CHART_H = 340;
    private static final int MAX_POINTS_HARD_CAP = 50_000;

    private static final int EXPORT_HEADER_H = 58;
    private static final int LEGEND_ROW_H = 20;
    private static final int LEGEND_PAD = 14;

    private enum Preset {
        M15("15 минут", Duration.ofMinutes(15)),
        H1("1 час", Duration.ofHours(1)),
        H8("8 часов", Duration.ofHours(8)),
        D1("24 часа", Duration.ofHours(24)),
        D7("7 дней", Duration.ofDays(7)),
        CUSTOM("Свой диапазон", null);

        final String label;
        final Duration span;
        Preset(String label, Duration span) { this.label = label; this.span = span; }
    }
    /** Элемент встроенной легенды экспортируемого SVG. */
    private record LegendItem(String color, boolean dashed, boolean dot, String label) {}

    private record Point(Instant ts, Double num, String text, String quality, boolean sim) {
        String display() {
            if (num != null) {
                return num == Math.rint(num) && !num.isInfinite()
                        ? String.valueOf(num.longValue())
                        : String.format(Locale.ROOT, "%.4f", num);
            }
            return text == null ? "—" : text;
        }
    }

    private record AlarmLevel(String label, double value, String color, boolean high, String note) {}

    private record Axis(double lo, double hi, double step, int decimals, List<Double> ticks) {}

    private final transient HistoryQueryService service;
    private final Tag tag;

    // --- группа 1: данные ---
    private final ComboBox<Preset> presetBox = new ComboBox<>("Период");
    private final ComboBox<String> modeBox = new ComboBox<>("Режим");
    private final IntegerField maxValuesField = new IntegerField("Макс. точек");

    // --- группа 2: вид ---
    private final ComboBox<String> styleBox = new ComboBox<>("Стиль");
    private final Checkbox showAlarms = new Checkbox("Уставки");
    private final Checkbox showSim = new Checkbox("Имитация");
    private final Checkbox showQuality = new Checkbox("Качество");
    private final Checkbox showGrid = new Checkbox("Сетка");
    private final Checkbox showFill = new Checkbox("Заливка");
    private final Button resetViewBtn = new Button("Сброс вида", VaadinIcon.ERASER.create());
    private final Button csvBtn = new Button("CSV", VaadinIcon.FILE_TEXT_O.create());
    private final Button svgBtn = new Button("SVG", VaadinIcon.DOWNLOAD.create());
    private final Image chart = new Image();
    private final FlexLayout legend = new FlexLayout();

    // --- группа 3: прочее ---
    private final DateTimePicker startPicker = new DateTimePicker("Начало");
    private final DateTimePicker endPicker = new DateTimePicker("Конец");
    private final Button startNowBtn = new Button(VaadinIcon.CLOCK.create());
    private final Button endNowBtn = new Button(VaadinIcon.CLOCK.create());
    private final ComboBox<String> aggregateBox = new ComboBox<>("Агрегат");
    private final IntegerField intervalField = new IntegerField("Интервал, с");
    private final Span stats = new Span();
    private final Grid<Point> grid = new Grid<>();
    private final TextArea csvArea = new TextArea("CSV (разделитель ';')");
    private final Button copyBtn = new Button("Копировать", VaadinIcon.COPY.create());

    // --- постоянная панель действий ---
    private final Button refreshBtn = new Button("Обновить", VaadinIcon.REFRESH.create());
    private final Span meta = new Span();

    // --- аккордеоны ---
    private final Details dataPanel = new Details();
    private final Details viewPanel = new Details();
    private final Details extraPanel = new Details();

    private volatile boolean loading;
    private List<Point> points = List.of();
    private boolean aggregateMode;
    private String currentSvg = "";
    private String lastRange = "";
    private List<Point> lastNumeric = List.of();
    private List<AlarmLevel> lastLevels = List.of();
    private boolean lastBoolRaw;
    private String lastMessage = "Нет данных";

    public HistoryChartDialog(HistoryQueryService service, Tag tag) {
        this.service = service;
        this.tag = tag;

        setHeaderTitle("История: " + tag.getName());
        setWidth("1120px");
        setHeight("840px");
        setResizable(true);
        setDraggable(true);
        setCloseOnEsc(true);
        setCloseOnOutsideClick(false);

        buildDataControls();
        buildViewControls();
        buildExtraControls();
        buildPanels();

        VerticalLayout root = new VerticalLayout(actionBar(), dataPanel, viewPanel, extraPanel);
        root.setPadding(false);
        root.setSpacing(true);
        root.setSizeFull();
        root.getStyle().set("overflow-y", "auto");
        add(root);

        Button close = new Button("Закрыть", e -> close());
        close.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        getFooter().add(close);

        refreshSummaries();
        reload();
    }

    // ------------------------------------------------------------------
    // Постоянная панель действий
    // ------------------------------------------------------------------

    private Component actionBar() {
        meta.setText(tag.getDataType() + " · " + nz(tag.getSourceItemId())
                + (Boolean.TRUE.equals(tag.getHistorize()) ? "" : " · ⚠ историзация выключена")
                + (service.simulationFlagsAvailable() ? "" : " · ⚠ нет колонки sim (V11)"));
        meta.getStyle().set("color", "var(--lumo-secondary-text-color)")
                .set("font-size", "var(--lumo-font-size-s)");

        refreshBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        refreshBtn.setTooltipText("Применить настройки данных (период, режим, лимит)");
        refreshBtn.addClickListener(e -> reload());

        Button closeTop = new Button("Закрыть", VaadinIcon.CLOSE_SMALL.create(), e -> close());
        closeTop.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        FlexLayout bar = new FlexLayout(meta, refreshBtn, closeTop);
        bar.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.getStyle().set("gap", "12px").set("width", "100%")
                .set("padding", "6px 8px")
                .set("background", "var(--lumo-contrast-5pct)")
                .set("border-radius", "var(--lumo-border-radius-m)");
        bar.setFlexGrow(1, meta);
        return bar;
    }

    private static FlexLayout wrapRow(Component... items) {
        FlexLayout f = new FlexLayout(items);
        f.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        f.setAlignItems(FlexComponent.Alignment.BASELINE);
        f.getStyle().set("gap", "12px").set("width", "100%");
        return f;
    }

    private static VerticalLayout group(Component... items) {
        VerticalLayout v = new VerticalLayout(items);
        v.setPadding(false);
        v.setSpacing(true);
        v.setWidthFull();
        return v;
    }

    // ------------------------------------------------------------------
    // Сборка трёх панелей
    // ------------------------------------------------------------------

    private void buildPanels() {
        // 1. Данные: период, режим, лимит + диапазон и агрегация
        FlexLayout row1 = wrapRow(presetBox, modeBox, maxValuesField);
        FlexLayout row2 = wrapRow(startPicker, startNowBtn, endPicker, endNowBtn);
        row2.setAlignItems(FlexComponent.Alignment.END);
        FlexLayout row3 = wrapRow(aggregateBox, intervalField);
        dataPanel.add(group(row1, row2, row3));
        dataPanel.setWidthFull();
        dataPanel.setOpened(false);

        // 2. График
        FlexLayout viewTools = wrapRow(styleBox, showAlarms, showSim, showQuality,
                showGrid, showFill, resetViewBtn, csvBtn, svgBtn);
        viewTools.setAlignItems(FlexComponent.Alignment.CENTER);
        viewPanel.add(group(viewTools, chart, legend));
        viewPanel.setWidthFull();
        viewPanel.setOpened(true);

        // 3. Таблица и выгрузка
        extraPanel.add(group(stats, grid, csvArea, wrapRow(copyBtn)));
        extraPanel.setWidthFull();
        extraPanel.setOpened(false);
    }

    private void refreshSummaries() {
        Preset p = presetBox.getValue() == null ? Preset.H1 : presetBox.getValue();
        boolean agg = "Агрегаты".equals(modeBox.getValue());
        String dataSummary = "Данные · " + p.label + " · " + (agg ? "Агрегаты" : "Raw");
        if (agg) {
            dataSummary += " · " + aggregateBox.getValue() + " / "
                    + (intervalField.getValue() == null ? 60 : intervalField.getValue()) + " с";
        } else {
            dataSummary += " · до " + (maxValuesField.getValue() == null ? 5000 : maxValuesField.getValue())
                    + " точек";
        }
        if (p == Preset.CUSTOM) {
            LocalDateTime s = startPicker.getValue();
            LocalDateTime e = endPicker.getValue();
            if (s != null && e != null && e.isAfter(s)) {
                dataSummary += " · " + TS.format(s.atZone(ZoneId.systemDefault()).toInstant())
                        + " → " + TS.format(e.atZone(ZoneId.systemDefault()).toInstant());
            } else {
                dataSummary += " · ⚠ диапазон не задан";
            }
        }
        dataPanel.setSummaryText(dataSummary);

        String style = resolveStyle(tag.getDataType() == DataType.BOOLEAN && !aggregateMode);
        String viewSummary = "График · " + style;
        if (points.isEmpty()) {
            viewSummary += " · нет данных";
        } else {
            viewSummary += " · " + points.size() + " точек";
            long sim = points.stream().filter(Point::sim).count();
            if (sim > 0) viewSummary += " · SIM " + sim;
        }
        viewPanel.setSummaryText(viewSummary);

        String extraSummary = "Таблица и выгрузка · " + points.size() + " строк";
        if (!points.isEmpty()) {
            long good = points.stream()
                    .filter(x -> x.quality() != null && x.quality().startsWith("Good")).count();
            extraSummary += " · Good " + (good * 100 / points.size()) + "%";
        }
        if (csvArea.isVisible()) extraSummary += " · CSV открыт";
        extraPanel.setSummaryText(extraSummary);
    }
    // ------------------------------------------------------------------
    // Группа 1: данные
    // ------------------------------------------------------------------

    private void buildDataControls() {
        presetBox.setItems(Preset.values());
        presetBox.setItemLabelGenerator(p -> p.label);
        presetBox.setValue(Preset.H1);
        presetBox.setWidth("190px");
        presetBox.addValueChangeListener(e -> {
            boolean custom = e.getValue() == Preset.CUSTOM;
            setRangeVisible(custom);
            if (custom) {
                // предзаполняем окно, чтобы поля не были пустыми
                if (startPicker.getValue() == null && endPicker.getValue() == null) {
                    LocalDateTime now = LocalDateTime.now().withNano(0);
                    endPicker.setValue(now);
                    startPicker.setValue(now.minusHours(1));
                }
                validateRange();
            } else {
                clearRangeErrors();
                reload();
            }
            refreshSummaries();
        });

        modeBox.setItems("Raw", "Агрегаты");
        modeBox.setValue("Raw");
        modeBox.setWidth("150px");
        modeBox.addValueChangeListener(e -> {
            boolean agg = "Агрегаты".equals(e.getValue());
            aggregateBox.setVisible(agg);
            intervalField.setVisible(agg);
            maxValuesField.setVisible(!agg);
            refreshSummaries();
        });

        maxValuesField.setMin(1);
        maxValuesField.setMax(MAX_POINTS_HARD_CAP);
        maxValuesField.setValue(5000);
        maxValuesField.setWidth("150px");
        maxValuesField.setTooltipText("Точки берутся от начала диапазона; при превышении видна начальная часть");
        maxValuesField.addValueChangeListener(e -> refreshSummaries());

        buildRangeControls();
    }
    // ------------------------------------------------------------------
    // Диапазон и агрегация — живут в панели «Данные»
    // ------------------------------------------------------------------

    private void buildRangeControls() {
        startPicker.setLabel("Начало");
        endPicker.setLabel("Конец");
        startPicker.setWidth("230px");
        endPicker.setWidth("230px");
        startPicker.setStep(Duration.ofSeconds(1));
        endPicker.setStep(Duration.ofSeconds(1));

        styleNowButton(startNowBtn, "Подставить текущее время в «Начало»");
        styleNowButton(endNowBtn, "Подставить текущее время в «Конец»");

        startNowBtn.addClickListener(e -> {
            startPicker.setValue(LocalDateTime.now().withNano(0));
            validateRange();
            refreshSummaries();
        });
        endNowBtn.addClickListener(e -> {
            endPicker.setValue(LocalDateTime.now().withNano(0));
            validateRange();
            refreshSummaries();
        });

        startPicker.addValueChangeListener(e -> {
            validateRange();
            refreshSummaries();
        });
        endPicker.addValueChangeListener(e -> {
            validateRange();
            refreshSummaries();
        });

        aggregateBox.setItems("Average", "Minimum", "Maximum", "Count", "TimeAverage");
        aggregateBox.setValue("Average");
        aggregateBox.setWidth("160px");
        aggregateBox.setVisible(false);
        aggregateBox.addValueChangeListener(e -> refreshSummaries());

        intervalField.setMin(1);
        intervalField.setMax(86_400);
        intervalField.setValue(60);
        intervalField.setWidth("140px");
        intervalField.setVisible(false);
        intervalField.setTooltipText("Бакеты отсчитываются от «Начала»; пустые интервалы = Bad_NoData");
        intervalField.addValueChangeListener(e -> refreshSummaries());

        setRangeVisible(false);
    }

    private static void styleNowButton(Button b, String tooltip) {
        b.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        b.setTooltipText(tooltip);
        b.setVisible(false);
    }

    private void setRangeVisible(boolean visible) {
        startPicker.setVisible(visible);
        endPicker.setVisible(visible);
        startNowBtn.setVisible(visible);
        endNowBtn.setVisible(visible);
    }

    /**
     * Проверка диапазона: конец обязан быть строго позже начала (дата и время).
     * Календарь дополнительно ограничивается min/max, чтобы неверную дату
     * нельзя было выбрать мышью; ручной ввод подсвечивается как ошибка.
     */
    private boolean validateRange() {
        if (presetBox.getValue() != Preset.CUSTOM) {
            clearRangeErrors();
            return true;
        }
        LocalDateTime s = startPicker.getValue();
        LocalDateTime e = endPicker.getValue();

        startPicker.setMax(e);   // начало не позже конца
        endPicker.setMin(s);     // конец не раньше начала

        boolean ok = true;
        if (s == null) {
            startPicker.setInvalid(true);
            startPicker.setErrorMessage("Укажите начало");
            ok = false;
        } else {
            startPicker.setInvalid(false);
        }
        if (e == null) {
            endPicker.setInvalid(true);
            endPicker.setErrorMessage("Укажите конец");
            ok = false;
        } else if (s != null && !e.isAfter(s)) {
            endPicker.setInvalid(true);
            endPicker.setErrorMessage("Конец должен быть позже начала");
            ok = false;
        } else {
            endPicker.setInvalid(false);
        }
        refreshBtn.setEnabled(ok && !loading);
        return ok;
    }

    private void clearRangeErrors() {
        startPicker.setInvalid(false);
        endPicker.setInvalid(false);
        startPicker.setMax(null);
        endPicker.setMin(null);
        refreshBtn.setEnabled(!loading);
    }
    // ------------------------------------------------------------------
    // Группа 2: вид
    // ------------------------------------------------------------------
    private void buildViewControls() {
        styleBox.setItems("Авто", "Линия", "Ступени", "Точки");
        styleBox.setValue("Авто");
        styleBox.setWidth("140px");
        styleBox.setTooltipText("Авто: ступени для BOOLEAN, линия для остальных");
        styleBox.addValueChangeListener(ev -> renderFromCache());

        showAlarms.setValue(true);
        showSim.setValue(true);
        showQuality.setValue(true);
        showGrid.setValue(true);
        showFill.setValue(true);
        showAlarms.setTooltipText("Горизонтальные линии уставок цветом аларма + зоны");
        showSim.setTooltipText("Имитированные участки: пунктир и фоновая полоса");
        showFill.setTooltipText("Заливка под кривой (для BOOLEAN — области TRUE)");
        for (Checkbox c : List.of(showAlarms, showSim, showQuality, showGrid, showFill)) {
            c.addValueChangeListener(ev -> renderFromCache());
        }

        resetViewBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        resetViewBtn.addClickListener(ev -> {
            styleBox.setValue("Авто");
            showAlarms.setValue(true);
            showSim.setValue(true);
            showQuality.setValue(true);
            showGrid.setValue(true);
            showFill.setValue(true);
            renderFromCache();
        });

        csvBtn.setTooltipText("Показать CSV в панели «Таблица и выгрузка»");
        csvBtn.addClickListener(ev -> {
            boolean show = !csvArea.isVisible();
            csvArea.setVisible(show);
            copyBtn.setVisible(show);
            if (show) extraPanel.setOpened(true);
            refreshSummaries();
        });

        svgBtn.setTooltipText("Скачать SVG: имя тега, время формирования, легенда и уставки");
        svgBtn.addClickListener(ev -> {
            String svg = exportSvg();
            if (svg == null || svg.isEmpty()) {
                Notification.show("График ещё не построен", 2000, Notification.Position.BOTTOM_END);
                return;
            }
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            String name = "history-" + tag.getName().replaceAll("[^A-Za-z0-9._-]", "_")
                    + "-" + stamp + ".svg";
            UI.getCurrent().getPage().executeJs(
                    "const a=document.createElement('a');a.href=$0;a.download=$1;"
                            + "document.body.appendChild(a);a.click();a.remove();",
                    dataUri(svg), name);
        });

        chart.setWidth("100%");
        chart.getElement().setAttribute("alt", "Тренд тега " + tag.getName());
        chart.getStyle().set("border", "1px solid var(--lumo-contrast-20pct)")
                .set("border-radius", "var(--lumo-border-radius-m)")
                .set("background", "#ffffff");

        legend.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        legend.getStyle().set("gap", "14px").set("width", "100%");
    }
    // ------------------------------------------------------------------
    // Самодостаточный SVG для выгрузки
    // ------------------------------------------------------------------

    private String exportSvg() {
        if (lastMessage == null && lastNumeric.size() >= 2) {
            return renderSvg(lastNumeric, lastLevels, lastBoolRaw, true);
        }
        // графика нет — файл всё равно содержит шапку, время и перечень уставок
        List<LegendItem> items = legendItems(alarmLevels(), List.of());
        StringBuilder s = new StringBuilder(2048);
        openSvg(s, EXPORT_HEADER_H + CHART_H + legendHeight(items));
        appendHeader(s, subtitle());
        s.append("<text x='50%' y='").append(EXPORT_HEADER_H + CHART_H / 2)
                .append("' font-size='14' font-family='sans-serif' fill='#9e9e9e' text-anchor='middle'>")
                .append(esc(lastMessage == null ? "Нет данных" : lastMessage)).append("</text>");
        appendLegend(s, items, EXPORT_HEADER_H + CHART_H);
        s.append("</svg>");
        return s.toString();
    }

    private static void openSvg(StringBuilder s, int height) {
        s.append("<svg xmlns='http://www.w3.org/2000/svg' width='").append(CHART_W)
                .append("' height='").append(height).append("'>")
                .append("<rect width='100%' height='100%' fill='#ffffff'/>");
    }

    private String subtitle() {
        return tag.getDataType() + " · " + nz(tag.getSourceItemId())
                + " · " + (aggregateMode ? "Агрегаты" : "Raw")
                + " · " + resolveStyle(lastBoolRaw)
                + " · точек: " + points.size();
    }

    /** Шапка: слева имя тега и параметры, справа — время формирования и период. */
    private void appendHeader(StringBuilder s, String subtitle) {
        int rightX = CHART_W - 16;
        s.append("<text x='16' y='24' font-size='15' font-family='sans-serif' font-weight='700' fill='#263238'>")
                .append(esc(fit(tag.getName(), 46))).append("</text>");
        s.append("<text x='16' y='42' font-size='11' font-family='sans-serif' fill='#607d8b'>")
                .append(esc(fit(subtitle, 64))).append("</text>");
        s.append("<text x='").append(rightX).append("' y='24' font-size='11' font-family='sans-serif' ")
                .append("fill='#37474f' text-anchor='end'>")
                .append(esc("Сформировано: " + TS.format(Instant.now()) + " " + ZoneId.systemDefault().getId()))
                .append("</text>");
        s.append("<text x='").append(rightX).append("' y='42' font-size='11' font-family='sans-serif' ")
                .append("fill='#607d8b' text-anchor='end'>")
                .append(esc(fit("Период: " + lastRange, 64))).append("</text>");
        s.append("<line x1='16' y1='52' x2='").append(rightX).append("' y2='52' ")
                .append("stroke='#e0e0e0' stroke-width='1'/>");
    }

    private List<LegendItem> legendItems(List<AlarmLevel> levels, List<Point> pts) {
        List<LegendItem> items = new ArrayList<>();
        items.add(new LegendItem(REAL_COLOR, false, false, "Реальные данные"));
        if (pts.stream().anyMatch(Point::sim)) {
            items.add(new LegendItem(SIM_COLOR, true, false, "Имитация (симулятор)"));
        }
        for (AlarmLevel a : levels) {
            items.add(new LegendItem(a.color(), true, false,
                    "Уставка " + a.label() + " = " + plain(a.value()) + a.note()));
        }
        items.add(new LegendItem(UNCERTAIN_COLOR, false, true, "Uncertain"));
        items.add(new LegendItem(BAD_COLOR, false, true, "Bad"));
        return items;
    }

    private static double legendItemWidth(LegendItem it) {
        return 30 + it.label().length() * 6.2 + 20;
    }

    private static int legendHeight(List<LegendItem> items) {
        if (items.isEmpty()) return 0;
        int rows = 1;
        double x = 16;
        double limit = CHART_W - 16;
        for (LegendItem it : items) {
            double w = legendItemWidth(it);
            if (x + w > limit) { rows++; x = 16; }
            x += w;
        }
        return LEGEND_PAD + rows * LEGEND_ROW_H + 6;
    }

    private void appendLegend(StringBuilder s, List<LegendItem> items, int y0) {
        if (items.isEmpty()) return;
        s.append("<line x1='16' y1='").append(y0).append("' x2='").append(CHART_W - 16)
                .append("' y2='").append(y0).append("' stroke='#e0e0e0' stroke-width='1'/>");
        double x = 16;
        int row = 0;
        double limit = CHART_W - 16;
        for (LegendItem it : items) {
            double w = legendItemWidth(it);
            if (x + w > limit) { row++; x = 16; }
            int cy = y0 + LEGEND_PAD + row * LEGEND_ROW_H + 6;
            if (it.dot()) {
                s.append("<circle cx='").append((int) (x + 6)).append("' cy='").append(cy - 4)
                        .append("' r='4' fill='").append(it.color()).append("'/>");
            } else {
                s.append("<line x1='").append((int) x).append("' y1='").append(cy - 4)
                        .append("' x2='").append((int) (x + 22)).append("' y2='").append(cy - 4)
                        .append("' stroke='").append(it.color()).append("' stroke-width='2'")
                        .append(it.dashed() ? " stroke-dasharray='6 4'" : "").append("/>");
            }
            s.append("<text x='").append((int) (x + 30)).append("' y='").append(cy)
                    .append("' font-size='11' font-family='sans-serif' fill='#455a64'>")
                    .append(esc(it.label())).append("</text>");
            x += w;
        }
    }

    private static String fit(String s, int maxChars) {
        if (s == null) return "";
        return s.length() <= maxChars ? s : s.substring(0, Math.max(1, maxChars - 1)) + "…";
    }
    // ------------------------------------------------------------------
    // Группа 3: прочее
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Загрузка
    // ------------------------------------------------------------------
    private void buildExtraControls() {
        stats.getStyle().set("font-size", "var(--lumo-font-size-s)")
                .set("color", "var(--lumo-secondary-text-color)");
        grid.addColumn(p -> TS.format(p.ts())).setHeader("Время").setFlexGrow(1);
        // D-DT: DATETIME в архиве хранится как epoch-millis (num) → человекочитаемая дата
        grid.addColumn(p -> tag.getDataType() == DataType.DATETIME && p.num() != null
                ? TagValueFormatter.format(p.num(), DataType.DATETIME)
                : p.display()).setHeader("Значение").setFlexGrow(0).setWidth("150px");
        grid.addComponentColumn(p -> {
            Span s = new Span(nz(p.quality()));
            s.getStyle().set("color", qualityColor(p.quality()));
            return s;
        }).setHeader("Качество").setFlexGrow(0).setWidth("150px");
        grid.addComponentColumn(p -> {
            Span s = new Span(p.sim() ? "SIM" : "DA");
            s.getStyle().set("font-size", "var(--lumo-font-size-xxs)")
                    .set("font-weight", "700")
                    .set("color", p.sim() ? SIM_COLOR : "var(--lumo-tertiary-text-color)");
            return s;
        }).setHeader("Источник").setFlexGrow(0).setWidth("90px");
        grid.setHeight("240px");
        csvArea.setWidthFull();
        csvArea.setReadOnly(true);
        csvArea.setHeight("150px");
        csvArea.setVisible(false);
        copyBtn.setVisible(false);
        copyBtn.addClickListener(e -> {
            UI.getCurrent().getPage().executeJs("navigator.clipboard.writeText($0)", csvArea.getValue());
            Notification.show("CSV скопирован в буфер обмена", 2000, Notification.Position.BOTTOM_END);
        });
    }
    private void reload() {
        if (loading) return;

        Instant start;
        Instant end;
        Preset p = presetBox.getValue() == null ? Preset.H1 : presetBox.getValue();
        if (p == Preset.CUSTOM) {
            if (!validateRange()) {
                dataPanel.setOpened(true);
                Notification.show("Проверьте диапазон: конец должен быть позже начала",
                        2500, Notification.Position.MIDDLE);
                return;
            }
            start = startPicker.getValue().atZone(ZoneId.systemDefault()).toInstant();
            end = endPicker.getValue().atZone(ZoneId.systemDefault()).toInstant();
        } else {
            end = Instant.now();
            start = end.minus(p.span);
        }
        if (!start.isBefore(end)) {
            Notification.show("Начало должно быть раньше конца", 2500, Notification.Position.MIDDLE);
            return;
        }

        boolean agg = "Агрегаты".equals(modeBox.getValue());
        String aggName = aggregateBox.getValue() == null ? "Average" : aggregateBox.getValue();
        int intervalMs = (intervalField.getValue() == null ? 60 : intervalField.getValue()) * 1000;
        int max = Math.max(1, Math.min(MAX_POINTS_HARD_CAP,
                maxValuesField.getValue() == null ? 5000 : maxValuesField.getValue()));

        final Instant fStart = start;
        final Instant fEnd = end;
        final int fMax = max;
        final long tagId = tag.getId();
        final String range = TS.format(fStart) + " → " + TS.format(fEnd);

        loading = true;
        refreshBtn.setEnabled(false);
        stats.setText("Загрузка…");

        UI ui = UI.getCurrent();
        Thread.ofVirtual().name("history-ui-" + tagId).start(() -> {
            try {
                List<Point> loaded = agg
                        ? fetchProcessed(tagId, fStart, fEnd, intervalMs, aggName)
                        : fetchRaw(tagId, fStart, fEnd, fMax);
                ui.access(() -> {
                    points = loaded;
                    aggregateMode = agg;
                    lastRange = range;
                    loading = false;
                    validateRange();
                    grid.setItems(points);
                    csvArea.setValue(toCsv(points));
                    renderFromCache();
                });
            } catch (Exception ex) {
                ui.access(() -> {
                    points = List.of();
                    loading = false;
                    validateRange();
                    grid.setItems(List.of());
                    csvArea.setValue("");
                    stats.getStyle().set("color", "var(--lumo-error-text-color)");
                    stats.setText("Ошибка: " + (ex.getMessage() == null
                            ? ex.getClass().getSimpleName() : ex.getMessage()));
                    currentSvg = placeholderSvg("Ошибка загрузки");
                    chart.setSrc(dataUri(currentSvg));
                    legend.removeAll();
                    refreshSummaries();
                });
            }
        });
    }
    private List<Point> fetchRaw(long tagId, Instant start, Instant end, int max) {
        boolean flags = service.simulationFlagsAvailable();
        boolean tagSim = Boolean.TRUE.equals(tag.getSimulated());
        List<Point> out = new ArrayList<>();
        for (FlaggedSample s : service.rawFlagged(tagId, start, end, max)) {
            boolean sim = s.sim();
            if (!flags && tagSim && s.quality() != null && s.quality().startsWith("Uncertain")) {
                sim = true;
            }
            out.add(new Point(s.ts(), s.num(), s.txt(), s.quality(), sim));
        }
        return out;
    }

    private List<Point> fetchProcessed(long tagId, Instant start, Instant end,
                                       int intervalMs, String agg) {
        Processed pr = service.processed(tagId, start, end, intervalMs, agg);
        if (pr.errorStatus() != null) {
            throw new IllegalStateException("Агрегация отклонена: StatusCode 0x"
                    + Long.toHexString(pr.errorStatus()));
        }
        Set<Integer> simBuckets = service.simulatedBuckets(tagId, start, end, intervalMs);
        List<Point> out = new ArrayList<>();
        int i = 0;
        for (DataValue v : pr.values()) {
            DateTime dt = v.getSourceTime() != null ? v.getSourceTime() : v.getServerTime();
            Instant ts = dt == null ? Instant.now() : Instant.ofEpochMilli(dt.getJavaTime());
            Object raw = v.getValue() == null ? null : v.getValue().getValue();
            Double num = null;
            String txt = null;
            if (raw instanceof Number n) num = n.doubleValue();
            else if (raw instanceof Boolean b) num = b ? 1.0 : 0.0;
                // D-DT: HistoryQueryService.cast для DATETIME возвращает Milo DateTime
            else if (raw instanceof DateTime d) num = d.isNull() ? null : (double) d.getJavaTime();
            else if (raw != null) txt = String.valueOf(raw);
            out.add(new Point(ts, num, txt, statusText(v.getStatusCode()), simBuckets.contains(i)));
            i++;
        }
        return out;
    }
    // ------------------------------------------------------------------
    // Отрисовка из кэша
    // ------------------------------------------------------------------

    private void renderFromCache() {
        stats.getStyle().set("color", "var(--lumo-secondary-text-color)");

        if (points.isEmpty()) {
            lastNumeric = List.of();
            lastLevels = List.of();
            lastBoolRaw = false;
            lastMessage = "Нет данных за выбранный период";
            stats.setText(lastMessage);
            currentSvg = placeholderSvg(lastMessage);
            chart.setSrc(dataUri(currentSvg));
            legend.removeAll();
            refreshSummaries();
            return;
        }

        List<Point> numeric = points.stream().filter(pt -> pt.num() != null).toList();
        boolean boolRaw = tag.getDataType() == DataType.BOOLEAN && !aggregateMode;
        List<AlarmLevel> levels = Boolean.TRUE.equals(showAlarms.getValue()) ? alarmLevels() : List.of();

        boolean canDraw = tag.getDataType() != DataType.STRING
                && tag.getDataType() != DataType.DATETIME
                && numeric.size() >= 2;

        lastNumeric = canDraw ? numeric : List.of();
        lastLevels = levels;
        lastBoolRaw = boolRaw;

        if (!canDraw) {
            lastMessage = numeric.size() < 2
                    ? "Недостаточно числовых точек для графика"
                    : "Тип " + tag.getDataType() + " — график не строится, см. таблицу";
            currentSvg = placeholderSvg(lastMessage);
        } else {
            lastMessage = null;
            currentSvg = renderSvg(numeric, levels, boolRaw, false);
        }
        chart.setSrc(dataUri(currentSvg));
        rebuildLegend(levels, numeric);
        rebuildStats(numeric, boolRaw);
        refreshSummaries();
    }
    private String renderSvg(List<Point> pts, List<AlarmLevel> levels, boolean boolRaw, boolean export) {
        String style = resolveStyle(boolRaw);

        double dataMin = pts.stream().mapToDouble(Point::num).min().orElse(0);
        double dataMax = pts.stream().mapToDouble(Point::num).max().orElse(1);
        double span = Math.max(1e-9, dataMax - dataMin);
        List<AlarmLevel> inRange = new ArrayList<>();
        List<AlarmLevel> outRange = new ArrayList<>();
        for (AlarmLevel a : levels) {
            if (boolRaw && (a.value() == 0 || a.value() == 1)) continue;
            if (a.value() >= dataMin - span * 0.25 && a.value() <= dataMax + span * 0.25) inRange.add(a);
            else outRange.add(a);
        }

        Axis ax;
        if (boolRaw) {
            ax = new Axis(0, 1, 1, 0, List.of(0.0, 1.0));
        } else {
            List<Double> vals = new ArrayList<>();
            for (Point p : pts) vals.add(p.num());
            for (AlarmLevel a : inRange) vals.add(a.value());
            ax = buildAxis(vals, integerAxis(pts));
        }

        int maxChars = 5;
        for (Double t : ax.ticks()) maxChars = Math.max(maxChars, yLabel(t, ax, boolRaw).length());
        int left = Math.max(58, Math.min(130, 18 + 7 * maxChars));
        int right = 96, top = 20, bottom = 42;
        int pw = CHART_W - left - right;
        int ph = CHART_H - top - bottom;

        long t0 = pts.get(0).ts().toEpochMilli();
        long t1 = pts.get(pts.size() - 1).ts().toEpochMilli();
        if (t1 <= t0) t1 = t0 + 1;
        DateTimeFormatter axisFmt = (t1 - t0) > Duration.ofDays(2).toMillis() ? AXIS_DAY : AXIS_TIME;

        // экспорт: шапка сверху + легенда снизу; график сдвигается группой translate
        int headerH = export ? EXPORT_HEADER_H : 0;
        List<LegendItem> items = export ? legendItems(alarmLevels(), pts) : List.of();
        int legendH = export ? legendHeight(items) : 0;

        StringBuilder s = new StringBuilder(8192);
        openSvg(s, headerH + CHART_H + legendH);
        if (export) appendHeader(s, subtitle());
        s.append("<g transform='translate(0,").append(headerH).append(")'>");

        if (Boolean.TRUE.equals(showSim.getValue())) {
            int i = 0;
            while (i < pts.size()) {
                if (!pts.get(i).sim()) { i++; continue; }
                int j = i;
                while (j + 1 < pts.size() && pts.get(j + 1).sim()) j++;
                long from = pts.get(i).ts().toEpochMilli();
                long to = (j + 1 < pts.size()) ? pts.get(j + 1).ts().toEpochMilli() : t1;
                int x0 = px(from, t0, t1, left, pw);
                int x1 = Math.max(x0 + 1, px(to, t0, t1, left, pw));
                s.append("<rect x='").append(x0).append("' y='").append(top)
                        .append("' width='").append(x1 - x0).append("' height='").append(ph)
                        .append("' fill='").append(SIM_COLOR).append("' fill-opacity='0.07'/>");
                i = j + 1;
            }
        }

        for (AlarmLevel a : inRange) {
            int y = py(a.value(), ax, top, ph);
            int y0 = a.high() ? top : y;
            int h = a.high() ? Math.max(0, y - top) : Math.max(0, top + ph - y);
            if (h > 0) {
                s.append("<rect x='").append(left).append("' y='").append(y0)
                        .append("' width='").append(pw).append("' height='").append(h)
                        .append("' fill='").append(a.color()).append("' fill-opacity='0.06'/>");
            }
        }

        if (Boolean.TRUE.equals(showGrid.getValue())) {
            for (Double t : ax.ticks()) {
                int y = py(t, ax, top, ph);
                s.append("<line x1='").append(left).append("' y1='").append(y)
                        .append("' x2='").append(left + pw).append("' y2='").append(y)
                        .append("' stroke='#eceff1' stroke-width='1'/>");
            }
            for (int i = 0; i <= 4; i++) {
                int x = left + pw * i / 4;
                s.append("<line x1='").append(x).append("' y1='").append(top)
                        .append("' x2='").append(x).append("' y2='").append(top + ph)
                        .append("' stroke='#f5f5f5' stroke-width='1'/>");
            }
        }

        int i = 0;
        while (i < pts.size()) {
            boolean sim = pts.get(i).sim() && Boolean.TRUE.equals(showSim.getValue());
            int j = i;
            while (j + 1 < pts.size()
                    && (pts.get(j + 1).sim() && Boolean.TRUE.equals(showSim.getValue())) == sim) j++;
            int end = Math.min(j + 1, pts.size() - 1);
            List<Point> run = pts.subList(i, end + 1);
            String color = sim ? SIM_COLOR : REAL_COLOR;
            String dash = sim ? " stroke-dasharray='6 4'" : "";

            if ("Точки".equals(style)) {
                for (Point p : run) {
                    s.append("<circle cx='").append(px(p.ts().toEpochMilli(), t0, t1, left, pw))
                            .append("' cy='").append(py(p.num(), ax, top, ph))
                            .append("' r='2.4' fill='").append(color).append("'/>");
                }
            } else {
                String path = buildPath(run, style, ax, t0, t1, left, top, pw, ph);
                if (Boolean.TRUE.equals(showFill.getValue()) && run.size() >= 2) {
                    int yBase = py(ax.lo(), ax, top, ph);
                    s.append("<path d='").append(path)
                            .append(" L ").append(px(run.get(run.size() - 1).ts().toEpochMilli(), t0, t1, left, pw))
                            .append(",").append(yBase)
                            .append(" L ").append(px(run.get(0).ts().toEpochMilli(), t0, t1, left, pw))
                            .append(",").append(yBase).append(" Z' fill='").append(color)
                            .append("' fill-opacity='0.12' stroke='none'/>");
                }
                if (run.size() >= 2) {
                    s.append("<path d='").append(path).append("' fill='none' stroke='").append(color)
                            .append("' stroke-width='1.9'").append(dash)
                            .append(" stroke-linejoin='round'/>");
                } else {
                    s.append("<circle cx='").append(px(run.get(0).ts().toEpochMilli(), t0, t1, left, pw))
                            .append("' cy='").append(py(run.get(0).num(), ax, top, ph))
                            .append("' r='2.6' fill='").append(color).append("'/>");
                }
            }
            i = j + 1;
        }

        if (Boolean.TRUE.equals(showQuality.getValue())) {
            for (Point p : pts) {
                if (p.quality() != null && !p.quality().startsWith("Good")) {
                    s.append("<circle cx='").append(px(p.ts().toEpochMilli(), t0, t1, left, pw))
                            .append("' cy='").append(py(p.num(), ax, top, ph))
                            .append("' r='2.7' fill='")
                            .append(p.quality().startsWith("Uncertain") ? UNCERTAIN_COLOR : BAD_COLOR)
                            .append("'/>");
                }
            }
        }

        for (AlarmLevel a : inRange) {
            int y = py(a.value(), ax, top, ph);
            s.append("<line x1='").append(left).append("' y1='").append(y)
                    .append("' x2='").append(left + pw).append("' y2='").append(y)
                    .append("' stroke='").append(a.color())
                    .append("' stroke-width='1.4' stroke-dasharray='7 5'/>");
            String label = a.label() + " " + plain(a.value()) + a.note();
            int w = 7 * label.length() + 10;
            s.append("<rect x='").append(left + pw - w).append("' y='").append(Math.max(top, y - 15))
                    .append("' width='").append(w).append("' height='14' rx='3' fill='#ffffff' fill-opacity='0.85'/>")
                    .append("<text x='").append(left + pw - 5).append("' y='").append(Math.max(top + 11, y - 4))
                    .append("' font-size='11' font-family='sans-serif' font-weight='600' fill='")
                    .append(a.color()).append("' text-anchor='end'>").append(esc(label)).append("</text>");
        }

        int k = 0;
        for (AlarmLevel a : outRange) {
            boolean up = a.value() > ax.hi();
            int x = left + pw - 12 - (k++ % 3) * 110;
            int y = up ? top + 10 : top + ph - 4;
            s.append("<path d='M ").append(x).append(",").append(up ? y - 7 : y + 1)
                    .append(" l 5,").append(up ? 8 : -8).append(" l -10,0 Z' fill='").append(a.color()).append("'/>")
                    .append("<text x='").append(x - 8).append("' y='").append(up ? y + 2 : y - 8)
                    .append("' font-size='10' font-family='sans-serif' fill='").append(a.color())
                    .append("' text-anchor='end'>").append(esc(a.label() + " " + plain(a.value()))).append("</text>");
        }

        s.append("<line x1='").append(left).append("' y1='").append(top)
                .append("' x2='").append(left).append("' y2='").append(top + ph)
                .append("' stroke='#9e9e9e' stroke-width='1'/>")
                .append("<line x1='").append(left).append("' y1='").append(top + ph)
                .append("' x2='").append(left + pw).append("' y2='").append(top + ph)
                .append("' stroke='#9e9e9e' stroke-width='1'/>");

        for (Double t : ax.ticks()) {
            int y = py(t, ax, top, ph);
            String lbl = yLabel(t, ax, boolRaw);
            String fill = "#616161";
            if (boolRaw) {
                for (AlarmLevel a : levels) {
                    if (a.value() == t) { fill = a.color(); break; }
                }
            }
            s.append("<text x='").append(left - 8).append("' y='").append(y + 4)
                    .append("' font-size='11' font-family='sans-serif' fill='").append(fill)
                    .append("' text-anchor='end'>").append(esc(lbl)).append("</text>");
        }
        for (int q = 0; q <= 4; q++) {
            int x = left + pw * q / 4;
            long t = t0 + (t1 - t0) * q / 4;
            s.append("<text x='").append(x).append("' y='").append(top + ph + 18)
                    .append("' font-size='11' font-family='sans-serif' fill='#616161' text-anchor='middle'>")
                    .append(esc(axisFmt.format(Instant.ofEpochMilli(t)))).append("</text>");
        }

        if (!export) {
            s.append("<text x='").append(left).append("' y='13' font-size='11' font-family='sans-serif' fill='#37474f'>")
                    .append(esc(tag.getName())).append("  ·  ").append(aggregateMode ? "Агрегаты" : "Raw")
                    .append("  ·  ").append(esc(style)).append("</text>");
        }

        s.append("</g>");
        if (export) appendLegend(s, items, headerH + CHART_H);
        s.append("</svg>");
        return s.toString();
    }
    private String trendSvg(List<Point> pts, List<AlarmLevel> levels, boolean boolRaw) {
        String style = resolveStyle(boolRaw);

        double dataMin = pts.stream().mapToDouble(Point::num).min().orElse(0);
        double dataMax = pts.stream().mapToDouble(Point::num).max().orElse(1);
        double span = Math.max(1e-9, dataMax - dataMin);
        List<AlarmLevel> inRange = new ArrayList<>();
        List<AlarmLevel> outRange = new ArrayList<>();
        for (AlarmLevel a : levels) {
            if (boolRaw && (a.value() == 0 || a.value() == 1)) continue;
            if (a.value() >= dataMin - span * 0.25 && a.value() <= dataMax + span * 0.25) inRange.add(a);
            else outRange.add(a);
        }

        Axis ax;
        if (boolRaw) {
            ax = new Axis(0, 1, 1, 0, List.of(0.0, 1.0));
        } else {
            List<Double> vals = new ArrayList<>();
            for (Point p : pts) vals.add(p.num());
            for (AlarmLevel a : inRange) vals.add(a.value());
            ax = buildAxis(vals, integerAxis(pts));
        }

        int maxChars = 5;
        for (Double t : ax.ticks()) maxChars = Math.max(maxChars, yLabel(t, ax, boolRaw).length());
        int left = Math.max(58, Math.min(130, 18 + 7 * maxChars));
        int right = 96, top = 20, bottom = 42;
        int pw = CHART_W - left - right;
        int ph = CHART_H - top - bottom;

        long t0 = pts.get(0).ts().toEpochMilli();
        long t1 = pts.get(pts.size() - 1).ts().toEpochMilli();
        if (t1 <= t0) t1 = t0 + 1;
        DateTimeFormatter axisFmt = (t1 - t0) > Duration.ofDays(2).toMillis() ? AXIS_DAY : AXIS_TIME;

        StringBuilder s = new StringBuilder(8192);
        s.append("<svg xmlns='http://www.w3.org/2000/svg' width='").append(CHART_W)
                .append("' height='").append(CHART_H).append("'>")
                .append("<rect width='100%' height='100%' fill='#ffffff'/>");

        if (Boolean.TRUE.equals(showSim.getValue())) {
            int i = 0;
            while (i < pts.size()) {
                if (!pts.get(i).sim()) { i++; continue; }
                int j = i;
                while (j + 1 < pts.size() && pts.get(j + 1).sim()) j++;
                long from = pts.get(i).ts().toEpochMilli();
                long to = (j + 1 < pts.size()) ? pts.get(j + 1).ts().toEpochMilli() : t1;
                int x0 = px(from, t0, t1, left, pw);
                int x1 = Math.max(x0 + 1, px(to, t0, t1, left, pw));
                s.append("<rect x='").append(x0).append("' y='").append(top)
                        .append("' width='").append(x1 - x0).append("' height='").append(ph)
                        .append("' fill='").append(SIM_COLOR).append("' fill-opacity='0.07'/>");
                i = j + 1;
            }
        }

        for (AlarmLevel a : inRange) {
            int y = py(a.value(), ax, top, ph);
            int y0 = a.high() ? top : y;
            int h = a.high() ? Math.max(0, y - top) : Math.max(0, top + ph - y);
            if (h > 0) {
                s.append("<rect x='").append(left).append("' y='").append(y0)
                        .append("' width='").append(pw).append("' height='").append(h)
                        .append("' fill='").append(a.color()).append("' fill-opacity='0.06'/>");
            }
        }

        if (Boolean.TRUE.equals(showGrid.getValue())) {
            for (Double t : ax.ticks()) {
                int y = py(t, ax, top, ph);
                s.append("<line x1='").append(left).append("' y1='").append(y)
                        .append("' x2='").append(left + pw).append("' y2='").append(y)
                        .append("' stroke='#eceff1' stroke-width='1'/>");
            }
            for (int i = 0; i <= 4; i++) {
                int x = left + pw * i / 4;
                s.append("<line x1='").append(x).append("' y1='").append(top)
                        .append("' x2='").append(x).append("' y2='").append(top + ph)
                        .append("' stroke='#f5f5f5' stroke-width='1'/>");
            }
        }

        int i = 0;
        while (i < pts.size()) {
            boolean sim = pts.get(i).sim() && Boolean.TRUE.equals(showSim.getValue());
            int j = i;
            while (j + 1 < pts.size()
                    && (pts.get(j + 1).sim() && Boolean.TRUE.equals(showSim.getValue())) == sim) j++;
            int end = Math.min(j + 1, pts.size() - 1);
            List<Point> run = pts.subList(i, end + 1);
            String color = sim ? SIM_COLOR : REAL_COLOR;
            String dash = sim ? " stroke-dasharray='6 4'" : "";

            if ("Точки".equals(style)) {
                for (Point p : run) {
                    s.append("<circle cx='").append(px(p.ts().toEpochMilli(), t0, t1, left, pw))
                            .append("' cy='").append(py(p.num(), ax, top, ph))
                            .append("' r='2.4' fill='").append(color).append("'/>");
                }
            } else {
                String path = buildPath(run, style, ax, t0, t1, left, top, pw, ph);
                if (Boolean.TRUE.equals(showFill.getValue()) && run.size() >= 2) {
                    int yBase = py(ax.lo(), ax, top, ph);
                    s.append("<path d='").append(path)
                            .append(" L ").append(px(run.get(run.size() - 1).ts().toEpochMilli(), t0, t1, left, pw))
                            .append(",").append(yBase)
                            .append(" L ").append(px(run.get(0).ts().toEpochMilli(), t0, t1, left, pw))
                            .append(",").append(yBase).append(" Z' fill='").append(color)
                            .append("' fill-opacity='0.12' stroke='none'/>");
                }
                if (run.size() >= 2) {
                    s.append("<path d='").append(path).append("' fill='none' stroke='").append(color)
                            .append("' stroke-width='1.9'").append(dash)
                            .append(" stroke-linejoin='round'/>");
                } else {
                    s.append("<circle cx='").append(px(run.get(0).ts().toEpochMilli(), t0, t1, left, pw))
                            .append("' cy='").append(py(run.get(0).num(), ax, top, ph))
                            .append("' r='2.6' fill='").append(color).append("'/>");
                }
            }
            i = j + 1;
        }

        if (Boolean.TRUE.equals(showQuality.getValue())) {
            for (Point p : pts) {
                if (p.quality() != null && !p.quality().startsWith("Good")) {
                    s.append("<circle cx='").append(px(p.ts().toEpochMilli(), t0, t1, left, pw))
                            .append("' cy='").append(py(p.num(), ax, top, ph))
                            .append("' r='2.7' fill='")
                            .append(p.quality().startsWith("Uncertain") ? UNCERTAIN_COLOR : BAD_COLOR)
                            .append("'/>");
                }
            }
        }

        for (AlarmLevel a : inRange) {
            int y = py(a.value(), ax, top, ph);
            s.append("<line x1='").append(left).append("' y1='").append(y)
                    .append("' x2='").append(left + pw).append("' y2='").append(y)
                    .append("' stroke='").append(a.color())
                    .append("' stroke-width='1.4' stroke-dasharray='7 5'/>");
            String label = a.label() + " " + plain(a.value()) + a.note();
            int w = 7 * label.length() + 10;
            s.append("<rect x='").append(left + pw - w).append("' y='").append(Math.max(top, y - 15))
                    .append("' width='").append(w).append("' height='14' rx='3' fill='#ffffff' fill-opacity='0.85'/>")
                    .append("<text x='").append(left + pw - 5).append("' y='").append(Math.max(top + 11, y - 4))
                    .append("' font-size='11' font-family='sans-serif' font-weight='600' fill='")
                    .append(a.color()).append("' text-anchor='end'>").append(esc(label)).append("</text>");
        }

        int k = 0;
        for (AlarmLevel a : outRange) {
            boolean up = a.value() > ax.hi();
            int x = left + pw - 12 - (k++ % 3) * 110;
            int y = up ? top + 10 : top + ph - 4;
            s.append("<path d='M ").append(x).append(",").append(up ? y - 7 : y + 1)
                    .append(" l 5,").append(up ? 8 : -8).append(" l -10,0 Z' fill='").append(a.color()).append("'/>")
                    .append("<text x='").append(x - 8).append("' y='").append(up ? y + 2 : y - 8)
                    .append("' font-size='10' font-family='sans-serif' fill='").append(a.color())
                    .append("' text-anchor='end'>").append(esc(a.label() + " " + plain(a.value()))).append("</text>");
        }

        s.append("<line x1='").append(left).append("' y1='").append(top)
                .append("' x2='").append(left).append("' y2='").append(top + ph)
                .append("' stroke='#9e9e9e' stroke-width='1'/>")
                .append("<line x1='").append(left).append("' y1='").append(top + ph)
                .append("' x2='").append(left + pw).append("' y2='").append(top + ph)
                .append("' stroke='#9e9e9e' stroke-width='1'/>");

        for (Double t : ax.ticks()) {
            int y = py(t, ax, top, ph);
            String lbl = yLabel(t, ax, boolRaw);
            String fill = "#616161";
            if (boolRaw) {
                for (AlarmLevel a : levels) {
                    if (a.value() == t) { fill = a.color(); break; }
                }
            }
            s.append("<text x='").append(left - 8).append("' y='").append(y + 4)
                    .append("' font-size='11' font-family='sans-serif' fill='").append(fill)
                    .append("' text-anchor='end'>").append(esc(lbl)).append("</text>");
        }
        for (int q = 0; q <= 4; q++) {
            int x = left + pw * q / 4;
            long t = t0 + (t1 - t0) * q / 4;
            s.append("<text x='").append(x).append("' y='").append(top + ph + 18)
                    .append("' font-size='11' font-family='sans-serif' fill='#616161' text-anchor='middle'>")
                    .append(esc(axisFmt.format(Instant.ofEpochMilli(t)))).append("</text>");
        }
        s.append("<text x='").append(left).append("' y='13' font-size='11' font-family='sans-serif' fill='#37474f'>")
                .append(esc(tag.getName())).append("  ·  ").append(aggregateMode ? "Агрегаты" : "Raw")
                .append("  ·  ").append(esc(style)).append("</text>");
        s.append("</svg>");
        return s.toString();
    }

    private String buildPath(List<Point> run, String style, Axis ax,
                             long t0, long t1, int left, int top, int pw, int ph) {
        StringBuilder d = new StringBuilder();
        Point first = run.get(0);
        int y = py(first.num(), ax, top, ph);
        d.append("M ").append(px(first.ts().toEpochMilli(), t0, t1, left, pw)).append(",").append(y);
        for (int i = 1; i < run.size(); i++) {
            Point p = run.get(i);
            int nx = px(p.ts().toEpochMilli(), t0, t1, left, pw);
            int ny = py(p.num(), ax, top, ph);
            if ("Ступени".equals(style)) {
                d.append(" L ").append(nx).append(",").append(y).append(" L ").append(nx).append(",").append(ny);
            } else {
                d.append(" L ").append(nx).append(",").append(ny);
            }
            y = ny;
        }
        return d.toString();
    }

    private String resolveStyle(boolean boolRaw) {
        String v = styleBox.getValue();
        if (v == null || "Авто".equals(v)) return boolRaw ? "Ступени" : "Линия";
        return v;
    }

    // ------------------------------------------------------------------
    // Ось Y
    // ------------------------------------------------------------------

    private boolean integerAxis(List<Point> pts) {
        DataType dt = tag.getDataType();
        boolean integralTag = dt == DataType.INT16 || dt == DataType.UINT16
                || dt == DataType.INT32 || dt == DataType.UINT32
                || dt == DataType.BYTE || dt == DataType.SBYTE || dt == DataType.BOOLEAN;
        boolean countAgg = aggregateMode && "Count".equals(aggregateBox.getValue());
        boolean allWhole = pts.stream().allMatch(p -> p.num() == Math.rint(p.num()));
        return integralTag || countAgg || allWhole;
    }

    private Axis buildAxis(List<Double> values, boolean integer) {
        double lo = values.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double hi = values.stream().mapToDouble(Double::doubleValue).max().orElse(1);
        if (hi - lo < 1e-12) {
            if (integer) { lo -= 1; hi += 1; }
            else {
                double pad = Math.max(1e-6, Math.abs(hi) * 0.05);
                lo -= pad;
                hi += pad;
            }
        }
        double step = niceStep((hi - lo) / 4.0, integer);
        double nlo = Math.floor(lo / step) * step;
        double nhi = Math.ceil(hi / step) * step;
        int guard = 0;
        while ((nhi - nlo) / step > 8 && guard++ < 16) {
            step = niceStep(step * 2, integer);
            nlo = Math.floor(lo / step) * step;
            nhi = Math.ceil(hi / step) * step;
        }
        List<Double> ticks = new ArrayList<>();
        for (double v = nlo; v <= nhi + step * 1e-6; v += step) {
            ticks.add(Math.abs(v) < step * 1e-6 ? 0 : Math.round(v / step) * step);
        }
        int dec = integer ? 0 : Math.max(0, (int) Math.ceil(-Math.log10(step) - 1e-9));
        return new Axis(nlo, nhi, step, dec, ticks);
    }

    private static double niceStep(double raw, boolean integer) {
        if (raw <= 0 || !Double.isFinite(raw)) return 1;
        double exp = Math.floor(Math.log10(raw));
        double base = Math.pow(10, exp);
        double f = raw / base;
        double nice = f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10;
        double s = nice * base;
        return integer ? Math.max(1, Math.round(s)) : s;
    }

    private static String yLabel(double v, Axis ax, boolean boolRaw) {
        if (boolRaw) return v >= 0.5 ? "TRUE" : "FALSE";
        if (ax.decimals() == 0) return String.valueOf(Math.round(v));
        return String.format(Locale.ROOT, "%." + ax.decimals() + "f", v);
    }

    private static int px(long t, long t0, long t1, int left, int pw) {
        return left + (int) ((t - t0) * (long) pw / Math.max(1, t1 - t0));
    }

    private static int py(double v, Axis ax, int top, int ph) {
        double r = (v - ax.lo()) / Math.max(1e-12, ax.hi() - ax.lo());
        r = Math.max(0, Math.min(1, r));
        return top + ph - (int) (r * ph);
    }

    // ------------------------------------------------------------------
    // Уставки
    // ------------------------------------------------------------------

    private List<AlarmLevel> alarmLevels() {
        String json = tag.getAttributes();
        if (json == null || json.isBlank()) return List.of();
        Map<String, Object> m;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = MAPPER.readValue(json, Map.class);
            m = parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
        if (Boolean.FALSE.equals(bool(m.get("alarmEnabled")))) return List.of();

        Double factor = dbl(m.get("scaleFactor"));
        boolean rawUnits = Boolean.FALSE.equals(bool(m.get("alarmOnScaledValue")))
                && factor != null && factor != 0;
        double k = rawUnits ? factor : 1.0;
        String note = rawUnits ? " ×" + plain(factor) : "";

        String highColor = str(m.get("highColor"), DEFAULT_HIGH);
        String lowColor = str(m.get("lowColor"), DEFAULT_LOW);

        List<AlarmLevel> out = new ArrayList<>();
        addLevel(out, m, "highHighPreset", "highHighActive", "HH", highColor, true, k, note);
        addLevel(out, m, "highPreset", "highActive", "HIGH", highColor, true, k, note);
        addLevel(out, m, "lowPreset", "lowActive", "LOW", lowColor, false, k, note);
        addLevel(out, m, "lowLowPreset", "lowLowActive", "LL", lowColor, false, k, note);
        return out;
    }

    private static void addLevel(List<AlarmLevel> out, Map<String, Object> m,
                                 String presetKey, String activeKey, String label,
                                 String color, boolean high, double k, String note) {
        Double preset = dbl(m.get(presetKey));
        Boolean active = bool(m.get(activeKey));
        if (preset == null || !Boolean.TRUE.equals(active)) return;
        out.add(new AlarmLevel(label, preset * k, color, high, note));
    }

    private static Double dbl(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (Exception ignore) { }
        }
        return null;
    }

    private static Boolean bool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof String s) return Boolean.parseBoolean(s.trim());
        return null;
    }

    private static String str(Object o, String def) {
        return o instanceof String s && s.matches("#[0-9a-fA-F]{6}") ? s : def;
    }

    // ------------------------------------------------------------------
    // Легенда и статистика
    // ------------------------------------------------------------------

    private void rebuildLegend(List<AlarmLevel> levels, List<Point> numeric) {
        legend.removeAll();
        legend.add(lineChip(REAL_COLOR, false, "Реальные"));
        if (numeric.stream().anyMatch(Point::sim) && Boolean.TRUE.equals(showSim.getValue())) {
            legend.add(lineChip(SIM_COLOR, true, "Имитация"));
        }
        for (AlarmLevel a : levels) {
            legend.add(lineChip(a.color(), true, a.label() + " " + plain(a.value()) + a.note()));
        }
        if (Boolean.TRUE.equals(showQuality.getValue())) {
            legend.add(dotChip(UNCERTAIN_COLOR, "Uncertain"));
            legend.add(dotChip(BAD_COLOR, "Bad"));
        }
    }

    private static HorizontalLayout lineChip(String color, boolean dashed, String text) {
        Span line = new Span();
        line.getStyle().set("display", "inline-block").set("width", "22px").set("height", "0")
                .set("border-top", (dashed ? "2px dashed " : "2px solid ") + color);
        Span label = new Span(text);
        label.getStyle().set("font-size", "var(--lumo-font-size-xs)")
                .set("color", "var(--lumo-secondary-text-color)");
        HorizontalLayout h = new HorizontalLayout(line, label);
        h.setSpacing(false);
        h.setPadding(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        h.getStyle().set("gap", "6px");
        return h;
    }

    private static HorizontalLayout dotChip(String color, String text) {
        Span dot = new Span();
        dot.getStyle().set("display", "inline-block").set("width", "8px").set("height", "8px")
                .set("border-radius", "50%").set("background", color);
        Span label = new Span(text);
        label.getStyle().set("font-size", "var(--lumo-font-size-xs)")
                .set("color", "var(--lumo-secondary-text-color)");
        HorizontalLayout h = new HorizontalLayout(dot, label);
        h.setSpacing(false);
        h.setPadding(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        h.getStyle().set("gap", "6px");
        return h;
    }

    private void rebuildStats(List<Point> numeric, boolean boolRaw) {
        long good = points.stream().filter(p -> p.quality() != null && p.quality().startsWith("Good")).count();
        StringBuilder sb = new StringBuilder();
        sb.append("Точек: ").append(points.size())
                .append(" · Good: ").append(good * 100 / points.size()).append('%');

        long simCount = points.stream().filter(Point::sim).count();
        if (simCount > 0) {
            sb.append(" · Имитация: ").append(simCount)
                    .append(" (").append(simCount * 100 / points.size()).append("%)");
        }
        if (!numeric.isEmpty()) {
            double min = numeric.stream().mapToDouble(Point::num).min().orElse(0);
            double max = numeric.stream().mapToDouble(Point::num).max().orElse(0);
            double avg = numeric.stream().mapToDouble(Point::num).average().orElse(0);
            sb.append(" · min=").append(plain(min)).append(" · max=").append(plain(max))
                    .append(" · avg=").append(plain(avg));
        }
        if (boolRaw && numeric.size() >= 2) {
            long t0 = numeric.get(0).ts().toEpochMilli();
            long t1 = numeric.get(numeric.size() - 1).ts().toEpochMilli();
            long trueMs = 0;
            int transitions = 0;
            for (int i = 0; i < numeric.size(); i++) {
                double v = numeric.get(i).num();
                long to = (i + 1 < numeric.size()) ? numeric.get(i + 1).ts().toEpochMilli() : t1;
                if (v != 0) trueMs += Math.max(0, to - numeric.get(i).ts().toEpochMilli());
                if (i > 0 && numeric.get(i - 1).num() != v) transitions++;
            }
            long total = Math.max(1, t1 - t0);
            sb.append(" · TRUE: ").append(trueMs * 100 / total).append("% времени")
                    .append(" · переключений: ").append(transitions);
        }
        sb.append(" · ").append(lastRange);
        stats.setText(sb.toString());
    }

    // ------------------------------------------------------------------
    // Прочее
    // ------------------------------------------------------------------

    private String toCsv(List<Point> pts) {
        StringBuilder sb = new StringBuilder("ts;value;quality;simulated\n");
        for (Point p : pts) {
            sb.append(p.ts()).append(';')
                    .append(p.num() != null ? String.valueOf(p.num()) : nz(p.text())).append(';')
                    .append(nz(p.quality())).append(';')
                    .append(p.sim()).append('\n');
        }
        return sb.toString();
    }

    private String placeholderSvg(String message) {
        return "<svg xmlns='http://www.w3.org/2000/svg' width='" + CHART_W + "' height='" + CHART_H + "'>"
                + "<rect width='100%' height='100%' fill='#fafafa'/>"
                + "<text x='50%' y='50%' font-size='14' font-family='sans-serif' fill='#9e9e9e' "
                + "text-anchor='middle'>" + esc(message) + "</text></svg>";
    }

    private static String dataUri(String svg) {
        return "data:image/svg+xml;base64,"
                + Base64.getEncoder().encodeToString(svg.getBytes(StandardCharsets.UTF_8));
    }

    private static String plain(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return String.valueOf((long) v);
        return String.format(Locale.ROOT, "%.3f", v);
    }

    private static String statusText(StatusCode sc) {
        if (sc == null) return "Good";
        if (sc.isGood()) return "Good";
        if (sc.isUncertain()) return "Uncertain";
        return "Bad";
    }

    private static String qualityColor(String q) {
        if (q == null) return "var(--lumo-secondary-text-color)";
        if (q.startsWith("Good")) return "var(--lumo-success-text-color)";
        if (q.startsWith("Uncertain")) return UNCERTAIN_COLOR;
        return "var(--lumo-error-text-color)";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}