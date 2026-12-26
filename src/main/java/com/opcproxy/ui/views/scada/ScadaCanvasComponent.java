package com.opcproxy.ui.views.scada;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.scada.model.ScadaScreenDto;
import com.opcproxy.scada.model.ShapeVisualState;
import com.opcproxy.scada.model.SoundType;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentEvent;
import com.vaadin.flow.component.DomEvent;
import com.vaadin.flow.component.EventData;
import com.vaadin.flow.component.Tag;
import com.vaadin.flow.shared.Registration;
import lombok.extern.slf4j.Slf4j;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Vaadin-обёртка над scada-canvas. Скрипт читается С CLASSPATH
 * (META-INF/resources/ScadaCanvas.js) и исполняется через executeJs.
 *
 * <p>Снимок/дельта кэшируются и переотправляются в onAttach; сторожевой
 * таймер показывает причину, если элемент не определился.
 *
 * <p>Event data читается как Object → toString → parse (Vaadin 25 = JsonNode).
 */
@Slf4j
@Tag("scada-canvas")
public class ScadaCanvasComponent extends Component {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ELEMENT = "scada-canvas";
    private static final String RESOURCE = "/META-INF/resources/ScadaCanvas.js";

    private static volatile String scriptSource;
    private static volatile boolean scriptMissingLogged;

    private String lastScreenJson;
    private String lastDeltaJson;
    private boolean editorMode;
    private boolean muted;
    private boolean canPaste;
    private String theme = "dark";
    private String selectedId;
    private String highlightedId;

    public record Move(String id, double x, double y, double width, double height) {}

    /** Действие ПКМ-меню фигуры: move|resize|locked|duplicate|cut|properties|trend|history. */
    public record ShapeAction(String id, String action) {}

    public record BgMove(double dx, double dy) {}

    public ScadaCanvasComponent() {
        getStyle().set("display", "block").set("width", "100%").set("height", "100%");
    }

    @Override
    protected void onAttach(AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        String src = script();
        if (src == null) {
            getElement().setProperty("innerHTML",
                    "<div style=\"padding:20px;color:#ef9a9a;font:13px sans-serif\">"
                            + "ScadaCanvas.js не найден в classpath. Ожидается файл "
                            + "src/main/resources/META-INF/resources/ScadaCanvas.js. "
                            + "Пересоберите проект (mvn clean package).</div>");
            return;
        }
        getElement().executeJs("if(!customElements.get('" + ELEMENT + "')){" + src + "}");
        getElement().executeJs(
                "setTimeout(()=>{if(!customElements.get('" + ELEMENT + "')){"
                        + "this.innerHTML='<div style=\"padding:20px;color:#ef9a9a;"
                        + "font:13px sans-serif\">ScadaCanvas.js не инициализирован. "
                        + "Откройте консоль браузера (F12) — там причина.</div>';"
                        + "console.error('scada-canvas не определён');}},4000);");
        if (lastScreenJson != null) {
            call("this.setScreen(JSON.parse($0))", lastScreenJson);
        }
        call("this.setTheme($0)", theme);
        call("this.setEditorMode($0)", editorMode);
        call("this.setMuted($0)", muted);
        call("this.setCanPaste($0)", canPaste);
        if (selectedId != null) {
            call("this.select($0)", selectedId);
        }
        if (highlightedId != null) {
            call("this.highlight($0)", highlightedId);
        }
        if (lastDeltaJson != null) {
            call("this.applyDelta($0)", lastDeltaJson);
        }
    }

    private static String script() {
        String s = scriptSource;
        if (s != null) {
            return s;
        }
        synchronized (ScadaCanvasComponent.class) {
            if (scriptSource != null) {
                return scriptSource;
            }
            try (InputStream in = ScadaCanvasComponent.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    if (!scriptMissingLogged) {
                        scriptMissingLogged = true;
                        log.error("SCADA: ресурс {} не найден в classpath", RESOURCE);
                    }
                    return null;
                }
                scriptSource = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                log.info("SCADA: движок scada-canvas загружен с classpath ({} байт)",
                        scriptSource.length());
                return scriptSource;
            } catch (Exception e) {
                log.error("SCADA: чтение {} не удалось: {}", RESOURCE, e.toString());
                return null;
            }
        }
    }

    // ------------------------------------------------------------------
    // API
    // ------------------------------------------------------------------

    public void setScreen(ScadaScreenDto dto, String backgroundDataUri) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", dto.id());
        m.put("code", dto.code());
        m.put("title", dto.title());
        m.put("width", dto.width());
        m.put("height", dto.height());
        m.put("backgroundColor", dto.backgroundColor());
        m.put("backgroundImageUri", backgroundDataUri);
        m.put("backgroundX", dto.backgroundX());
        m.put("backgroundY", dto.backgroundY());
        m.put("backgroundScale", dto.backgroundScale());
        m.put("backgroundLocked", dto.backgroundLocked());
        m.put("version", dto.version());
        m.put("shapes", dto.shapes());
        lastScreenJson = write(m);
        lastDeltaJson = null;
        call("this.setScreen(JSON.parse($0))", lastScreenJson);
    }

    public void applyDelta(long rev, List<ShapeVisualState> states, SoundType sound) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("rev", rev);
        p.put("states", states);
        p.put("sound", sound == null ? SoundType.NONE.name() : sound.name());
        lastDeltaJson = write(p);
        call("this.applyDelta($0)", lastDeltaJson);
    }

    public void setEditorMode(boolean on) {
        editorMode = on;
        call("this.setEditorMode($0)", on);
    }

    public void setMuted(boolean m) {
        muted = m;
        call("this.setMuted($0)", m);
    }

    public void setCanPaste(boolean v) {
        canPaste = v;
        call("this.setCanPaste($0)", v);
    }

    /** Тема хрома холста и меню: light | dark. Цвета тревог не меняются. */
    public void setTheme(String t) {
        theme = "light".equalsIgnoreCase(t) ? "light" : "dark";
        call("this.setTheme($0)", theme);
    }

    public void select(String shapeId) {
        selectedId = shapeId == null || shapeId.isBlank() ? null : shapeId;
        call("this.select($0)", selectedId == null ? "" : selectedId);
    }

    /** Рамка быстрого поиска позиции (двусторонняя связь с экспликацией). */
    public void highlight(String shapeId) {
        highlightedId = shapeId == null || shapeId.isBlank() ? null : shapeId;
        call("this.highlight($0)", highlightedId == null ? "" : highlightedId);
    }

    /** Подтверждение режима правки фигуры без полной перерисовки холста. */
    public void setShapeMode(String shapeId, String mode) {
        if (shapeId == null || shapeId.isBlank()) {
            return;
        }
        call("this.setShapeMode($0,$1)", shapeId, mode);
    }

    /** Подтверждение режима подложки без сброса zoom/pan. */
    public void setBgMode(String mode) {
        call("this.setBgMode($0)", mode);
    }

    public String selectedId() {
        return selectedId;
    }

    public void unlockAudio() {
        call("this.unlockAudio()");
    }

    /** Прослушивание звука из инспектора правила (1.6 с, независимо от mute). */
    public void previewSound(SoundType type) {
        call("this.previewSound($0)", type == null ? SoundType.NONE.name() : type.name());
    }

    public void fit() {
        call("this.fit()");
    }

    public Registration onSelected(Consumer<String> c) {
        return addListener(SelectedEvent.class, e -> c.accept(e.id));
    }

    public Registration onMoved(Consumer<Move> c) {
        return addListener(MovedEvent.class, e -> c.accept(new Move(e.id, e.x, e.y, e.w, e.h)));
    }

    public Registration onNavigate(Consumer<String> c) {
        return addListener(NavigateEvent.class, e -> c.accept(e.code));
    }

    public Registration onClick(Consumer<String> c) {
        return addListener(ClickEvent.class, e -> c.accept(e.id));
    }

    public Registration onShapeAction(Consumer<ShapeAction> c) {
        return addListener(ShapeActionEvent.class, e -> c.accept(new ShapeAction(e.id, e.action)));
    }

    public Registration onBgAction(Consumer<String> c) {
        return addListener(BgActionEvent.class, e -> c.accept(e.action));
    }

    public Registration onBgMoved(Consumer<BgMove> c) {
        return addListener(BgMovedEvent.class, e -> c.accept(new BgMove(e.dx, e.dy)));
    }

    public Registration onBgResized(Consumer<Double> c) {
        return addListener(BgResizedEvent.class, e -> c.accept(e.scale));
    }

    private void call(String body, Object... args) {
        getElement().executeJs(
                "customElements.whenDefined('" + ELEMENT + "').then(()=>{ " + body + " });", args);
    }

    private static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("SCADA: не сериализуется payload", e);
        }
    }

    private static String str(Object node) {
        return node == null ? "" : node.toString().replace("\"", "").trim();
    }

    private static double num(Object node) {
        try {
            return Double.parseDouble(str(node).replace(',', '.'));
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    // ------------------------------------------------------------------
    // События клиента
    // ------------------------------------------------------------------

    @DomEvent("shape-selected")
    public static class SelectedEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final String id;

        public SelectedEvent(ScadaCanvasComponent source, boolean fromClient,
                             @EventData("event.detail.id") Object id) {
            super(source, fromClient);
            this.id = str(id);
        }
    }

    @DomEvent("shape-click")
    public static class ClickEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final String id;

        public ClickEvent(ScadaCanvasComponent source, boolean fromClient,
                          @EventData("event.detail.id") Object id) {
            super(source, fromClient);
            this.id = str(id);
        }
    }

    @DomEvent("shape-moved")
    public static class MovedEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final String id;
        private final double x, y, w, h;

        public MovedEvent(ScadaCanvasComponent source, boolean fromClient,
                          @EventData("event.detail.id") Object id,
                          @EventData("event.detail.x") Object x,
                          @EventData("event.detail.y") Object y,
                          @EventData("event.detail.width") Object w,
                          @EventData("event.detail.height") Object h) {
            super(source, fromClient);
            this.id = str(id);
            this.x = num(x);
            this.y = num(y);
            this.w = num(w);
            this.h = num(h);
        }
    }

    @DomEvent("screen-navigate")
    public static class NavigateEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final String code;

        public NavigateEvent(ScadaCanvasComponent source, boolean fromClient,
                             @EventData("event.detail.code") Object code) {
            super(source, fromClient);
            this.code = str(code);
        }
    }

    @DomEvent("shape-action")
    public static class ShapeActionEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final String id;
        private final String action;

        public ShapeActionEvent(ScadaCanvasComponent source, boolean fromClient,
                                @EventData("event.detail.id") Object id,
                                @EventData("event.detail.action") Object action) {
            super(source, fromClient);
            this.id = str(id);
            this.action = str(action);
        }
    }

    @DomEvent("bg-action")
    public static class BgActionEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final String action;

        public BgActionEvent(ScadaCanvasComponent source, boolean fromClient,
                             @EventData("event.detail.action") Object action) {
            super(source, fromClient);
            this.action = str(action);
        }
    }

    @DomEvent("bg-moved")
    public static class BgMovedEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final double dx, dy;

        public BgMovedEvent(ScadaCanvasComponent source, boolean fromClient,
                            @EventData("event.detail.dx") Object dx,
                            @EventData("event.detail.dy") Object dy) {
            super(source, fromClient);
            this.dx = num(dx);
            this.dy = num(dy);
        }
    }

    @DomEvent("bg-resized")
    public static class BgResizedEvent extends ComponentEvent<ScadaCanvasComponent> {
        private final double scale;

        public BgResizedEvent(ScadaCanvasComponent source, boolean fromClient,
                              @EventData("event.detail.scale") Object scale) {
            super(source, fromClient);
            this.scale = num(scale);
        }
    }
}