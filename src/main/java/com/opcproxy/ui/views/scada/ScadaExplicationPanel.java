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
 * Экспликация объекта: позиция + наименование, как ведомость iFIX.
 *
 * <p>Строка раскрашивается ТЕМ ЖЕ {@link ShapeVisualState}, что и фигура.
 * При сработке правила подсвечиваются ОБА текста — «Позиция» и
 * «Наименование»: цвет + жирность + маркер тревоги, чтобы отклонение
 * читалось и при дальтонизме, и на монохромном снимке.
 *
 * <p>Двусторонняя связь: клик по позиции шлёт id на холст (рамка поиска),
 * выбор фигуры подсвечивает и прокручивает строку. Флаг guard разрывает
 * обратный вызов, иначе выбор зацикливается.
 */
public class ScadaExplicationPanel extends Div {

    /** Строка ведомости. Не record: цвет/мигание меняются на месте. */
    public static final class Row {
        private final String shapeId;
        private final String position;
        private final String name;
        private String color = "#78909c";
        private String nameColor = "var(--lumo-body-text-color)";
        private boolean blink;
        private boolean orphan;
        private boolean fired;
        private String weight = "600";
        private String mark = "";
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
        public String getNameColor() { return nameColor; }
        public boolean isBlink() { return blink; }
        public boolean isOrphan() { return orphan; }
        public boolean isFired() { return fired; }
        public String getWeight() { return weight; }
        public String getMark() { return mark; }
        public String getHint() { return hint; }
    }

    private static final String CSS = """
            vaadin-grid.scada-exp::part(exp-alarm){
              background:rgba(229,57,53,.18);box-shadow:inset 3px 0 0 #e53935}
            vaadin-grid.scada-exp::part(exp-warn){
              background:rgba(253,216,53,.20);box-shadow:inset 3px 0 0 #fdd835}
            vaadin-grid.scada-exp::part(exp-orphan){
              background:repeating-linear-gradient(135deg,
                rgba(120,144,156,.18) 0 6px,rgba(120,144,156,.06) 6px 12px)}
            vaadin-grid.scada-exp::part(exp-picked){
              outline:2px solid var(--lumo-primary-color);outline-offset:-2px}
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
                .set("min-height", "0").set("min-width", "0")
                .set("background", "var(--lumo-base-color)")
                .set("border-left", "1px solid var(--lumo-contrast-10pct)");

        caption.getStyle().set("font", "700 11px var(--lumo-font-family)")
                .set("letter-spacing", ".06em")
                .set("color", "var(--lumo-secondary-text-color)");
        counter.getStyle().set("font-size", "10px")
                .set("color", "var(--lumo-tertiary-text-color)")
                .set("margin-left", "auto");
        Div head = new Div(caption, counter);
        head.getStyle().set("display", "flex").set("align-items", "center")
                .set("gap", "8px").set("padding", "6px 8px").set("flex", "none")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");

        grid.addClassName("scada-exp");
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        grid.setSizeFull();
        grid.getStyle().set("flex", "1 1 auto").set("min-height", "0");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);

        grid.addColumn(LitRenderer.<Row>of(
                                "<span style=\"font:" + "${item.w}" + " 12px var(--lumo-font-family-mono,monospace);"
                                        + "color:${item.c};white-space:nowrap\" title=\"${item.tip}\">"
                                        + "${item.mk}${item.p}</span>")
                        .withProperty("p", Row::getPosition)
                        .withProperty("c", Row::getColor)
                        .withProperty("w", Row::getWeight)
                        .withProperty("mk", Row::getMark)
                        .withProperty("tip", Row::getHint))
                .setHeader("Позиция").setWidth("120px").setFlexGrow(0).setResizable(true);

        grid.addColumn(LitRenderer.<Row>of(
                                "<span style=\"font-weight:${item.w};color:${item.c}\" "
                                        + "title=\"${item.tip}\">${item.n}</span>")
                        .withProperty("n", Row::getName)
                        .withProperty("c", Row::getNameColor)
                        .withProperty("w", Row::getWeight)
                        .withProperty("tip", Row::getHint))
                .setHeader("Наименование").setFlexGrow(1).setResizable(true);

        grid.setPartNameGenerator(this::part);
        grid.setEmptyStateText("Нет позиций: задайте фигурам подпись (позицию) и подсказку (наименование)");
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

    /**
     * Точечное обновление строки тем же состоянием, что и фигуры.
     * Оба текста окрашиваются и утолщаются при сработке правила.
     */
    public void applyState(ShapeVisualState st) {
        Row r = byId.get(st.id());
        if (r == null) {
            return;
        }
        boolean fired = !st.orphan() && (st.fillBlink() || st.strokeBlink()
                || (st.activeSound() != null
                && st.activeSound() != com.opcproxy.scada.model.SoundType.NONE));
        r.orphan = st.orphan();
        r.blink = st.fillBlink() || st.strokeBlink();
        r.fired = fired || r.blink;
        r.color = st.orphan() ? "#90a4ae" : st.fillColor();
        r.nameColor = st.orphan() ? "var(--lumo-tertiary-text-color)"
                : fired ? st.fillColor() : "var(--lumo-body-text-color)";
        r.weight = r.fired ? "800" : "600";
        r.mark = st.orphan() ? "⚠ " : r.fired ? "▲ " : "";
        r.hint = st.orphan()
                ? (st.orphanReason() == null ? "нет данных" : st.orphanReason())
                : (st.liveText() == null ? r.getName() : r.getName() + " · " + st.liveText());
        provider.refreshItem(r);
    }

    /** Подсветка и прокрутка к позиции (со стороны холста). */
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
            // индекс считаем проходом; порядок итерации = порядок строк.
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
        if (r.getShapeId().equals(picked)) {
            return "exp-picked";
        }
        if (r.isOrphan()) {
            return "exp-orphan";
        }
        String c = r.getColor() == null ? "" : r.getColor().toLowerCase();
        if (c.startsWith("#fdd8") || c.startsWith("#ffff") || c.startsWith("#fb8c")) {
            return "exp-warn";
        }
        return r.isFired() ? "exp-alarm" : null;
    }
}