package com.opcproxy.ui.views;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.csv.CsvCell;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.history.HistoryQueryService.FlaggedSample;
import com.opcproxy.history.HistoryQueryService.Processed;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.TagValueFormatter;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Image;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.FlexLayout;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.renderer.ComponentRenderer;
import com.vaadin.flow.dom.Element;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.PermitAll;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import com.opcproxy.alarm.AlarmEventService;

/**
 * Тренды — многоперьевой просмотр архива tag_history.
 *
 * <p>Панель перьев: цвет, ось, стиль, видимость, статистика. Общая ось времени,
 * шкалы Авто/Общая/Две оси/Нормализация, курсор кликом и слайдером со значениями
 * всех перьев, живая легенда, именованные виды, экспорт SVG/CSV, live-хвост.
 *
 * <p>Режимы данных: Raw (первые N точек), Агрегаты (один агрегат на интервал),
 * Пики (M4: first/last/min/max на пиксельный столбец по всему периоду).
 */
@PageTitle("Тренды")
@Route(value = "trends", layout = MainLayout.class)
@PermitAll
@lombok.extern.slf4j.Slf4j
public class TrendsView extends VerticalLayout {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VIEWS_KEY = "opcproxy.trends.views";

    private final transient AlarmEventService alarmEvents;
    private final Checkbox eventsCb = new Checkbox("События");
    private List<AlarmEventService.Event> eventMarks = List.of();

    private static final String[] PALETTE = {
            "#1e88e5", "#e53935", "#2e7d32", "#fb8c00",
            "#8e24aa", "#00acc1", "#d81b60", "#7cb342"
    };

    private static final int W = 1180, H = 460;
    private static final int ML = 76, MR = 84, MT = 26, MB = 48;
    private static final int HEADER_H = 62;
    private static final int MAX_POINTS = 20_000;

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter AX_T =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter AX_D =
            DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());

    private static final String CSS = """
            .trends-scroll{scrollbar-width:thin;scrollbar-color:#1e88e5 rgba(30,136,229,.14)}
            .trends-scroll::-webkit-scrollbar{width:10px;height:10px}
            .trends-scroll::-webkit-scrollbar-track{background:rgba(30,136,229,.10);border-radius:8px}
            .trends-scroll::-webkit-scrollbar-thumb{background:linear-gradient(180deg,#1e88e5,#8e24aa);
              border-radius:8px;border:2px solid transparent;background-clip:padding-box}
            .trends-scroll::-webkit-scrollbar-thumb:hover{background:linear-gradient(180deg,#42a5f5,#ab47bc);
              background-clip:padding-box}
            .trends-range{-webkit-appearance:none;appearance:none;height:6px;border-radius:6px;
              background:linear-gradient(90deg,#1e88e5,#8e24aa);outline:none;width:100%}
            .trends-range::-webkit-slider-thumb{-webkit-appearance:none;width:18px;height:18px;border-radius:50%;
              background:#fff;border:3px solid #1e88e5;box-shadow:0 0 0 4px rgba(30,136,229,.22);cursor:pointer}
            .trends-range::-moz-range-thumb{width:16px;height:16px;border-radius:50%;background:#fff;
              border:3px solid #1e88e5;cursor:pointer}
            .pen-card{transition:box-shadow .18s ease,transform .18s ease}
            .pen-card:hover{box-shadow:0 8px 22px rgba(13,71,161,.16);transform:translateY(-1px)}
            """;

    private enum Preset {
        ALL("Всё время", Duration.ofDays(3650)),
        M15("15 минут", Duration.ofMinutes(15)),
        H1("1 час", Duration.ofHours(1)),
        H8("8 часов", Duration.ofHours(8)),
        D1("24 часа", Duration.ofHours(24)),
        D7("7 дней", Duration.ofDays(7));
        final String label;
        final Duration span;

        Preset(String l, Duration s) {
            label = l;
            span = s;
        }
    }

    private record Pt(Instant ts, Double num, String text, String quality, boolean sim) {
    }

    /**
     * D-43: bool=true — ось только для BOOLEAN-перьев, подписи FALSE/TRUE.
     * 4-арг конструктор сохранён: вызовы в draw() и nice() не меняются.
     */
    private record Axis(double lo, double hi, int dec, List<Double> ticks, boolean bool) {
        Axis(double lo, double hi, int dec, List<Double> ticks) {
            this(lo, hi, dec, ticks, false);
        }
    }

    /** Уставка: имя уровня, значение и цвет уровня (из TagAttributesConfig). */
    private record Alarm(String label, double value, String color) {
    }

    /**
     * Перо тренда.
     */
    public static final class Pen {
        final long tagId;
        final String name;
        final DataType type;
        final String itemId;
        final String attrs;

        String color;
        String axis = "L";
        String style = "Линия";
        boolean visible = true;
        List<Pt> pts = List.of();
        double min = Double.NaN, max = Double.NaN, avg = Double.NaN;
        Double last;
        /** D-43: доля времени в TRUE (NaN — не BOOLEAN или мало точек). */
        double dutyTrue = Double.NaN;
        /** D-43: число переключений состояния в окне. */
        long transitions;
        long good;
        long sim;

        Pen(Tag t, String color) {
            tagId = t.getId();
            name = t.getName();
            type = t.getDataType();
            itemId = t.getSourceItemId();
            attrs = t.getAttributes();
            this.color = color;
        }
    }

    private final transient HistoryQueryService history;
    private final transient TagRepository tags;

    private final List<Pen> pens = new ArrayList<>();
    private List<Tag> historized = List.of();

    // данные
    private final ComboBox<Preset> periodBox = new ComboBox<>("Период");
    private final ComboBox<String> modeBox = new ComboBox<>("Режим");
    private final ComboBox<String> aggBox = new ComboBox<>("Агрегат");
    private final IntegerField intervalField = new IntegerField("Интервал, с");
    private final IntegerField maxField = new IntegerField("Точек на перо");

    // вид
    private final ComboBox<String> scaleBox = new ComboBox<>("Шкала");
    private final ComboBox<String> styleBox = new ComboBox<>("Стиль");
    private final IntegerField widthField = new IntegerField("Толщина");
    private final ComboBox<String> themeBox = new ComboBox<>("Тема");
    private final Checkbox gridCb = new Checkbox("Сетка");
    private final Checkbox fillCb = new Checkbox("Заливка");
    private final Checkbox alarmCb = new Checkbox("Уставки");
    private final Checkbox simCb = new Checkbox("Имитация");
    private final Checkbox qualityCb = new Checkbox("Качество");
    private final Checkbox legendCb = new Checkbox("Легенда");

    // хвост
    private final Checkbox tailCb = new Checkbox("Live");
    private final IntegerField tailSec = new IntegerField("с");

    // вывод
    private final Image chart = new Image();
    private final Element cursorRange = new Element("input");
    private final Div cursorWrap = new Div();
    private final FlexLayout legend = new FlexLayout();
    private final Div readout = new Div();
    private final VerticalLayout penList = new VerticalLayout();
    private final Span penCount = new Span();
    private final Span statusLine = new Span();
    private final ComboBox<Tag> tagPicker = new ComboBox<>();
    private final ComboBox<String> viewsBox = new ComboBox<>("Сохранённые виды");

    private double cursor = 1.0;
    private boolean loading;
    private boolean aggregateMode;
    /** Режим «Пики (MinMax)»: статистика avg/duty считается по прореженной выборке. */
    private boolean minMaxMode;

    private String rangeLabel = "";
    private String svg = "";
    private ScheduledExecutorService tail;

    public TrendsView(AlarmEventService alarmEvents, HistoryQueryService history, TagRepository tags) {
        this.alarmEvents = alarmEvents;
        this.history = history;
        this.tags = tags;

        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("background",
                "radial-gradient(1200px 420px at 12% -8%, rgba(30,136,229,.16), transparent 60%),"
                        + "radial-gradient(900px 380px at 92% 4%, rgba(142,36,170,.14), transparent 62%),"
                        + "linear-gradient(180deg,#f7f9fc,#eef2f7)");

        buildControls();

        Div header = header();
        FlexLayout toolbar = toolbar();
        Component body = body();

        add(header, toolbar, body);
        expand(body);
        addClassName("trends-scroll");
        getStyle().set("overflow-y", "auto");
    }

    // ------------------------------------------------------------------
    // Каркас
    // ------------------------------------------------------------------

    private Div header() {
        H2 title = new H2("Тренды");
        title.getStyle().set("margin", "0").set("color", "#fff").set("font-size", "22px");
        Span sub = new Span("Сравнение архивных сигналов · общая ось времени · курсор значений");
        sub.getStyle().set("color", "rgba(255,255,255,.82)").set("font-size", "13px");
        VerticalLayout left = new VerticalLayout(title, sub);
        left.setPadding(false);
        left.setSpacing(false);

        viewsBox.setWidth("210px");
        viewsBox.setPlaceholder("Выбрать вид…");
        viewsBox.setClearButtonVisible(true);
        viewsBox.addValueChangeListener(e -> {
            if (e.getValue() != null) loadView(e.getValue());
        });

        Button save = new Button("Сохранить вид", VaadinIcon.SAFE.create(), e -> saveViewDialog());
        save.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        Button del = new Button(VaadinIcon.TRASH.create(), e -> deleteView());
        del.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        Button svgBtn = new Button("SVG", VaadinIcon.DOWNLOAD.create(), e -> exportSvg());
        svgBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        Button csvBtn = new Button("CSV", VaadinIcon.FILE_TEXT_O.create(), e -> exportCsv());
        csvBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        FlexLayout right = new FlexLayout(viewsBox, save, del, svgBtn, csvBtn);
        right.setAlignItems(FlexComponent.Alignment.CENTER);
        right.getStyle().set("gap", "8px");
        for (Component c : List.of(save, del, svgBtn, csvBtn)) {
            c.getElement().getStyle().set("color", "#fff");
        }

        FlexLayout bar = new FlexLayout(left, right);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        bar.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        bar.getStyle().set("gap", "16px").set("width", "100%");

        Div d = new Div(bar);
        d.getStyle().set("padding", "16px 20px")
                .set("background", "linear-gradient(118deg,#0d47a1 0%,#1565c0 32%,#1e88e5 55%,#8e24aa 84%,#d81b60 100%)")
                .set("box-shadow", "0 10px 30px rgba(13,71,161,.28)");
        d.setWidthFull();
        return d;
    }

    private FlexLayout toolbar() {
        periodBox.setValue(Preset.ALL);
        FlexLayout f = new FlexLayout(periodBox, modeBox, aggBox, intervalField, maxField,
                sep(), scaleBox, styleBox, widthField, themeBox,
                sep(), gridCb, fillCb, alarmCb, simCb, qualityCb, legendCb, eventsCb,
                sep(), tailCb, tailSec,
                sep(), new Button("Сброс вида", VaadinIcon.ERASER.create(), e -> resetView()),
                new Button("Случайный набор", VaadinIcon.RANDOM.create(), e -> randomize()),
                new Button("Обновить", VaadinIcon.REFRESH.create(), e -> reload()));
        f.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        f.setAlignItems(FlexComponent.Alignment.BASELINE);
        f.getStyle().set("gap", "12px").set("padding", "12px 20px")
                .set("background", "rgba(255,255,255,.86)")
                .set("backdrop-filter", "blur(6px)")
                .set("border-bottom", "1px solid rgba(13,71,161,.12)")
                .set("position", "sticky").set("top", "0").set("z-index", "5");
        f.setWidthFull();
        return f;
    }

    private static Component sep() {
        Div d = new Div();
        d.getStyle().set("width", "1px").set("height", "26px")
                .set("background", "linear-gradient(180deg,transparent,rgba(13,71,161,.28),transparent)");
        return d;
    }

    private Component body() {
        VerticalLayout left = new VerticalLayout(chartCard(), cursorCard(), legend, readout);
        left.setPadding(false);
        left.setSpacing(true);
        left.addClassName("trends-scroll");
        left.getStyle().set("overflow-y", "auto").set("padding", "16px 16px 24px 20px");
        left.setSizeFull();

        Component right = penPanel();

        com.vaadin.flow.component.splitlayout.SplitLayout split =
                new com.vaadin.flow.component.splitlayout.SplitLayout(left, right);
        split.setSplitterPosition(74);
        split.setSizeFull();
        return split;
    }

    private Component chartCard() {
        chart.setWidth("100%");
        chart.getStyle().set("display", "block").set("cursor", "crosshair")
                .set("border-radius", "12px")
                .set("box-shadow", "0 12px 34px rgba(13,71,161,.14)")
                .set("background", "#fff");
        chart.getElement().addEventListener("click", e -> {
            double ox = jsonNum(e.getEventData().get("event.offsetX"));
            double cw = jsonNum(e.getEventData().get("event.target.clientWidth"));
            if (Double.isNaN(ox) || Double.isNaN(cw) || cw <= 0) return;
            double x = ox / cw * W;
            int pw = W - ML - MR;
            cursor = Math.max(0, Math.min(1, (x - ML) / pw));
            cursorRange.setProperty("value", String.valueOf((int) Math.round(cursor * 1000)));
            render();
        }).addEventData("event.offsetX").addEventData("event.target.clientWidth");

        statusLine.getStyle().set("font-size", "12px").set("color", "#546e7a");
        Div d = new Div(statusLine, chart);
        d.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "8px");
        d.setWidthFull();
        return d;
    }

    /**
     * Vaadin 25 отдаёт event data как Jackson JsonNode (tools.jackson).
     * Читаем число через строковое представление — без привязки к версии Jackson API.
     */
    private static double jsonNum(Object node) {
        if (node == null) return Double.NaN;
        try {
            return Double.parseDouble(node.toString().trim().replace("\"", ""));
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private Component cursorCard() {
        cursorRange.setAttribute("type", "range");
        cursorRange.setAttribute("min", "0");
        cursorRange.setAttribute("max", "1000");
        cursorRange.setProperty("value", "1000");
        cursorRange.setAttribute("class", "trends-range");
        cursorRange.addPropertyChangeListener("value", "input", e -> {
            String v = cursorRange.getProperty("value", "1000");
            try { cursor = Integer.parseInt(v) / 1000.0; } catch (Exception ignore) { }
            render();
        });
        cursorWrap.getElement().appendChild(cursorRange);
        cursorWrap.setWidthFull();

        Span cap = new Span("Курсор значений — клик по графику или ползунок");
        cap.getStyle().set("font-size", "12px").set("color", "#546e7a");
        Button end = new Button("В конец", VaadinIcon.FAST_FORWARD.create(), e -> {
            cursor = 1.0; cursorRange.setProperty("value", "1000"); render();
        });
        end.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        FlexLayout row = new FlexLayout(cap, end);
        row.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        row.setAlignItems(FlexComponent.Alignment.CENTER);
        row.setWidthFull();

        Div d = new Div(row, cursorWrap);
        d.getStyle().set("padding", "12px 14px").set("border-radius", "12px")
                .set("background", "rgba(255,255,255,.92)")
                .set("border", "1px solid rgba(13,71,161,.12)");
        d.setWidthFull();
        return d;
    }

    private Component penPanel() {
        tagPicker.setPlaceholder("Добавить тег из архива…");
        tagPicker.setWidthFull();
        tagPicker.setClearButtonVisible(true);
        tagPicker.setItemLabelGenerator(t -> t.getName() + "  ·  " + t.getDataType());
        tagPicker.setRenderer(new ComponentRenderer<>(t -> {
            Span n = new Span(t.getName());
            n.getStyle().set("font-weight", "600");
            Span m = new Span(t.getDataType() + " · " + nz(t.getSourceItemId()));
            m.getStyle().set("font-size", "11px").set("color", "#78909c");
            VerticalLayout v = new VerticalLayout(n, m);
            v.setPadding(false); v.setSpacing(false);
            return v;
        }));
        tagPicker.addValueChangeListener(e -> { if (e.getValue() != null) addPen(e.getValue()); });

        penCount.getStyle().set("font-size", "12px").set("color", "#546e7a");
        Button clear = new Button("Очистить", VaadinIcon.CLOSE_SMALL.create(), e -> {
            pens.clear(); refreshPens(); render();
        });
        clear.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);

        FlexLayout head = new FlexLayout(penCount, clear);
        head.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        head.setAlignItems(FlexComponent.Alignment.CENTER);
        head.setWidthFull();

        penList.setPadding(false); penList.setSpacing(true); penList.setWidthFull();
        Div scroll = new Div(penList);
        scroll.addClassName("trends-scroll");
        scroll.getStyle().set("overflow-y", "auto").set("flex", "1");
        scroll.setWidthFull();

        VerticalLayout p = new VerticalLayout(head, tagPicker, scroll);
        p.setPadding(true); p.setSpacing(true);
        p.setHeightFull();
        p.getStyle().set("background", "rgba(255,255,255,.9)")
                .set("border-left", "1px solid rgba(13,71,161,.12)");
        p.expand(scroll);
        return p;
    }

    // ------------------------------------------------------------------
    // Элементы управления
    // ------------------------------------------------------------------

    private void buildControls() {
        periodBox.setItems(Preset.values());
        periodBox.setItemLabelGenerator(p -> p.label);
        periodBox.setValue(Preset.H1);
        periodBox.setWidth("150px");
        periodBox.addValueChangeListener(e -> reload());

        modeBox.setItems("Raw", "Агрегаты", "Пики (MinMax)");
        modeBox.setValue("Raw");
        modeBox.setWidth("170px");
        modeBox.setTooltipText("Raw — первые N точек от начала периода; "
                + "Агрегаты — один агрегат на интервал; "
                + "Пики — min/max на пиксельный столбец по ВСЕМУ периоду "
                + "(BOOLEAN/STRING/DATETIME остаются в Raw)");
        modeBox.addValueChangeListener(e -> {
            String v = e.getValue();
            boolean a = "Агрегаты".equals(v);
            boolean mm = "Пики (MinMax)".equals(v);
            aggBox.setVisible(a);
            intervalField.setVisible(a);
            maxField.setVisible(!a && !mm);
            reload();
        });

        aggBox.setItems("Average", "Minimum", "Maximum", "Count", "TimeAverage");
        aggBox.setValue("Average");
        aggBox.setWidth("140px");
        aggBox.setVisible(false);
        aggBox.addValueChangeListener(e -> reload());

        intervalField.setMin(1); intervalField.setMax(86400); intervalField.setValue(60);
        intervalField.setWidth("120px"); intervalField.setVisible(false);
        intervalField.addValueChangeListener(e -> reload());

        maxField.setMin(100); maxField.setMax(MAX_POINTS); maxField.setValue(3000); maxField.setStep(500);
        maxField.setWidth("150px");
        maxField.addValueChangeListener(e -> reload());

        scaleBox.setItems("Авто", "Общая", "Две оси", "Нормализация");
        scaleBox.setValue("Авто");
        scaleBox.setWidth("150px");
        scaleBox.addValueChangeListener(e -> { refreshPens(); render(); });

        styleBox.setItems("Линия", "Ступени", "Точки");
        styleBox.setValue("Линия");
        styleBox.setWidth("120px");
        styleBox.addValueChangeListener(e -> {
            String v = styleBox.getValue();
            pens.forEach(p -> p.style = p.type == DataType.BOOLEAN && "Линия".equals(v) ? "Ступени" : v);
            refreshPens();
            render();
        });

        widthField.setMin(1); widthField.setMax(6); widthField.setValue(2); widthField.setStep(1);
        widthField.setWidth("110px");
        widthField.addValueChangeListener(e -> render());

        themeBox.setItems("Светлая", "Тёмная");
        themeBox.setValue("Светлая");
        themeBox.setWidth("120px");
        themeBox.addValueChangeListener(e -> render());

        gridCb.setValue(true); fillCb.setValue(false); alarmCb.setValue(true);
        simCb.setValue(true); qualityCb.setValue(true); legendCb.setValue(true);
        eventsCb.setValue(true);
        eventsCb.setTooltipText("Вертикальные маркеры срабатываний аларма из журнала");
        for (Checkbox c : List.of(gridCb, fillCb, alarmCb, simCb, qualityCb, eventsCb, legendCb)) {
            c.addValueChangeListener(e -> render());
        }

        tailCb.setValue(false);
        tailCb.setTooltipText("Автообновление относительного периода");
        tailCb.addValueChangeListener(e -> applyTail());
        tailSec.setMin(2); tailSec.setMax(60); tailSec.setValue(5); tailSec.setWidth("80px");
        tailSec.addValueChangeListener(e -> applyTail());

        legend.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        legend.getStyle().set("gap", "14px").set("width", "100%");
        readout.setWidthFull();
    }

    private void resetView() {
        scaleBox.setValue("Авто"); styleBox.setValue("Линия"); widthField.setValue(2);
        themeBox.setValue("Светлая");
        gridCb.setValue(true); fillCb.setValue(false); alarmCb.setValue(true);
        simCb.setValue(true); qualityCb.setValue(true); legendCb.setValue(true);
        // D-43: сброс возвращает разумные дефолты, а не ломает дискретный сигнал.
        pens.forEach(p -> p.style = p.type == DataType.BOOLEAN ? "Ступени" : "Линия");
        cursor = 1.0; cursorRange.setProperty("value", "1000");
        refreshPens(); render();
    }

    private void randomize() {
        if (historized.isEmpty()) { Notification.show("Нет историзируемых тегов"); return; }
        pens.clear();
        List<Tag> pool = new ArrayList<>(historized);
        java.util.Collections.shuffle(pool);
        pool.stream().filter(t -> numeric(t.getDataType())).limit(4).forEach(this::addPenSilent);
        refreshPens(); reload();
    }

    // ------------------------------------------------------------------
    // Перья
    // ------------------------------------------------------------------

    private void addPen(Tag t) { addPenSilent(t); tagPicker.clear(); refreshPens(); reload(); }

    private void addPenSilent(Tag t) {
        if (pens.stream().anyMatch(p -> p.tagId == t.getId())) return;
        if (pens.size() >= 8) { Notification.show("Максимум 8 перьев", 2000, Notification.Position.BOTTOM_END); return; }
        Pen p = new Pen(t, PALETTE[pens.size() % PALETTE.length]);
        // D-43: дискретный сигнал линией даёт наклонные переходы 0→1 — вводит
        // в заблуждение. Эталон: HistoryChartDialog.resolveStyle(boolRaw).
        if (t.getDataType() == DataType.BOOLEAN) p.style = "Ступени";
        pens.add(p);
    }

    private void refreshPens() {
        penList.removeAll();
        penCount.setText("Перья · " + pens.size() + " / 8");
        boolean twoAxes = "Две оси".equals(scaleBox.getValue());
        for (Pen p : pens) {
            penList.add(penCard(p, twoAxes));
        }
        if (pens.isEmpty()) {
            Span empty = new Span("Добавьте теги из архива — список выше.");
            empty.getStyle().set("color", "#78909c").set("font-size", "13px");
            penList.add(empty);
        }
    }

    private Component penCard(Pen p, boolean twoAxes) {
        ComboBox<String> color = new ComboBox<>();
        color.setItems(PALETTE);
        color.setValue(p.color);
        color.setWidth("62px");
        color.setItemLabelGenerator(h -> "");
        color.setRenderer(new ComponentRenderer<>(h -> dot(h, 14)));
        color.setPrefixComponent(dot(p.color, 12));
        color.addValueChangeListener(e -> {
            if (e.getValue() != null) {
                p.color = e.getValue();
                color.setPrefixComponent(dot(p.color, 12));
                refreshPens();
                render();
            }
        });

        Span name = new Span(p.name);
        name.getStyle().set("font-weight", "700").set("font-size", "13px")
                .set("overflow", "hidden").set("text-overflow", "ellipsis").set("white-space", "nowrap");
        name.getElement().setAttribute("title", p.name + " · " + nz(p.itemId));

        Button eye = new Button(p.visible ? VaadinIcon.EYE.create() : VaadinIcon.EYE_SLASH.create());
        eye.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        eye.setTooltipText(p.visible ? "Скрыть перо" : "Показать перо");
        eye.addClickListener(e -> { p.visible = !p.visible; refreshPens(); render(); });

        Button rm = new Button(VaadinIcon.CLOSE_SMALL.create());
        rm.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        rm.setTooltipText("Убрать из тренда");
        rm.addClickListener(e -> { pens.remove(p); refreshPens(); render(); });

        FlexLayout top = new FlexLayout(color, name, eye, rm);
        top.setAlignItems(FlexComponent.Alignment.CENTER);
        top.getStyle().set("gap", "6px").set("width", "100%");
        top.setFlexGrow(1, name);

        Select<String> axis = new Select<>();
        axis.setItems("L", "R");
        axis.setValue(p.axis);
        axis.setWidth("72px");
        axis.setEnabled(twoAxes);
        axis.setTooltipText("Ось значения");
        axis.addValueChangeListener(e -> { p.axis = e.getValue(); render(); });

        Select<String> style = new Select<>();
        style.setItems("Линия", "Ступени", "Точки");
        style.setValue(p.style);
        style.setWidth("104px");
        style.addValueChangeListener(e -> { p.style = e.getValue(); render(); });

        Span unit = new Span(String.valueOf(p.type));
        unit.getStyle().set("font-size", "11px").set("color", "#78909c");

        FlexLayout mid = new FlexLayout(axis, style, unit);
        mid.setAlignItems(FlexComponent.Alignment.CENTER);
        mid.getStyle().set("gap", "6px");

        Span st = new Span(statsText(p));
        st.getStyle().set("font-size", "11px").set("color", "#546e7a");

        VerticalLayout card = new VerticalLayout(top, mid, st);
        card.setPadding(false); card.setSpacing(false);
        card.addClassName("pen-card");
        card.getStyle().set("padding", "10px 12px").set("border-radius", "12px")
                .set("background", "#fff")
                .set("border", "1px solid rgba(13,71,161,.10)")
                .set("border-left", "4px solid " + p.color)
                .set("opacity", p.visible ? "1" : ".55");
        card.setWidthFull();
        return card;
    }

    private String statsText(Pen p) {
        if (p.pts.isEmpty()) return "нет данных в окне";
        StringBuilder b = new StringBuilder();
        b.append(p.pts.size()).append(" тчк · Good ").append(p.good * 100 / p.pts.size()).append('%');
        // В режиме «Пики» min/max точны (взяты из БД), а avg/duty посчитаны
        // по прореженной выборке — помечаем, чтобы не выдавать за факт.
        boolean approx = minMaxMode && prunable(p.type);
        if (p.type == DataType.BOOLEAN && !Double.isNaN(p.dutyTrue)) {
            b.append(" · TRUE ").append(String.format(Locale.ROOT, "%.1f", p.dutyTrue * 100))
                    .append("% времени · переключений ").append(p.transitions);
        } else if (!Double.isNaN(p.min)) {
            b.append(" · min ").append(fmt(p.min, p.type))
                    .append(" · max ").append(fmt(p.max, p.type))
                    .append(approx ? " · avg ≈ " : " · avg ").append(fmt(p.avg, p.type));
        }
        if (p.sim > 0) b.append(" · SIM ").append(p.sim);
        if (approx) b.append(" · по пикам");
        return b.toString();
    }

    private static Span dot(String hex, int size) {
        Span s = new Span();
        s.getStyle().set("display", "inline-block").set("width", size + "px").set("height", size + "px")
                .set("border-radius", "50%").set("background", hex).set("flex", "0 0 auto");
        return s;
    }

    // ------------------------------------------------------------------
    // Загрузка
    // ------------------------------------------------------------------

    /** Подпись режима для статус-строки и шапки экспорта. */
    private String modeLabel() {
        if (minMaxMode) return "Пики (MinMax)";
        if (aggregateMode) {
            int sec = intervalField.getValue() == null ? 60 : intervalField.getValue();
            String agg = aggBox.getValue() == null ? "Average" : aggBox.getValue();
            return agg + " / " + sec + " с";
        }
        return "Raw";
    }

    private void reload() {
        if (loading) return;
        List<Pen> active = pens.stream().filter(p -> p.visible).toList();
        if (active.isEmpty()) { pens.forEach(p -> p.pts = List.of()); render(); return; }
        Preset pr = periodBox.getValue() == null ? Preset.H1 : periodBox.getValue();
        Instant end = Instant.now();
        Instant start = end.minus(pr.span);
        final Instant fStart = start;
        final Instant fEnd = end;
        String mode = modeBox.getValue() == null ? "Raw" : modeBox.getValue();
        boolean agg = "Агрегаты".equals(mode);
        boolean mm = "Пики (MinMax)".equals(mode);
        String aggName = aggBox.getValue() == null ? "Average" : aggBox.getValue();
        int iv = (intervalField.getValue() == null ? 60 : intervalField.getValue()) * 1000;
        int max = Math.max(100, Math.min(MAX_POINTS, maxField.getValue() == null ? 3000 : maxField.getValue()));
        String label = TS.format(start) + " → " + TS.format(end);
        loading = true;
        statusLine.setText("Загрузка " + active.size() + " перьев…");
        UI ui = UI.getCurrent();
        Thread.ofVirtual().name("trends-load").start(() -> {
            Map<Long, List<Pt>> data = new LinkedHashMap<>();
            String err = null;
            try {
                for (Pen p : active) {
                    if (mm && prunable(p.type)) {
                        data.put(p.tagId, minMax(p.tagId, start, end));
                    } else if (agg) {
                        data.put(p.tagId, processed(p.tagId, start, end, iv, aggName));
                    } else {
                        data.put(p.tagId, raw(p.tagId, start, end, max));
                    }
                }
            } catch (Exception ex) {
                err = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            }
            final String fErr = err;
            ui.access(() -> {
                loading = false;
                aggregateMode = agg;
                minMaxMode = mm;
                rangeLabel = label;
                for (Pen p : pens) {
                    List<Pt> pts = data.getOrDefault(p.tagId, List.of());
                    // D-DT: DATETIME не рисуем линией по epoch-числу; значение
                    // показываем датой в курсоре/легенде (num=null → текстовый режим).
                    if (p.type == DataType.DATETIME) {
                        pts = pts.stream().map(q -> new Pt(q.ts(), null,
                                q.num() != null
                                        ? TagValueFormatter.format(q.num(), DataType.DATETIME)
                                        : q.text(),
                                q.quality(), q.sim())).toList();
                    }
                    p.pts = pts;
                    computeStats(p);
                }
                statusLine.setText(fErr != null ? "Ошибка: " + fErr
                        : label + " · " + modeLabel() + " · перьев: " + active.size());
                refreshPens();
                eventMarks = alarmEvents.forTags(
                        pens.stream().map(p -> p.tagId).toList(), fStart, fEnd, 500);
                render();
            });
        });
    }

    private List<Pt> raw(long id, Instant s, Instant e, int max) {
        boolean flags = history.simulationFlagsAvailable();
        List<Pt> out = new ArrayList<>();
        for (FlaggedSample f : history.rawFlagged(id, s, e, max)) {
            out.add(new Pt(f.ts(), f.num(), f.txt(), f.quality(), flags && f.sim()));
        }
        return out;
    }

    /**
     * Агрегаты и M4.
     *
     * <p>SIM-флаг определяется по БAKЕTU, вычисленному из метки времени, а не по
     * счётчику строк: у M4 число точек на бакет переменное (first/last/min/max),
     * и индекс строки не совпадает с индексом бакета. Для обычных агрегатов
     * (ts = start + i*iv) формула даёт тот же i — поведение не меняется.
     */
    private List<Pt> processed(long id, Instant s, Instant e, int iv, String agg) {
        Processed pr = history.processed(id, s, e, iv, agg);
        if (pr.errorStatus() != null) {
            throw new IllegalStateException("агрегация отклонена (0x" + Long.toHexString(pr.errorStatus()) + ")");
        }
        Set<Integer> simB = history.simulatedBuckets(id, s, e, iv);
        long base = s.toEpochMilli();
        long step = Math.max(1L, iv);
        List<Pt> out = new ArrayList<>();
        for (DataValue v : pr.values()) {
            DateTime dt = v.getSourceTime() != null ? v.getSourceTime() : v.getServerTime();
            Instant ts = dt == null ? Instant.now() : Instant.ofEpochMilli(dt.getJavaTime());
            Object r = v.getValue() == null ? null : v.getValue().getValue();
            Double n = null;
            String t = null;
            if (r instanceof Number nn) n = nn.doubleValue();
            else if (r instanceof Boolean b) n = b ? 1.0 : 0.0;
                // D-DT: HistoryQueryService.cast для DATETIME возвращает Milo DateTime
            else if (r instanceof DateTime d) n = d.isNull() ? null : (double) d.getJavaTime();
            else if (r != null) t = String.valueOf(r);
            int bucket = (int) Math.max(0L, (ts.toEpochMilli() - base) / step);
            out.add(new Pt(ts, n, t, status(v.getStatusCode()), simB.contains(bucket)));
        }
        return out;
    }

    /** Ширина области построения в пикселях — бюджет бакетов режима «Пики». */
    private static int plotWidth() {
        return W - ML - MR;
    }

    /**
     * Прореживание допустимо только для непрерывных числовых сигналов.
     * BOOLEAN — ступени: потерянная точка = потерянный фронт переключения.
     * STRING/DATETIME — min/max по ним не имеет смысла.
     */
    private static boolean prunable(DataType t) {
        return t != null && t != DataType.BOOLEAN
                && t != DataType.STRING && t != DataType.DATETIME;
    }

    /**
     * Режим «Пики»: M4 (first/last/min/max) на пиксельный столбец.
     *
     * <p>Бакетов = ширина/2 (M4 даёт до 4 точек на бакет → бюджет ≈ 2×ширина).
     * Период покрывается ЦЕЛИКОМ — в отличие от Raw, который берёт первые N
     * точек от начала. Точки приходят упорядоченными по (bucket, ts) с реальными
     * метками времени: линия точна (first/last), пики сохранены (min/max).
     *
     * <p>Интервал выравнивается вверх до целых секунд — путь агрегации в UI
     * всегда получает кратное 1000 мс; округление вверх сохраняет бюджет.
     */
    private List<Pt> minMax(long id, Instant s, Instant e) {
        long spanMs = Math.max(1L, Duration.between(s, e).toMillis());
        int buckets = Math.max(1, Math.min(plotWidth() / 2, MAX_POINTS / 4));
        long rawMs = Math.max(1L, spanMs / buckets);
        long aligned = ((rawMs + 999L) / 1000L) * 1000L;
        int iv = (int) Math.max(1000L, Math.min(aligned, Integer.MAX_VALUE));
        return processed(id, s, e, iv, "M4");
    }

    private static void computeStats(Pen p) {
        List<Double> v = p.pts.stream().filter(x -> x.num() != null).map(Pt::num).toList();
        p.min = v.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
        p.max = v.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
        p.avg = v.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
        p.last = p.pts.isEmpty() ? null : p.pts.get(p.pts.size() - 1).num();
        p.good = p.pts.stream().filter(x -> x.quality() != null && x.quality().startsWith("Good")).count();
        p.sim = p.pts.stream().filter(Pt::sim).count();

        // D-43: значение семпла действует до следующего; последний интервал
        // нулевой (to == ts) — иначе доля TRUE завышается на один период.
        p.dutyTrue = Double.NaN;
        p.transitions = 0;
        if (p.type == DataType.BOOLEAN && v.size() >= 2) {
            List<Pt> num = p.pts.stream().filter(x -> x.num() != null).toList();
            long t0 = num.get(0).ts().toEpochMilli();
            long t1 = num.get(num.size() - 1).ts().toEpochMilli();
            long trueMs = 0;
            long transitions = 0;
            for (int i = 0; i < num.size(); i++) {
                double val = num.get(i).num();
                long to = (i + 1 < num.size()) ? num.get(i + 1).ts().toEpochMilli() : t1;
                if (val != 0) trueMs += Math.max(0, to - num.get(i).ts().toEpochMilli());
                if (i > 0 && num.get(i - 1).num() != val) transitions++;
            }
            long total = Math.max(1, t1 - t0);
            p.dutyTrue = (double) trueMs / total;
            p.transitions = transitions;
        }
    }

    // ------------------------------------------------------------------
    // Отрисовка
    // ------------------------------------------------------------------

    private void render() {
        List<Pen> vis = pens.stream().filter(p -> p.visible && !p.pts.isEmpty()).toList();
        if (vis.isEmpty()) {
            svg = placeholder("Добавьте перья и нажмите «Обновить»");
            chart.setSrc(uri(svg));
            legend.removeAll();
            readout.removeAll();
            return;
        }
        svg = draw(vis, false);
        chart.setSrc(uri(svg));
        buildLegend(vis);
        buildReadout(vis);
    }

    private String draw(List<Pen> vis, boolean export) {
        boolean dark = "Тёмная".equals(themeBox.getValue());
        String bg = dark ? "#0f1720" : "#ffffff";
        String grid = dark ? "#22303c" : "#eceff1";
        String axis = dark ? "#546e7a" : "#9e9e9e";
        String txt = dark ? "#b0bec5" : "#546e7a";
        String title = dark ? "#eceff1" : "#263238";

        String scale = resolveScale(vis);
        boolean norm = "Нормализация".equals(scale);
        boolean two = "Две оси".equals(scale);

        List<Pen> leftG = two ? vis.stream().filter(p -> !"R".equals(p.axis)).toList() : vis;
        List<Pen> rightG = two ? vis.stream().filter(p -> "R".equals(p.axis)).toList() : List.of();
        if (two && (leftG.isEmpty() || rightG.isEmpty())) { leftG = vis; rightG = List.of(); two = false; }

        Axis axL = norm ? new Axis(0, 100, 0, List.of(0., 25., 50., 75., 100.)) : axisOf(leftG);
        Axis axR = rightG.isEmpty() ? null : axisOf(rightG);

        long t0 = vis.stream().mapToLong(p -> p.pts.get(0).ts().toEpochMilli()).min().orElse(0);
        long t1 = vis.stream().mapToLong(p -> p.pts.get(p.pts.size() - 1).ts().toEpochMilli()).max().orElse(1);
        if (t1 <= t0) t1 = t0 + 1;

        int pw = W - ML - MR, ph = H - MT - MB;
        int hh = export ? HEADER_H : 0;
        List<String> legRows = export ? legendRows(vis) : List.of();
        int legH = export ? 20 + legRows.size() * 18 : 0;

        StringBuilder s = new StringBuilder(16384);
        s.append("<svg xmlns='http://www.w3.org/2000/svg' width='").append(W)
                .append("' height='").append(hh + H + legH).append("'>")
                .append("<rect width='100%' height='100%' fill='").append(bg).append("'/>");
        if (export) header(s, vis, title, txt);
        s.append("<g transform='translate(0,").append(hh).append(")'>");

        if (Boolean.TRUE.equals(simCb.getValue()) && vis.size() == 1) {
            Pen p = vis.get(0);
            int i = 0;
            while (i < p.pts.size()) {
                if (!p.pts.get(i).sim()) { i++; continue; }
                int j = i;
                while (j + 1 < p.pts.size() && p.pts.get(j + 1).sim()) j++;
                long a = p.pts.get(i).ts().toEpochMilli();
                long b = j + 1 < p.pts.size() ? p.pts.get(j + 1).ts().toEpochMilli() : t1;
                int x0 = px(a, t0, t1, pw), x1 = Math.max(x0 + 1, px(b, t0, t1, pw));
                s.append("<rect x='").append(x0).append("' y='").append(MT).append("' width='")
                        .append(x1 - x0).append("' height='").append(ph)
                        .append("' fill='#8e24aa' fill-opacity='0.08'/>");
                i = j + 1;
            }
        }

        if (Boolean.TRUE.equals(gridCb.getValue())) {
            for (Double t : axL.ticks()) {
                int y = py(t, axL, ph);
                s.append("<line x1='").append(ML).append("' y1='").append(y).append("' x2='")
                        .append(ML + pw).append("' y2='").append(y).append("' stroke='").append(grid).append("'/>");
            }
            for (int i = 0; i <= 6; i++) {
                int x = ML + pw * i / 6;
                s.append("<line x1='").append(x).append("' y1='").append(MT).append("' x2='")
                        .append(x).append("' y2='").append(MT + ph).append("' stroke='").append(grid).append("'/>");
            }
        }

        int stroke = Math.max(1, Math.min(6, widthField.getValue() == null ? 2 : widthField.getValue()));
        for (Pen p : vis) {
            Axis ax = (axR != null && "R".equals(p.axis)) ? axR : axL;
            List<Pt> pts = p.pts.stream().filter(x -> x.num() != null).toList();
            if (pts.isEmpty()) continue;
            String style = p.style;
            int i = 0;
            while (i < pts.size()) {
                boolean sim = pts.get(i).sim() && Boolean.TRUE.equals(simCb.getValue());
                int j = i;
                while (j + 1 < pts.size()
                        && (pts.get(j + 1).sim() && Boolean.TRUE.equals(simCb.getValue())) == sim) j++;
                int e2 = Math.min(j + 1, pts.size() - 1);
                List<Pt> run = pts.subList(i, e2 + 1);
                String dash = sim ? " stroke-dasharray='6 4'" : "";
                if ("Точки".equals(style)) {
                    for (Pt q : run) {
                        s.append("<circle cx='").append(px(q.ts().toEpochMilli(), t0, t1, pw))
                                .append("' cy='").append(py(map(p, q.num(), ax, norm), ax, ph))
                                .append("' r='2.3' fill='").append(p.color).append("'/>");
                    }
                } else if (run.size() >= 2) {
                    String d = path(run, p, ax, norm, style, t0, t1, pw, ph);
                    if (Boolean.TRUE.equals(fillCb.getValue())) {
                        int yb = py(ax.lo(), ax, ph);
                        s.append("<path d='").append(d).append(" L ")
                                .append(px(run.get(run.size() - 1).ts().toEpochMilli(), t0, t1, pw)).append(",").append(yb)
                                .append(" L ").append(px(run.get(0).ts().toEpochMilli(), t0, t1, pw)).append(",").append(yb)
                                .append(" Z' fill='").append(p.color).append("' fill-opacity='0.10' stroke='none'/>");
                    }
                    s.append("<path d='").append(d).append("' fill='none' stroke='").append(p.color)
                            .append("' stroke-width='").append(stroke).append("'").append(dash)
                            .append(" stroke-linejoin='round'/>");
                }
                i = j + 1;
            }
            if (Boolean.TRUE.equals(qualityCb.getValue())) {
                for (Pt q : pts) {
                    if (q.quality() != null && !q.quality().startsWith("Good")) {
                        s.append("<circle cx='").append(px(q.ts().toEpochMilli(), t0, t1, pw))
                                .append("' cy='").append(py(map(p, q.num(), ax, norm), ax, ph))
                                .append("' r='2.6' fill='")
                                .append(q.quality().startsWith("Uncertain") ? "#fb8c00" : "#e53935").append("'/>");
                    }
                }
            }
            if (Boolean.TRUE.equals(alarmCb.getValue())) {
                for (Alarm a : alarms(p)) {
                    // Булева ось: уставки 0/1 совпадают с FALSE/TRUE — линии
                    // поверх подписей не рисуем (как в HistoryChartDialog).
                    if (ax.bool() && (a.value() == 0 || a.value() == 1)) continue;
                    double mv = map(p, a.value(), ax, norm);
                    if (mv < ax.lo() || mv > ax.hi()) continue;
                    int y = py(mv, ax, ph);
                    s.append("<line x1='").append(ML).append("' y1='").append(y).append("' x2='")
                            .append(ML + pw).append("' y2='").append(y).append("' stroke='").append(a.color())
                            .append("' stroke-width='1.2' stroke-dasharray='7 5' opacity='.85'/>");
                    String lb = p.name + " " + a.label() + " " + fmt(a.value(), p.type);
                    int w = 6 * lb.length() + 10;
                    s.append("<rect x='").append(ML + pw - w).append("' y='").append(Math.max(MT, y - 14))
                            .append("' width='").append(w).append("' height='13' rx='3' fill='").append(bg)
                            .append("' fill-opacity='.85'/>")
                            .append("<text x='").append(ML + pw - 4).append("' y='").append(Math.max(MT + 10, y - 3))
                            .append("' font-size='10' font-family='sans-serif' fill='").append(a.color())
                            .append("' text-anchor='end'>").append(esc(lb)).append("</text>");
                }
            }
        }
        if (Boolean.TRUE.equals(eventsCb.getValue()) && !eventMarks.isEmpty()) {
            for (AlarmEventService.Event ev : eventMarks) {
                long et = ev.ts().toEpochMilli();
                if (et < t0 || et > t1) continue;
                int ex = px(et, t0, t1, pw);
                String c = ev.color() == null ? "#d81b60" : ev.color();
                s.append("<line x1='").append(ex).append("' y1='").append(MT).append("' x2='")
                        .append(ex).append("' y2='").append(MT + ph).append("' stroke='").append(c)
                        .append("' stroke-width='1' stroke-dasharray='3 3' opacity='")
                        .append(ev.active() ? ".9" : ".45").append("'/>");
                if (ev.active()) {
                    s.append("<path d='M ").append(ex).append(",").append(MT)
                            .append(" l 5,7 l -10,0 Z' fill='").append(c).append("'/>");
                    s.append("<text x='").append(ex + 7).append("' y='").append(MT + 10)
                            .append("' font-size='9' font-family='sans-serif' fill='").append(c).append("'>")
                            .append(esc(ev.level())).append("</text>");
                }
            }
        }
        // курсор
        long ct = t0 + (long) ((t1 - t0) * cursor);
        int cx = px(ct, t0, t1, pw);
        s.append("<line x1='").append(cx).append("' y1='").append(MT).append("' x2='").append(cx)
                .append("' y2='").append(MT + ph).append("' stroke='#d81b60' stroke-width='1.3'/>");
        for (Pen p : vis) {
            Pt q = at(p, ct);
            if (q == null || q.num() == null) continue;
            Axis ax = (axR != null && "R".equals(p.axis)) ? axR : axL;
            s.append("<circle cx='").append(cx).append("' cy='").append(py(map(p, q.num(), ax, norm), ax, ph))
                    .append("' r='4' fill='").append(p.color).append("' stroke='").append(bg).append("' stroke-width='1.6'/>");
        }

        // оси
        s.append("<line x1='").append(ML).append("' y1='").append(MT).append("' x2='").append(ML)
                .append("' y2='").append(MT + ph).append("' stroke='").append(axis).append("'/>")
                .append("<line x1='").append(ML).append("' y1='").append(MT + ph).append("' x2='")
                .append(ML + pw).append("' y2='").append(MT + ph).append("' stroke='").append(axis).append("'/>");
        for (Double t : axL.ticks()) {
            s.append("<text x='").append(ML - 8).append("' y='").append(py(t, axL, ph) + 4)
                    .append("' font-size='11' font-family='sans-serif' fill='").append(txt)
                    .append("' text-anchor='end'>").append(norm ? (t.intValue() + " %") : tick(t, axL)).append("</text>");
        }
        if (axR != null) {
            s.append("<line x1='").append(ML + pw).append("' y1='").append(MT).append("' x2='")
                    .append(ML + pw).append("' y2='").append(MT + ph).append("' stroke='").append(axis).append("'/>");
            for (Double t : axR.ticks()) {
                s.append("<text x='").append(ML + pw + 8).append("' y='").append(py(t, axR, ph) + 4)
                        .append("' font-size='11' font-family='sans-serif' fill='").append(txt).append("'>")
                        .append(tick(t, axR)).append("</text>");
            }
        }
        DateTimeFormatter af = (t1 - t0) > Duration.ofDays(2).toMillis() ? AX_D : AX_T;
        for (int i = 0; i <= 6; i++) {
            long t = t0 + (t1 - t0) * i / 6;
            s.append("<text x='").append(ML + pw * i / 6).append("' y='").append(MT + ph + 18)
                    .append("' font-size='11' font-family='sans-serif' fill='").append(txt)
                    .append("' text-anchor='middle'>").append(esc(af.format(Instant.ofEpochMilli(t)))).append("</text>");
        }
        s.append("<text x='").append(ML).append("' y='").append(MT + ph + 36)
                .append("' font-size='11' font-family='sans-serif' fill='#d81b60'>")
                .append(esc("курсор: " + TS.format(Instant.ofEpochMilli(ct)))).append("</text>");
        s.append("</g>");
        if (export) exportLegend(s, legRows, hh + H, txt, axis);
        s.append("</svg>");
        return s.toString();
    }

    private String resolveScale(List<Pen> vis) {
        String s = scaleBox.getValue();
        if (!"Авто".equals(s)) return s;
        Set<DataType> types = new LinkedHashSet<>();
        vis.forEach(p -> types.add(p.type));
        return types.size() <= 1 ? "Общая" : "Нормализация";
    }

    private static double map(Pen p, double v, Axis ax, boolean norm) {
        if (!norm) return v;
        double lo = p.min, hi = p.max;
        if (Double.isNaN(lo) || Double.isNaN(hi) || hi <= lo) { lo -= 1; hi += 1; }
        return (v - lo) / (hi - lo) * 100.0;
    }

    private Axis axisOf(List<Pen> group) {
        // D-43: как в HistoryChartDialog.renderSvg — для BOOLEAN ось строго 0..1,
        // тики 0/1, подписи FALSE/TRUE. Уставки в vals не подмешиваем:
        // диапазон фиксирован, линии уставок draw() нарисует сам, если попадут в 0..1.
        boolean allBool = !group.isEmpty()
                && group.stream().allMatch(p -> p.type == DataType.BOOLEAN);
        if (allBool) {
            return new Axis(0, 1, 0, List.of(0.0, 1.0), true);
        }

        List<Double> vals = new ArrayList<>();
        boolean integral = !group.isEmpty();
        for (Pen p : group) {
            if (!numeric(p.type)) integral = false;
            for (Pt q : p.pts) if (q.num() != null) vals.add(q.num());
            if (Boolean.TRUE.equals(alarmCb.getValue())) for (Alarm a : alarms(p)) vals.add(a.value());
        }
        if (vals.isEmpty()) vals = List.of(0.0, 1.0);
        return nice(vals, integral);
    }

    private static Axis nice(List<Double> vals, boolean integral) {
        double lo = vals.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double hi = vals.stream().mapToDouble(Double::doubleValue).max().orElse(1);
        if (hi - lo < 1e-12) {
            if (integral) { lo -= 1; hi += 1; }
            else { double d = Math.max(1e-6, Math.abs(hi) * .05); lo -= d; hi += d; }
        }
        double step = step((hi - lo) / 4.0, integral);
        double a = Math.floor(lo / step) * step, b = Math.ceil(hi / step) * step;
        int guard = 0;
        while ((b - a) / step > 8 && guard++ < 16) {
            step = step(step * 2, integral);
            a = Math.floor(lo / step) * step; b = Math.ceil(hi / step) * step;
        }

        // Предохранители цикла тиков: раньше for (v = a; v <= b; v += step)
        // не был ограничен. При step меньше ULP значения a приращение v += step
        // не меняет v — бесконечный цикл с ростом ArrayList<Double>.
        // Тики нужны для отображения: больше 64 бессмысленно.
        List<Double> t = new ArrayList<>();
        double v = a;
        int tickGuard = 0;
        while (v <= b + step * 1e-6 && tickGuard++ < 64) {
            t.add(Math.abs(v) < step * 1e-6 ? 0 : Math.round(v / step) * step);
            double next = v + step;
            if (next <= v) {
                break;   // шаг не представим в double при таком v — дальше не продвинемся
            }
            v = next;
        }
        if (t.isEmpty()) {
            t.add(a);
        }
        int dec = integral ? 0 : Math.max(0, (int) Math.ceil(-Math.log10(step) - 1e-9));
        return new Axis(a, b, dec, t);
    }
    private static double step(double raw, boolean integral) {
        if (raw <= 0 || !Double.isFinite(raw)) return 1;
        double base = Math.pow(10, Math.floor(Math.log10(raw)));
        double f = raw / base;
        double n = f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10;
        double s = n * base;
        return integral ? Math.max(1, Math.round(s)) : s;
    }

    /** D-43: перенос yLabel из HistoryChartDialog — для булевой оси FALSE/TRUE. */
    private static String tick(double v, Axis ax) {
        if (ax.bool()) return v >= 0.5 ? "TRUE" : "FALSE";
        return ax.dec() == 0 ? String.valueOf(Math.round(v))
                : String.format(Locale.ROOT, "%." + ax.dec() + "f", v);
    }

    private static int px(long t, long t0, long t1, int pw) {
        return ML + (int) ((t - t0) * (long) pw / Math.max(1, t1 - t0));
    }

    private static int py(double v, Axis ax, int ph) {
        double r = (v - ax.lo()) / Math.max(1e-12, ax.hi() - ax.lo());
        return MT + ph - (int) (Math.max(0, Math.min(1, r)) * ph);
    }

    private String path(List<Pt> run, Pen p, Axis ax, boolean norm, String style,
                        long t0, long t1, int pw, int ph) {
        StringBuilder d = new StringBuilder();
        int y = py(map(p, run.get(0).num(), ax, norm), ax, ph);
        d.append("M ").append(px(run.get(0).ts().toEpochMilli(), t0, t1, pw)).append(",").append(y);
        for (int i = 1; i < run.size(); i++) {
            Pt q = run.get(i);
            int nx = px(q.ts().toEpochMilli(), t0, t1, pw);
            int ny = py(map(p, q.num(), ax, norm), ax, ph);
            if ("Ступени".equals(style)) d.append(" L ").append(nx).append(",").append(y);
            d.append(" L ").append(nx).append(",").append(ny);
            y = ny;
        }
        return d.toString();
    }

    private static Pt at(Pen p, long t) {
        List<Pt> a = p.pts;
        if (a.isEmpty()) return null;
        int lo = 0, hi = a.size() - 1, res = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (a.get(mid).ts().toEpochMilli() <= t) { res = mid; lo = mid + 1; } else hi = mid - 1;
        }
        return res < 0 ? a.get(0) : a.get(res);
    }

    // ------------------------------------------------------------------
    // Легенда и readout
    // ------------------------------------------------------------------

    private void buildLegend(List<Pen> vis) {
        legend.removeAll();
        if (!Boolean.TRUE.equals(legendCb.getValue())) return;
        for (Pen p : vis) {
            Span line = new Span();
            line.getStyle().set("display", "inline-block").set("width", "22px").set("height", "0")
                    .set("border-top", "3px " + ("Точки".equals(p.style) ? "dotted " : "solid ") + p.color);
            Span n = new Span(p.name);
            n.getStyle().set("font-size", "12px").set("font-weight", "600");
            Span v = new Span(p.last == null ? "—" : fmt(p.last, p.type));
            v.getStyle().set("font-size", "12px").set("color", p.color).set("font-weight", "700");
            HorizontalLayout h = new HorizontalLayout(line, n, v);
            h.setSpacing(false); h.setPadding(false);
            h.setAlignItems(FlexComponent.Alignment.CENTER);
            h.getStyle().set("gap", "6px").set("padding", "4px 10px").set("border-radius", "999px")
                    .set("background", "rgba(255,255,255,.9)").set("border", "1px solid rgba(13,71,161,.12)");
            legend.add(h);
        }
    }

    private void buildReadout(List<Pen> vis) {
        readout.removeAll();
        long t0 = vis.stream().mapToLong(p -> p.pts.get(0).ts().toEpochMilli()).min().orElse(0);
        long t1 = vis.stream().mapToLong(p -> p.pts.get(p.pts.size() - 1).ts().toEpochMilli()).max().orElse(1);
        long ct = t0 + (long) ((t1 - t0) * cursor);

        Span head = new Span("Значения на курсоре · " + TS.format(Instant.ofEpochMilli(ct)));
        head.getStyle().set("font-size", "12px").set("font-weight", "700").set("color", "#37474f");

        FlexLayout rows = new FlexLayout();
        rows.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        rows.getStyle().set("gap", "10px").set("width", "100%");
        for (Pen p : vis) {
            Pt q = at(p, ct);
            Span dot = dot(p.color, 10);
            Span n = new Span(p.name);
            n.getStyle().set("font-size", "12px").set("max-width", "180px")
                    .set("overflow", "hidden").set("text-overflow", "ellipsis").set("white-space", "nowrap");
            Span val = new Span(q == null ? "—" : (q.num() != null ? fmt(q.num(), p.type) : nz(q.text())));
            val.getStyle().set("font-size", "14px").set("font-weight", "700").set("color", p.color);
            Span ql = new Span(q == null ? "" : nz(q.quality()));
            ql.getStyle().set("font-size", "10px")
                    .set("color", q != null && q.quality() != null && q.quality().startsWith("Good")
                            ? "#2e7d32" : q != null && q.quality() != null && q.quality().startsWith("Uncertain")
                            ? "#fb8c00" : "#e53935");
            FlexLayout cap = new FlexLayout(dot, n);
            cap.setAlignItems(FlexComponent.Alignment.CENTER);
            cap.getStyle().set("gap", "6px");
            VerticalLayout cell = new VerticalLayout(cap, val, ql);
            cell.setPadding(false); cell.setSpacing(false);
            cell.getStyle().set("padding", "8px 12px").set("border-radius", "10px")
                    .set("background", "#fff").set("border", "1px solid rgba(13,71,161,.10)")
                    .set("min-width", "180px");
            rows.add(cell);
        }
        VerticalLayout box = new VerticalLayout(head, rows);
        box.setPadding(false); box.setSpacing(true);
        box.getStyle().set("padding", "12px 14px").set("border-radius", "12px")
                .set("background", "rgba(255,255,255,.92)").set("border", "1px solid rgba(13,71,161,.12)");
        box.setWidthFull();
        readout.add(box);
    }

    // ------------------------------------------------------------------
    // Уставки
    // ------------------------------------------------------------------

    /**
     * Уставки пера из TagAttributesConfig — единой точки правды:
     * per-level tuning.color + схема HH/H/LL/L. Плоские highColor/lowColor
     * больше не читаются (TagDialog пишет их как null).
     */
    private List<Alarm> alarms(Pen p) {
        TagAttributesConfig cfg = TagAttributesConfig.parse(p.attrs);
        if (!cfg.effectiveAlarmEnabled()) return List.of();
        double k = cfg.scaleFactor() != null ? cfg.scaleFactor() : 1.0;
        double f = cfg.effectiveAlarmOnScaledValue() || k == 0 ? 1.0 : k;
        List<Alarm> out = new ArrayList<>();
        for (String level : cfg.enabledLevels()) {
            Double preset = cfg.presetOf(level);
            if (preset == null) continue;
            out.add(new Alarm(level, preset * f, cfg.effectiveLevelColor(level)));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Экспорт
    // ------------------------------------------------------------------

    private void header(StringBuilder s, List<Pen> vis, String title, String txt) {
        s.append("<text x='18' y='26' font-size='16' font-family='sans-serif' font-weight='700' fill='").append(title)
                .append("'>Тренды · ").append(vis.size()).append(" перьев</text>");
        s.append("<text x='18' y='46' font-size='11' font-family='sans-serif' fill='").append(txt).append("'>")
                .append(esc(rangeLabel)).append(" · ").append(esc(modeLabel()))
                .append(" · шкала: ").append(esc(resolveScale(vis))).append("</text>");
        s.append("<text x='").append(W - 18).append("' y='26' font-size='11' font-family='sans-serif' fill='")
                .append(txt).append("' text-anchor='end'>Сформировано: ")
                .append(esc(TS.format(Instant.now()) + " " + ZoneId.systemDefault().getId())).append("</text>");
        s.append("<line x1='18' y1='56' x2='").append(W - 18).append("' y2='56' stroke='").append(txt)
                .append("' opacity='.3'/>");
    }

    private List<String> legendRows(List<Pen> vis) {
        List<String> r = new ArrayList<>();
        boolean approx = minMaxMode;
        for (Pen p : vis) {
            StringBuilder b = new StringBuilder(p.name).append("  [").append(p.type).append("]");
            if (p.type == DataType.BOOLEAN && !Double.isNaN(p.dutyTrue)) {
                b.append("  TRUE ").append(String.format(Locale.ROOT, "%.1f", p.dutyTrue * 100))
                        .append("% времени  переключений ").append(p.transitions);
            } else if (!Double.isNaN(p.min)) {
                b.append("  min ").append(fmt(p.min, p.type))
                        .append("  max ").append(fmt(p.max, p.type))
                        .append(approx && prunable(p.type) ? "  avg≈ " : "  avg ")
                        .append(fmt(p.avg, p.type));
            }
            for (Alarm a : alarms(p)) b.append("  · ").append(a.label()).append("=").append(fmt(a.value(), p.type));
            r.add(p.color + "|" + b);
        }
        return r;
    }

    private void exportLegend(StringBuilder s, List<String> rows, int y0, String txt, String axis) {
        s.append("<line x1='18' y1='").append(y0).append("' x2='").append(W - 18).append("' y2='")
                .append(y0).append("' stroke='").append(axis).append("' opacity='.4'/>");
        int y = y0 + 20;
        for (String row : rows) {
            int i = row.indexOf('|');
            String c = row.substring(0, i), t = row.substring(i + 1);
            s.append("<line x1='18' y1='").append(y - 4).append("' x2='40' y2='").append(y - 4)
                    .append("' stroke='").append(c).append("' stroke-width='3'/>");
            s.append("<text x='48' y='").append(y).append("' font-size='11' font-family='sans-serif' fill='")
                    .append(txt).append("'>").append(esc(t)).append("</text>");
            y += 18;
        }
    }

    private void exportSvg() {
        List<Pen> vis = pens.stream().filter(p -> p.visible && !p.pts.isEmpty()).toList();
        if (vis.isEmpty()) { Notification.show("Нет данных для экспорта"); return; }
        String out = draw(vis, true);
        String name = "trends-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".svg";
        download(uri(out), name);
    }

    private void exportCsv() {
        List<Pen> vis = pens.stream().filter(p -> p.visible && !p.pts.isEmpty()).toList();
        if (vis.isEmpty()) { Notification.show("Нет данных для экспорта"); return; }

        // Общая шкала времени. Лимит проверяется на каждом добавлении:
        // прежний break выходил только из внутреннего цикла, и лимит превышался.
        TreeSet<Long> timeline = new TreeSet<>();
        outer:
        for (Pen p : vis) {
            for (Pt q : p.pts) {
                timeline.add(q.ts().toEpochMilli());
                if (timeline.size() >= 20_000) {
                    break outer;
                }
            }
        }

        StringBuilder b = new StringBuilder("\uFEFF");   // BOM — кириллица в Excel
        b.append("ts");
        for (Pen p : vis) {
            b.append(';').append(CsvCell.escape(p.name));
        }
        b.append('\n');
        for (Long t : timeline) {
            b.append(Instant.ofEpochMilli(t));
            for (Pen p : vis) {
                Pt q = at(p, t);
                String cell = q == null ? ""
                        : q.num() != null ? String.valueOf(q.num()) : nz(q.text());
                b.append(';').append(CsvCell.escape(cell));
            }
            b.append('\n');
        }
        String name = "trends-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv";
        downloadBlob(b.toString().getBytes(StandardCharsets.UTF_8), name, "text/csv;charset=utf-8");
    }

    private void download(String href, String name) {
        UI.getCurrent().getPage().executeJs(
                "const a=document.createElement('a');a.href=$0;a.download=$1;"
                        + "document.body.appendChild(a);a.click();a.remove();", href, name);
    }

    /**
     * Выгрузка файлом через Blob, а не data-URI: у data-URI есть предел длины,
     * и большой парк тегов в него не помещается. SVG остаётся на data-URI —
     * он короткий и этот путь уже проверен.
     */
    private void downloadBlob(byte[] bytes, String name, String mime) {
        String base64 = Base64.getEncoder().encodeToString(bytes);
        UI.getCurrent().getPage().executeJs(
                "const bin = atob($0);"
                        + "const buf = new Uint8Array(bin.length);"
                        + "for (let i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }"
                        + "const url = URL.createObjectURL(new Blob([buf], { type: $2 }));"
                        + "const a = document.createElement('a');"
                        + "a.href = url; a.download = $1; a.style.display = 'none';"
                        + "document.body.appendChild(a); a.click();"
                        + "setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1000);",
                base64, name, mime);
    }

    // ------------------------------------------------------------------
    // Виды
    // ------------------------------------------------------------------

    private void saveViewDialog() {
        if (pens.isEmpty()) { Notification.show("Добавьте перья перед сохранением"); return; }
        Dialog d = new Dialog();
        d.setHeaderTitle("Сохранить набор перьев");
        TextField name = new TextField("Название");
        name.setWidthFull();
        name.setValue("Вид " + (pens.size()) + " перьев");
        d.add(name);
        Button ok = new Button("Сохранить", e -> {
            String n = name.getValue() == null ? "" : name.getValue().trim();
            if (n.isEmpty()) { Notification.show("Введите название"); return; }
            persistView(n);
            d.close();
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);
        d.open();
    }

    private void persistView(String name) {
        try {
            List<Map<String, Object>> payload = new ArrayList<>();
            for (Pen p : pens) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("tagId", p.tagId); m.put("color", p.color);
                m.put("axis", p.axis); m.put("style", p.style); m.put("visible", p.visible);
                payload.add(m);
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("pens", payload);
            view.put("period", periodBox.getValue().name());
            view.put("mode", modeBox.getValue());
            view.put("agg", aggBox.getValue());
            view.put("interval", intervalField.getValue());
            view.put("max", maxField.getValue());
            view.put("scale", scaleBox.getValue());
            view.put("theme", themeBox.getValue());
            String json = JSON.writeValueAsString(view);
            UI.getCurrent().getPage().executeJs(
                            "const k=$0;const o=JSON.parse(localStorage.getItem(k)||'{}');o[$1]=$2;"
                                    + "localStorage.setItem(k,JSON.stringify(o));return JSON.stringify(Object.keys(o));",
                            VIEWS_KEY, name, json)
                    .then(String.class, this::fillViews);
            Notification.show("Вид «" + name + "» сохранён", 2000, Notification.Position.BOTTOM_END);
        } catch (Exception e) {
            Notification.show("Не удалось сохранить вид: " + e.getMessage());
        }
    }

    private void loadView(String name) {
        UI.getCurrent().getPage().executeJs(
                        "const o=JSON.parse(localStorage.getItem($0)||'{}');return o[$1]||'';", VIEWS_KEY, name)
                .then(String.class, json -> {
                    if (json == null || json.isBlank()) return;
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> v = JSON.readValue(json, Map.class);
                        periodBox.setValue(Preset.valueOf(String.valueOf(v.get("period"))));
                        modeBox.setValue(String.valueOf(v.get("mode")));
                        aggBox.setValue(String.valueOf(v.get("agg")));
                        intervalField.setValue(((Number) v.get("interval")).intValue());
                        maxField.setValue(((Number) v.get("max")).intValue());
                        scaleBox.setValue(String.valueOf(v.get("scale")));
                        themeBox.setValue(String.valueOf(v.get("theme")));
                        pens.clear();
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> ps = (List<Map<String, Object>>) v.get("pens");
                        Map<Long, Tag> byId = new LinkedHashMap<>();
                        historized.forEach(t -> byId.put(t.getId(), t));
                        for (Map<String, Object> m : ps) {
                            Tag t = byId.get(((Number) m.get("tagId")).longValue());
                            if (t == null) continue;
                            Pen p = new Pen(t, String.valueOf(m.get("color")));
                            p.axis = String.valueOf(m.get("axis"));
                            p.style = String.valueOf(m.get("style"));
                            p.visible = Boolean.TRUE.equals(m.get("visible"));
                            pens.add(p);
                        }
                        refreshPens();
                        reload();
                    } catch (Exception ex) {
                        Notification.show("Вид повреждён: " + ex.getMessage());
                    }
                });
    }

    private void deleteView() {
        String n = viewsBox.getValue();
        if (n == null) { Notification.show("Выберите вид"); return; }
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Удалить вид?");
        c.setText("«" + n + "» будет удалён из этого браузера.");
        c.setCancelable(true);
        c.setConfirmText("Удалить");
        c.addConfirmListener(e -> UI.getCurrent().getPage().executeJs(
                        "const k=$0;const o=JSON.parse(localStorage.getItem(k)||'{}');delete o[$1];"
                                + "localStorage.setItem(k,JSON.stringify(o));return JSON.stringify(Object.keys(o));",
                        VIEWS_KEY, n)
                .then(String.class, keys -> { fillViews(keys); viewsBox.clear(); }));
        c.open();
    }

    private void fillViews(String json) {
        try {
            String[] keys = (json == null || json.isBlank())
                    ? new String[0] : JSON.readValue(json, String[].class);
            viewsBox.setItems(keys);
        } catch (Exception e) {
            viewsBox.setItems(new String[0]);
        }
    }

    // ------------------------------------------------------------------
    // Live-хвост
    // ------------------------------------------------------------------

    private void applyTail() {
        stopTail();
        if (!Boolean.TRUE.equals(tailCb.getValue())) return;
        UI ui = getUI().orElse(null);
        if (ui == null) return;
        int sec = Math.max(2, tailSec.getValue() == null ? 5 : tailSec.getValue());
        tail = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofVirtual().name("trends-tail").unstarted(r));
        tail.scheduleAtFixedRate(() -> {
            if (ui.isClosing()) { stopTail(); return; }
            ui.access(this::reload);
        }, sec, sec, TimeUnit.SECONDS);
    }

    private void stopTail() {
        if (tail != null) { tail.shutdownNow(); tail = null; }
    }

    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------

    @Override
    protected void onAttach(AttachEvent e) {
        super.onAttach(e);
        e.getUI().getPage().executeJs(
                "if(!document.getElementById('trends-css')){const s=document.createElement('style');"
                        + "s.id='trends-css';s.textContent=$0;document.head.appendChild(s);}", CSS);
        historized = tags.findAll().stream()
                .filter(t -> Boolean.TRUE.equals(t.getHistorize()))
                .sorted(Comparator.comparing(Tag::getName))
                .toList();
        tagPicker.setItems(historized);
        e.getUI().getPage().executeJs(
                        "return JSON.stringify(Object.keys(JSON.parse(localStorage.getItem($0)||'{}')));", VIEWS_KEY)
                .then(String.class, this::fillViews);

        if (pens.isEmpty()) {
            historized.stream().filter(t -> numeric(t.getDataType())).limit(3).forEach(this::addPenSilent);
        }
        refreshPens();
        reload();
        applyTail();
        if (historized.isEmpty()) {
            Notification.show("Нет тегов с включённой «Историзацией» — включите её в карточке тега",
                    4000, Notification.Position.MIDDLE);
        }
    }

    @Override
    protected void onDetach(DetachEvent e) {
        stopTail();
        super.onDetach(e);
    }

    // ------------------------------------------------------------------

    private static boolean numeric(DataType t) {
        return t != null && t != DataType.STRING && t != DataType.DATETIME;
    }

    private static String fmt(double v, DataType t) {
        if (t == DataType.DATETIME) return TagValueFormatter.format(v, DataType.DATETIME);
        if (t == DataType.BOOLEAN) return v != 0 ? "TRUE" : "FALSE";
        if (t != null && (t == DataType.INT16 || t == DataType.UINT16 || t == DataType.INT32
                || t == DataType.UINT32 || t == DataType.BYTE || t == DataType.SBYTE)) {
            return String.valueOf(Math.round(v));
        }
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? String.valueOf((long) v)
                : String.format(Locale.ROOT, "%.3f", v);
    }

    private static String status(StatusCode sc) {
        if (sc == null) return "Good";
        if (sc.isGood()) return "Good";
        if (sc.isUncertain()) return "Uncertain";
        return "Bad";
    }

    private String placeholder(String msg) {
        return "<svg xmlns='http://www.w3.org/2000/svg' width='" + W + "' height='" + H + "'>"
                + "<defs><linearGradient id='g' x1='0' y1='0' x2='1' y2='1'>"
                + "<stop offset='0' stop-color='#e3f2fd'/><stop offset='1' stop-color='#f3e5f5'/>"
                + "</linearGradient></defs>"
                + "<rect width='100%' height='100%' fill='url(#g)'/>"
                + "<text x='50%' y='50%' font-size='15' font-family='sans-serif' fill='#5c6bc0' "
                + "text-anchor='middle'>" + esc(msg) + "</text></svg>";
    }

    private static String uri(String s) {
        return "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String nz(String s) { return s == null ? "" : s; }
}