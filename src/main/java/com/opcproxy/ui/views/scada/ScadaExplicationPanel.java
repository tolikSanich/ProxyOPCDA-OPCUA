package com.opcproxy.ui.views.scada;

import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeVisualState;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.renderer.LitRenderer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Экспликация объекта: позиция + название, как в ведомости iFIX.
 *
 * <p>Ключевая идея: строка раскрашивается Тем ЖЕ {@link ShapeVisualState},
 * что и фигура на мнемосхеме. В iFIX экспликация — это те же анимированные
 * текстовые объекты на той же картинке; у нас один evaluator на фигуру и
 * на строку, поэтому рассинхрон невозможен by design.
 *
 * <p>Состав: фигуры с непустым label и «объёмным» типом
 * ({@link ScadaShapeDto#inExplication()}) — дорог и подписей в ведомости нет.
 *
 * <p>Обновление точечное: строка мутируется и refreshItem отправляет только её.
 * Клик по строке выделяет фигуру (двусторонняя связь с холстом).
 */
public class ScadaExplicationPanel extends Div {

    /** Строка ведомости. Не record: цвет/мигание меняются на месте. */
    public static final class Row {
        private final String shapeId;
        private final String position;
        private final String name;
        private String color = "#78909c";
        private boolean blink;
        private boolean orphan;
        private String hint = "";

        Row(String shapeId, String position, String name) {
            this.shapeId = shapeId;
            this.position = position;
            this.name = name;
        }

        public String getShapeId() { return shapeId; }
        public String getPosition() { return position; }
        public String getName() { return name; }
        public String getColor() { return color; }
        public boolean isBlink() { return blink; }
        public boolean isOrphan() { return orphan; }
        public String getHint() { return hint; }
    }

    private static final String CSS = """
            vaadin-grid.scada-exp::part(exp-alarm){
              background:rgba(229,57,53,.16);box-shadow:inset 3px 0 0 #e53935}
            vaadin-grid.scada-exp::part(exp-warn){
              background:rgba(253,216,53,.18);box-shadow:inset 3px 0 0 #fdd835}
            vaadin-grid.scada-exp::part(exp-orphan){
              background:repeating-linear-gradient(135deg,#eceff1 0 6px,#cfd8dc 6px 12px)}
            vaadin-grid.scada-exp::part(exp-picked){
              outline:2px solid #0b6e99;outline-offset:-2px}
            """;

    private final Grid<Row> grid = new Grid<>();
    private final ListDataProvider<Row> provider = new ListDataProvider<>(new ArrayList<>());
    private final Map<String, Row> byId = new LinkedHashMap<>();
    private final Span caption = new Span("Экспликация");
    private final Span counter = new Span();
    private Consumer<String> onPick = id -> { };
    private String picked;
    private boolean guard;

    public ScadaExplicationPanel() {
        getElement().getClassList().add("scada-exp-panel");
        setSizeFull();
        getStyle().set("display", "flex").set("flex-direction", "column")
                .set("min-height", "0").set("background", "#fbfcfe")
                .set("border-left", "1px solid #d6dee8");

        caption.getStyle().set("font", "700 11px var(--lumo-font-family)")
                .set("letter-spacing", ".06em").set("color", "#37474f");
        counter.getStyle().set("font-size", "10px").set("color", "#78909c")
                .set("margin-left", "auto");
        Div head = new Div(caption, counter);
        head.getStyle().set("display", "flex").set("align-items", "center")
                .set("gap", "8px").set("padding", "6px 8px").set("flex", "none")
                .set("border-bottom", "1px solid #e3e9f0");

        grid.addClassName("scada-exp");
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        grid.setSizeFull();
        grid.getStyle().set("flex", "1 1 auto").set("min-height", "0");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);

        // LitRenderer: ноль серверных компонентов на строку при обновлении цвета
        grid.addColumn(LitRenderer.<Row>of(
                                "<span style=\"font:700 12px var(--lumo-font-family-mono,monospace);"
                                        + "color:${item.c}\" title=\"${item.tip}\">${item.p}</span>")
                        .withProperty("p", Row::getPosition)
                        .withProperty("c", Row::getColor)
                        .withProperty("tip", Row::getHint))
                .setHeader("Позиция").setWidth("110px").setFlexGrow(0).setResizable(true);
        grid.addColumn(Row::getName).setHeader("Наименование").setFlexGrow(1).setResizable(true);
        grid.setPartNameGenerator(this::part);
        grid.setEmptyStateText("Нет позиций: задайте фигурам подпись (позицию) и подсказку (название)");
        grid.setDataProvider(provider);
        grid.asSingleSelect().addValueChangeListener(e -> {
            if (guard) {
                return;
            }
            Row r = e.getValue();
            picked = r == null ? null : r.getShapeId();
            if (r != null) {
                onPick.accept(r.getShapeId());
            }
        });

        add(head, grid);
    }

    /** CSS частей строки — один раз на UI (паттерн AuditView). */
    public void installCss(com.vaadin.flow.component.UI ui) {
        ui.getPage().executeJs(
                "if(!document.getElementById('scada-exp-css')){const s=document.createElement('style');"
                        + "s.id='scada-exp-css';s.textContent=$0;document.head.appendChild(s);}", CSS);
    }

    public ScadaExplicationPanel onPick(Consumer<String> c) {
        this.onPick = c == null ? id -> { } : c;
        return this;
    }

    /** Пересборка состава — только при структурной правке экрана. */
    public void setShapes(List<ScadaShapeDto> shapes) {
        byId.clear();
        List<Row> rows = new ArrayList<>();
        for (ScadaShapeDto s : shapes) {
            if (!s.inExplication()) {
                continue;
            }
            String name = s.tooltip() == null || s.tooltip().isBlank() ? "—" : s.tooltip();
            Row r = new Row(s.id(), s.label(), name);
            byId.put(s.id(), r);
            rows.add(r);
        }
        rows.sort((a, b) -> a.getPosition().compareToIgnoreCase(b.getPosition()));
        provider.getItems().clear();
        provider.getItems().addAll(rows);
        provider.refreshAll();
        counter.setText(rows.size() + " поз.");
        pick(picked);
    }

    /** Точечное обновление строки тем же состоянием, что и фигуры. */
    public void applyState(ShapeVisualState st) {
        Row r = byId.get(st.id());
        if (r == null) {
            return;
        }
        r.color = st.orphan() ? "#78909c" : st.fillColor();
        r.blink = st.fillBlink() || st.strokeBlink();
        r.orphan = st.orphan();
        r.hint = st.orphan() ? (st.orphanReason() == null ? "нет данных" : st.orphanReason())
                : (st.liveText() == null ? r.getName() : r.getName() + " · " + st.liveText());
        provider.refreshItem(r);
    }

    /** Подсветка выбранной фигуры (со стороны холста). */
    /** Подсветка выбранной фигуры (со стороны холста). */
    public void pick(String shapeId) {
        picked = shapeId;
        Row r = shapeId == null ? null : byId.get(shapeId);
        guard = true;
        try {
            if (r == null) {
                grid.deselectAll();
                return;
            }
            grid.select(r);
            // ListDataProvider.getItems() отдаёт Collection, а не List —
            // indexOf недоступен. Порядок итерации совпадает с порядком строк
            // (backing-коллекция — ArrayList), поэтому индекс считаем проходом.
            // Сравнение по идентичности: Row не переопределяет equals,
            // а из byId приходит тот же экземпляр, что лежит в провайдере.
            int index = 0;
            for (Row row : provider.getItems()) {
                if (row == r) {
                    grid.scrollToIndex(index);
                    break;
                }
                index++;
            }
        } finally {
            guard = false;
        }
    }

    private String part(Row r) {
        if (r.isOrphan()) {
            return "exp-orphan";
        }
        if (r.getShapeId().equals(picked)) {
            return "exp-picked";
        }
        if (!r.isBlink() && "#78909c".equals(r.getColor())) {
            return null;
        }
        // Мигание/насыщенный цвет = отклонение; жёлтый = предупреждение
        if (r.getColor() != null && r.getColor().toLowerCase().startsWith("#fdd8")) {
            return "exp-warn";
        }
        return r.isBlink() ? "exp-alarm" : null;
    }
}