package com.opcproxy.ui.views.scada;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.alarm.AlarmEventService;
import com.opcproxy.alarm.AlarmProperties;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.scada.model.RuleConditionType;
import com.opcproxy.scada.model.ScadaScreen;
import com.opcproxy.scada.model.ScadaScreenDto;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeBindingRuleDto;
import com.opcproxy.scada.model.ShapeType;
import com.opcproxy.scada.model.ShapeVisualState;
import com.opcproxy.scada.model.SoundType;
import com.opcproxy.scada.service.ScadaBackgroundStorage;
import com.opcproxy.scada.service.ScadaCategoryResolver;
import com.opcproxy.scada.service.ScadaDiagnostics;
import com.opcproxy.scada.service.ScadaScreenBroadcaster;
import com.opcproxy.scada.service.ScadaScreenService;
import com.opcproxy.scada.service.ScadaStateEvaluator;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.components.ClientDownload;
import com.opcproxy.ui.components.NativeColorField;
import com.opcproxy.ui.components.TrendDialog;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.live.LiveUpdatePump;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.opcproxy.ui.security.UiRoles;
import com.opcproxy.ui.views.AlarmJournalView;
import com.opcproxy.ui.views.HistoryChartDialog;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.streams.UploadHandler;
import com.vaadin.flow.spring.security.AuthenticationContext;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Экран мнемосхем — компоновка как в iFIX:
 * <pre>
 * NavBar (переходы + часы)
 * Тулбар конструктора / звук / обмен
 * SplitLayout ↑↓ : журнал тревог (resizable) │ мнемосхема │ экспликация
 * </pre>
 *
 * <p>Журнал — штатный {@link AlarmJournalView} во встроенном режиме: те же
 * фильтры, иерархия, квитирование по выделению и live-хвост. Высоту области
 * меняет сплиттер; кнопка «Свернуть» отдаёт всё место схеме, при свёрнутом
 * журнале включается компактная полоса {@link ScadaAlarmBanner}.
 *
 * <p>Нагрузка не растёт с числом фигур: насос {@link LiveUpdatePump},
 * индекс tagId→shapeIds, дельта только по изменившимся тегам, мигание — CSS.
 * Звук агрегируется сервером по ВСЕМ фигурам экрана.
 *
 * <p>RBAC: {@link UiRoles#canEdit()} проверяется В ОБРАБОТЧИКАХ событий canvas —
 * холст видим всегда, скрытие кнопок не защищает (G2).
 */
@Slf4j
@PageTitle("Мнемосхемы")
@Route(value = "scada", layout = MainLayout.class)
@PermitAll
public class ScadaView extends VerticalLayout {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CATEGORY_PERIOD_MS = 1000;
    private static final long BANNER_PERIOD_MS = 2000;
    private static final long CLOCK_PERIOD_MS = 1000;
    private static final int UNDO_LIMIT = 50;
    private static final String CLIP_KEY = "scada.clipboard";
    private static final String THEME_KEY = "scada.theme";
    private static final double JOURNAL_OPEN = 32;
    private static final double JOURNAL_CLOSED = 5;

    private final transient ScadaScreenService screens;
    private final transient ScadaScreenBroadcaster broadcaster;
    private final transient ScadaCategoryResolver categories;
    private final transient ScadaDiagnostics diagnostics;
    private final transient TagRegistry registry;
    private final transient TagRepository tags;
    private final transient AlarmEventService alarms;
    private final transient com.opcproxy.ui.services.HierarchyService hierarchy;
    private final transient ScadaBackgroundStorage backgrounds;
    private final transient HistoryQueryService history;

    private final TagLiveStateStore live;
    private final ScadaCanvasComponent canvas = new ScadaCanvasComponent();
    private final ScadaLegendPanel legend = new ScadaLegendPanel();
    private final ScadaExplicationPanel explication = new ScadaExplicationPanel();
    private final ScadaScreenNavBar navBar = new ScadaScreenNavBar();
    private final ScadaAlarmBanner banner;
    private final AlarmJournalView journal;
    private final SplitLayout mainSplit = new SplitLayout();
    private final Div journalBox = new Div();

    private final Span crumbs = new Span();
    private final Span state = new Span();
    private final Button editToggle = new Button("Конструктор", VaadinIcon.EDIT.create());
    private final Button themeBtn = new Button(VaadinIcon.MOON.create());
    private final Button undoBtn = new Button(VaadinIcon.ARROW_BACKWARD.create());
    private final Button redoBtn = new Button(VaadinIcon.ARROW_FORWARD.create());
    private final Button soundBtn = new Button("Разрешить звук", VaadinIcon.VOLUME_OFF.create());
    private final Button muteBtn = new Button(VaadinIcon.VOLUME.create());
    private final Button journalToggle = new Button("Свернуть журнал", VaadinIcon.CHEVRON_UP.create());
    private final Div editorTools = new Div();

    private final boolean canEdit = UiRoles.canEdit();
    private final String actor = resolveActor();

    private ScadaScreenDto screen;
    private List<ScadaShapeDto> shapes = new ArrayList<>();
    private final Map<String, ShapeVisualState> lastStates = new LinkedHashMap<>();
    private final Map<Long, Set<String>> tagIndex = new HashMap<>();
    private final Set<String> categoryShapes = new LinkedHashSet<>();
    private List<Tag> boundTags = List.of();
    private Set<Long> existingTagIds = Set.of();
    private Set<String> activeCategories = Set.of();
    private String lastCategorySignature = "";

    private List<Tag> catalog;
    private List<HierarchyNodeDto> nodeList = List.of();

    private final Deque<String> undo = new ArrayDeque<>();
    private final Deque<String> redo = new ArrayDeque<>();
    private final List<String> historyCodes = new ArrayList<>();

    private LiveUpdatePump pump;
    private Runnable unsubscribe;
    private volatile boolean screenDirty;
    private volatile boolean forceEval = true;
    private long lastCategoryAt;
    private long lastBannerAt;
    private long lastClockAt;
    private boolean audioUnlocked;
    private boolean muted;
    private boolean editorOn;
    private boolean journalOpen = true;
    private boolean lightTheme;

    public ScadaView(ScadaScreenService screens,
                     ScadaScreenBroadcaster broadcaster,
                     ScadaCategoryResolver categories,
                     ScadaDiagnostics diagnostics,
                     TagRegistry registry,
                     TagRepository tags,
                     AlarmEventService alarms,
                     com.opcproxy.ui.services.HierarchyService hierarchy,
                     ScadaBackgroundStorage backgrounds,
                     HistoryQueryService history,
                     AlarmProperties alarmProps,
                     AuthenticationContext auth) {
        this.screens = screens;
        this.broadcaster = broadcaster;
        this.categories = categories;
        this.diagnostics = diagnostics;
        this.registry = registry;
        this.tags = tags;
        this.alarms = alarms;
        this.hierarchy = hierarchy;
        this.backgrounds = backgrounds;
        this.history = history;
        this.live = new TagLiveStateStore(registry);
        this.banner = new ScadaAlarmBanner(alarms, actor, canEdit);
        this.journal = new AlarmJournalView(hierarchy, alarms, tags, alarmProps, auth);
        this.journal.setEmbeddedMode(true);

        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("overflow", "hidden");

        navBar.onOpen(code -> {
            historyCodes.clear();
            loadScreen(code);
        });
        add(navBar);
        add(buildToolbar());
        add(buildCrumbRow());
        banner.setVisible(false);
        add(banner);
        Component body = buildBody();
        add(body);
        expand(body);

        applyTheme(readTheme());
        reloadScreenList();
    }

    // ------------------------------------------------------------------
    // Разметка
    // ------------------------------------------------------------------

    private Component buildToolbar() {
        editToggle.setVisible(canEdit);
        editToggle.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        editToggle.addClickListener(e -> toggleEditor());

        themeBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        themeBtn.setTooltipText("Светлая / тёмная тема (цвета тревог не меняются)");
        themeBtn.addClickListener(e -> applyTheme(!lightTheme));

        Button home = iconBtn(VaadinIcon.HOME, "Домашний экран", this::goHome);
        Button back = iconBtn(VaadinIcon.ARROW_LEFT, "Назад по переходам", this::goBack);
        Button fit = iconBtn(VaadinIcon.EXPAND_FULL, "Вписать в окно", canvas::fit);
        Button legendBtn = iconBtn(VaadinIcon.LIST, "Легенда",
                () -> legend.setVisible(!legend.isVisible()));
        Button manage = iconBtn(VaadinIcon.FOLDER_OPEN, "Мнемосхемы: список, создание, удаление",
                this::openManager);
        manage.setVisible(canEdit);
        Button fullJournal = new Button("Полный журнал", VaadinIcon.BELL.create(),
                e -> getUI().ifPresent(ui -> ui.navigate(AlarmJournalView.class)));
        fullJournal.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        fullJournal.setTooltipText("Открыть журнал алармов на весь экран");
        journalToggle.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        journalToggle.addClickListener(e -> toggleJournal());

        undoBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        undoBtn.setTooltipText("Отменить");
        undoBtn.addClickListener(e -> undo());
        redoBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        redoBtn.setTooltipText("Повторить");
        redoBtn.addClickListener(e -> redo());

        editorTools.add(undoBtn, redoBtn,
                shapeBtn("Прямоугольник", ShapeType.RECT),
                shapeBtn("Круг", ShapeType.CIRCLE),
                shapeBtn("Текст", ShapeType.TEXT),
                shapeBtn("Контейнер", ShapeType.GROUP_BOX),
                iconBtn(VaadinIcon.COPY, "Дублировать (copy_)", this::duplicateSelected),
                iconBtn(VaadinIcon.CUTLERY, "Вырезать", this::cutSelected),
                iconBtn(VaadinIcon.PASTE, "Вставить", this::pasteClipboard),
                iconBtn(VaadinIcon.ARROW_UP, "На передний план", () -> zShift(1)),
                iconBtn(VaadinIcon.ARROW_DOWN, "На задний план", () -> zShift(-1)),
                iconBtn(VaadinIcon.TRASH, "Удалить фигуру", this::deleteSelected),
                iconBtn(VaadinIcon.CHECK, "Сохранить экран", this::saveScreen));
        editorTools.getStyle().set("display", "none").set("gap", "4px");

        soundBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_CONTRAST);
        soundBtn.setTooltipText("Браузер блокирует звук до жеста пользователя");
        soundBtn.addClickListener(e -> unlockSound());
        muteBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        muteBtn.setTooltipText("Заглушить звук (сессия); квитирование — в журнале");
        muteBtn.addClickListener(e -> toggleMute());
        muteBtn.setEnabled(false);

        Button export = new Button("JSON", VaadinIcon.DOWNLOAD.create(), e -> exportJson());
        export.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        Upload upload = new Upload();
        upload.setAcceptedFileExtensions(".json");
        upload.setMaxFileSize(2 * 1024 * 1024);
        upload.setDropAllowed(false);
        Button imp = new Button("Импорт", VaadinIcon.UPLOAD.create());
        imp.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        upload.setUploadButton(imp);
        upload.setVisible(canEdit);
        upload.setUploadHandler((UploadHandler) ctx -> {
            try {
                byte[] bytes = ctx.getInputStream().readAllBytes();
                getUI().ifPresent(ui -> ui.access(() -> importJson(bytes)));
            } catch (Exception ex) {
                getUI().ifPresent(ui -> ui.access(() ->
                        Notification.show("Ошибка чтения: " + ex.getMessage(),
                                4000, Notification.Position.MIDDLE)));
            }
        });

        Span spacer = new Span();
        spacer.getStyle().set("flex", "1 1 auto");
        state.getStyle().set("font-size", "11px").set("white-space", "nowrap")
                .set("color", "var(--lumo-secondary-text-color)");

        HorizontalLayout bar = new HorizontalLayout(editToggle, editorTools, themeBtn,
                home, back, fit, legendBtn, manage, journalToggle, fullJournal,
                soundBtn, muteBtn, export, upload, spacer, state);
        bar.setWidthFull();
        bar.setPadding(false);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.getStyle().set("gap", "6px").set("padding", "5px 10px").set("flex", "none")
                .set("flex-wrap", "wrap")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        return bar;
    }

    private Component buildCrumbRow() {
        crumbs.getStyle().set("font-size", "11px").set("padding", "3px 10px")
                .set("display", "block").set("color", "var(--lumo-secondary-text-color)");
        Div d = new Div(crumbs);
        d.setWidthFull();
        d.getStyle().set("flex", "none")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        return d;
    }

    /** Журнал (высота меняется сплиттером) над схемой; справа экспликация. */
    private Component buildBody() {
        canvas.onSelected(id -> {
            explication.pick(id);
            if (canEdit && editorOn) {
                openInspector(id);
            }
        });
        canvas.onMoved(m -> {
            if (canEdit && editorOn) {
                applyMove(m);
            }
        });
        canvas.onNavigate(code -> {
            if (screen != null) {
                historyCodes.add(screen.code());
            }
            loadScreen(code);
        });
        canvas.onClick(id -> {
            explication.pick(id);
            if (!editorOn) {
                openTrendByShape(id);
            }
        });
        canvas.onShapeAction(this::onShapeAction);
        canvas.onBgAction(this::onBgAction);
        canvas.onBgMoved(m -> {
            if (!canEdit || !editorOn || screen == null) {
                return;
            }
            if (Double.isNaN(m.dx()) || Double.isNaN(m.dy())) {
                return;
            }
            pushUndo();
            screen = screen.shifted(m.dx(), m.dy());
            shapes = new ArrayList<>(screen.shapes());
            afterStructureChange();
            Notification.show("Подложка и фигуры смещены — не забудьте сохранить",
                    2500, Notification.Position.BOTTOM_END);
        });

        explication.onPick(id -> canvas.select(id));
        legend.rebuild(categories.knownCategories(), activeCategories);

        Div canvasHolder = new Div(canvas, legend);
        canvasHolder.setSizeFull();
        canvasHolder.getStyle().set("position", "relative").set("min-height", "0");

        SplitLayout lower = new SplitLayout(canvasHolder, explication);
        lower.setSizeFull();
        lower.setSplitterPosition(74);

        journalBox.setSizeFull();
        journalBox.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("min-height", "0").set("overflow", "hidden");
        journalBox.add(journal);
        journal.getStyle().set("flex", "1 1 auto").set("min-height", "0");

        mainSplit.setOrientation(SplitLayout.Orientation.VERTICAL);
        mainSplit.addToPrimary(journalBox);
        mainSplit.addToSecondary(lower);
        mainSplit.setSplitterPosition(JOURNAL_OPEN);
        mainSplit.setSizeFull();
        mainSplit.getStyle().set("min-height", "0").set("flex", "1 1 auto");
        return mainSplit;
    }

    private Button iconBtn(VaadinIcon icon, String tip, Runnable action) {
        Button b = new Button(icon.create(), e -> action.run());
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        b.setTooltipText(tip);
        return b;
    }

    private Button shapeBtn(String text, ShapeType type) {
        Button b = new Button(text, e -> addShape(type));
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY_INLINE);
        b.getElement().getStyle().set("font-size", "11px");
        return b;
    }

    // ------------------------------------------------------------------
    // ПКМ-меню: обработчики (RBAC проверяется здесь, холст видим всегда)
    // ------------------------------------------------------------------

    private void onShapeAction(ScadaCanvasComponent.ShapeAction a) {
        Optional<ScadaShapeDto> opt = shapeById(a.id());
        if (opt.isEmpty()) {
            return;
        }
        ScadaShapeDto s = opt.get();
        switch (a.action()) {
            case "trend" -> openTrendByShape(a.id());
            case "history" -> openHistoryByShape(a.id());
            case "properties" -> {
                if (canEdit && editorOn) {
                    openInspector(a.id());
                }
            }
            case "edit", "lock" -> {
                if (!canEdit || !editorOn) {
                    return;
                }
                pushUndo();
                replaceShape(s.withLocked("lock".equals(a.action())));
                afterStructureChange();
                canvas.select(a.id());
                Notification.show("lock".equals(a.action())
                                ? "Фигура зафиксирована" : "Фигура разблокирована — тяните за центр или границы",
                        2000, Notification.Position.BOTTOM_END);
            }
            case "duplicate" -> {
                if (canEdit && editorOn) {
                    duplicateSelected();
                }
            }
            case "cut" -> {
                if (canEdit && editorOn) {
                    cutSelected();
                }
            }
            default -> log.debug("SCADA: неизвестное действие фигуры {}", a.action());
        }
    }

    private void onBgAction(String action) {
        if (!canEdit || !editorOn || screen == null) {
            return;
        }
        switch (action) {
            case "set" -> uploadBackground();
            case "delete" -> deleteBackground();
            case "color" -> pickBackgroundColor();
            case "move", "lock" -> {
                pushUndo();
                screen = screen.withBackgroundLocked("lock".equals(action));
                pushScreen();
                Notification.show("lock".equals(action)
                                ? "Подложка зафиксирована"
                                : "Подложка свободна: тяните фон — фигуры поедут вместе с ним",
                        2500, Notification.Position.BOTTOM_END);
            }
            case "paste" -> pasteClipboard();
            default -> log.debug("SCADA: неизвестное действие подложки {}", action);
        }
    }

    // ------------------------------------------------------------------
    // Загрузка экрана
    // ------------------------------------------------------------------

    private void reloadScreenList() {
        List<ScadaScreen> all = screens.all();
        if (screen != null) {
            navBar.setScreens(all, screen.code());
        } else if (!all.isEmpty()) {
            navBar.setScreens(all, all.get(0).getCode());
            loadScreen(all.get(0).getCode());
        } else {
            navBar.setScreens(all, null);
        }
    }

    private void loadScreen(String code) {
        screens.byCode(code).ifPresentOrElse(dto -> {
            screen = dto;
            shapes = new ArrayList<>(dto.shapes());
            undo.clear();
            redo.clear();
            lastStates.clear();
            existingTagIds = new HashSet<>(tags.findAllIds());
            rebuildIndex();
            explication.setShapes(shapes);
            pushScreen();
            forceEval = true;
            navBar.setActive(code);
            updateCrumbs();
            updateUndoButtons();
            if (pump != null) {
                pump.drainNow();
            }
        }, () -> Notification.show("Экран не найден: " + code, 3000, Notification.Position.MIDDLE));
    }

    private void rebuildIndex() {
        tagIndex.clear();
        categoryShapes.clear();
        Set<Long> bound = new LinkedHashSet<>();
        for (ScadaShapeDto s : shapes) {
            Long primary = s.effectivePrimaryTagId();
            if (primary != null) {
                bound.add(primary);
                tagIndex.computeIfAbsent(primary, k -> new LinkedHashSet<>()).add(s.id());
            }
            for (ShapeBindingRuleDto r : s.rules()) {
                if (r.condition() == RuleConditionType.CATEGORY_ACTIVE) {
                    categoryShapes.add(s.id());
                    continue;
                }
                if (r.tagId() != null) {
                    bound.add(r.tagId());
                    tagIndex.computeIfAbsent(r.tagId(), k -> new LinkedHashSet<>()).add(s.id());
                }
                if (r.hierarchyNodeId() != null) {
                    Set<Long> sub = categories.subtreeTags(r.hierarchyNodeId());
                    bound.addAll(sub);
                    for (Long id : sub) {
                        tagIndex.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(s.id());
                    }
                }
            }
        }
        List<Tag> list = new ArrayList<>(bound.size());
        for (Long id : bound) {
            tags.findById(id).ifPresent(list::add);
        }
        live.forget(boundTags.stream().map(Tag::getId).toList());
        boundTags = list;
    }

    private void pushScreen() {
        if (screen == null) {
            return;
        }
        String bg = screen.backgroundImage() == null ? null
                : backgrounds.dataUri(screen.backgroundImage()).orElse(null);
        canvas.setScreen(screen.withShapes(shapes), bg);
        canvas.setEditorMode(editorOn && canEdit);
        canvas.setCanPaste(clipboard() != null);
        state.setText(screen.code() + " · фигур " + shapes.size()
                + " · тегов " + boundTags.size() + " · v" + screen.version());
    }

    private void updateCrumbs() {
        List<String> path = new ArrayList<>(historyCodes);
        if (screen != null) {
            path.add(screen.code());
        }
        crumbs.setText(path.isEmpty() ? "—" : String.join("  ›  ", path));
    }

    private void goHome() {
        historyCodes.clear();
        List<ScadaScreen> all = screens.all();
        if (!all.isEmpty()) {
            loadScreen(all.get(0).getCode());
        }
    }

    private void goBack() {
        if (historyCodes.isEmpty()) {
            return;
        }
        loadScreen(historyCodes.remove(historyCodes.size() - 1));
    }

    private void toggleJournal() {
        journalOpen = !journalOpen;
        mainSplit.setSplitterPosition(journalOpen ? JOURNAL_OPEN : JOURNAL_CLOSED);
        journalBox.setVisible(journalOpen);
        banner.setVisible(!journalOpen);
        journalToggle.setText(journalOpen ? "Свернуть журнал" : "Развернуть журнал");
        journalToggle.setIcon(journalOpen ? VaadinIcon.CHEVRON_UP.create()
                : VaadinIcon.CHEVRON_DOWN.create());
        if (!journalOpen) {
            banner.refresh();
        }
    }

    // ------------------------------------------------------------------
    // Насос
    // ------------------------------------------------------------------

    private void drain() {
        long now = System.currentTimeMillis();
        if (now - lastClockAt >= CLOCK_PERIOD_MS) {
            lastClockAt = now;
            navBar.tick();
        }
        if (screen == null) {
            return;
        }
        if (screenDirty) {
            screenDirty = false;
            loadScreen(screen.code());
            return;
        }
        long t0 = System.nanoTime();
        Set<Long> changed = live.refresh(boundTags);

        Set<String> affected = new LinkedHashSet<>();
        if (forceEval) {
            forceEval = false;
            shapes.forEach(s -> affected.add(s.id()));
        } else {
            for (Long id : changed) {
                Set<String> ids = tagIndex.get(id);
                if (ids != null) {
                    affected.addAll(ids);
                }
            }
        }

        if (now - lastCategoryAt >= CATEGORY_PERIOD_MS) {
            lastCategoryAt = now;
            Set<String> active = categories.activeCategories();
            String sig = String.join(",", active);
            if (!sig.equals(lastCategorySignature)) {
                lastCategorySignature = sig;
                activeCategories = active;
                affected.addAll(categoryShapes);
                legend.rebuild(categories.knownCategories(), activeCategories);
            }
        }
        if (now - lastBannerAt >= BANNER_PERIOD_MS) {
            lastBannerAt = now;
            if (!journalOpen) {
                banner.refresh();
            }
        }
        if (affected.isEmpty()) {
            return;
        }

        List<ShapeVisualState> delta = new ArrayList<>(affected.size());
        for (ScadaShapeDto s : shapes) {
            if (!affected.contains(s.id())) {
                continue;
            }
            ShapeVisualState st = ScadaStateEvaluator.evaluate(s, access, activeCategories);
            lastStates.put(s.id(), st);
            delta.add(st);
            explication.applyState(st);
        }
        SoundType sound = ScadaStateEvaluator.aggregateSound(lastStates.values());
        String payload = delta.toString();
        canvas.applyDelta(screen.version(), delta, sound);
        diagnostics.recordEval(delta.size(), System.nanoTime() - t0, payload.length());
    }

    private final ScadaStateEvaluator.TagAccess access = new ScadaStateEvaluator.TagAccess() {
        @Override
        public boolean exists(long tagId) {
            return existingTagIds.contains(tagId);
        }

        @Override
        public TagLiveStateStore.State state(long tagId) {
            return live.state(tagId);
        }

        @Override
        public Object raw(long tagId) {
            var snap = registry.getSnapshot(tagId);
            if (snap == null || snap.value() == null || snap.value().isNull()) {
                return null;
            }
            return snap.value().getValue();
        }

        @Override
        public Set<Long> subtreeTags(long nodeId) {
            return categories.subtreeTags(nodeId);
        }
    };

    // ------------------------------------------------------------------
    // Конструктор фигур
    // ------------------------------------------------------------------

    private void toggleEditor() {
        if (!canEdit) {
            return;
        }
        editorOn = !editorOn;
        if (editorOn) {
            editToggle.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            editorTools.getStyle().set("display", "flex").set("gap", "4px");
            loadCatalog();
        } else {
            editToggle.removeThemeVariants(ButtonVariant.LUMO_PRIMARY);
            editorTools.getStyle().set("display", "none");
            canvas.select(null);
            explication.pick(null);
        }
        canvas.setEditorMode(editorOn);
        pushScreen();
    }

    private void loadCatalog() {
        if (catalog != null) {
            return;
        }
        UI ui = getUI().orElse(null);
        if (ui == null) {
            return;
        }
        Thread.ofVirtual().name("scada-catalog").start(() -> {
            List<Tag> all = tags.findAll();
            List<HierarchyNodeDto> nodes = hierarchy.findAllDtos();
            ui.access(() -> {
                catalog = all;
                nodeList = nodes;
                Notification.show("Каталог тегов загружен: " + all.size(),
                        2000, Notification.Position.BOTTOM_END);
            });
        });
    }

    private void openInspector(String shapeId) {
        if (catalog == null) {
            loadCatalog();
            Notification.show("Каталог тегов грузится — повторите через секунду",
                    2500, Notification.Position.BOTTOM_END);
            return;
        }
        shapeById(shapeId).ifPresent(s -> new ScadaShapeEditorDialog(
                s, catalog, nodeList, categories.knownCategories(), updated -> {
            pushUndo();
            replaceShape(updated);
            afterStructureChange();
        }).open());
    }

    private void applyMove(ScadaCanvasComponent.Move m) {
        if (Double.isNaN(m.x()) || Double.isNaN(m.y())) {
            return;
        }
        shapeById(m.id()).ifPresent(s -> {
            pushUndo();
            replaceShape(s.withBounds(m.x(), m.y(),
                    Double.isNaN(m.width()) ? s.width() : m.width(),
                    Double.isNaN(m.height()) ? s.height() : m.height()));
            afterStructureChange();
        });
    }

    private void addShape(ShapeType type) {
        pushUndo();
        double cx = screen == null ? 100 : screen.width() / 2.0 - 60;
        double cy = screen == null ? 100 : screen.height() / 2.0 - 40;
        String id = "s-" + UUID.randomUUID().toString().substring(0, 8);
        shapes.add(new ScadaShapeDto(id, type, cx, cy,
                type == ShapeType.TEXT ? 160 : 120,
                type == ShapeType.TEXT ? 24 : 80,
                null, type == ShapeType.TEXT ? "Текст" : "Новая позиция", null,
                false, null, "#90A4AE", "#263238", 2, nextZ(), null, List.of(), false));
        afterStructureChange();
        canvas.select(id);
        explication.pick(id);
    }

    /** Дубликат с приставкой copy_ в позиции (требование мини-ТЗ). */
    private void duplicateSelected() {
        String id = canvas.selectedId();
        if (id == null) {
            Notification.show("Выберите фигуру", 2000, Notification.Position.BOTTOM_END);
            return;
        }
        shapeById(id).ifPresent(s -> {
            pushUndo();
            String nid = "s-" + UUID.randomUUID().toString().substring(0, 8);
            String label = s.label() == null || s.label().isBlank() ? "copy_" + s.id()
                    : "copy_" + s.label();
            shapes.add(new ScadaShapeDto(nid, s.type(), s.x() + 20, s.y() + 20,
                    s.width(), s.height(), s.points(), label, s.tooltip(),
                    s.showLiveValue(), s.primaryTagId(), s.defaultFill(), s.defaultStroke(),
                    s.strokeWidth(), nextZ(), s.navigateToScreenCode(), s.rules(), false));
            afterStructureChange();
            canvas.select(nid);
            explication.pick(nid);
        });
    }

    /** Вырезать: в буфер сессии — вставка возможна и на другом экране. */
    private void cutSelected() {
        String id = canvas.selectedId();
        if (id == null) {
            Notification.show("Выберите фигуру", 2000, Notification.Position.BOTTOM_END);
            return;
        }
        shapeById(id).ifPresent(s -> {
            pushUndo();
            VaadinSession.getCurrent().setAttribute(CLIP_KEY, writeShapes(List.of(s)));
            shapes.removeIf(x -> x.id().equals(id));
            lastStates.remove(id);
            canvas.select(null);
            explication.pick(null);
            afterStructureChange();
            Notification.show("Фигура вырезана — ПКМ по фону → «Вставить»",
                    2500, Notification.Position.BOTTOM_END);
        });
    }

    private void pasteClipboard() {
        String json = clipboard();
        if (json == null) {
            Notification.show("Буфер пуст", 2000, Notification.Position.BOTTOM_END);
            return;
        }
        List<ScadaShapeDto> clip = readShapes(json);
        if (clip.isEmpty()) {
            return;
        }
        pushUndo();
        String lastId = null;
        for (ScadaShapeDto s : clip) {
            String nid = "s-" + UUID.randomUUID().toString().substring(0, 8);
            shapes.add(new ScadaShapeDto(nid, s.type(), s.x() + 30, s.y() + 30,
                    s.width(), s.height(), s.points(), s.label(), s.tooltip(),
                    s.showLiveValue(), s.primaryTagId(), s.defaultFill(), s.defaultStroke(),
                    s.strokeWidth(), nextZ(), s.navigateToScreenCode(), s.rules(), false));
            lastId = nid;
        }
        afterStructureChange();
        canvas.select(lastId);
        explication.pick(lastId);
    }

    private String clipboard() {
        Object v = VaadinSession.getCurrent().getAttribute(CLIP_KEY);
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private void deleteSelected() {
        String id = canvas.selectedId();
        if (id == null) {
            return;
        }
        pushUndo();
        shapes.removeIf(s -> s.id().equals(id));
        lastStates.remove(id);
        canvas.select(null);
        explication.pick(null);
        afterStructureChange();
    }

    private void zShift(int delta) {
        String id = canvas.selectedId();
        if (id == null) {
            return;
        }
        shapeById(id).ifPresent(s -> {
            pushUndo();
            replaceShape(new ScadaShapeDto(s.id(), s.type(), s.x(), s.y(), s.width(),
                    s.height(), s.points(), s.label(), s.tooltip(), s.showLiveValue(),
                    s.primaryTagId(), s.defaultFill(), s.defaultStroke(), s.strokeWidth(),
                    s.zIndex() + delta, s.navigateToScreenCode(), s.rules(), s.locked()));
            afterStructureChange();
        });
    }

    private int nextZ() {
        return shapes.stream().mapToInt(ScadaShapeDto::zIndex).max().orElse(0) + 1;
    }

    private Optional<ScadaShapeDto> shapeById(String id) {
        return shapes.stream().filter(s -> s.id().equals(id)).findFirst();
    }

    private void replaceShape(ScadaShapeDto updated) {
        for (int i = 0; i < shapes.size(); i++) {
            if (shapes.get(i).id().equals(updated.id())) {
                shapes.set(i, updated);
                return;
            }
        }
        shapes.add(updated);
    }

    private void afterStructureChange() {
        rebuildIndex();
        explication.setShapes(shapes);
        pushScreen();
        forceEval = true;
        updateUndoButtons();
        if (pump != null) {
            pump.drainNow();
        }
    }

    // ---------------- undo / redo ----------------

    private void pushUndo() {
        undo.push(writeShapes(shapes));
        if (undo.size() > UNDO_LIMIT) {
            undo.removeLast();
        }
        redo.clear();
    }

    private void undo() {
        if (undo.isEmpty()) {
            return;
        }
        redo.push(writeShapes(shapes));
        shapes = readShapes(undo.pop());
        afterStructureChange();
    }

    private void redo() {
        if (redo.isEmpty()) {
            return;
        }
        undo.push(writeShapes(shapes));
        shapes = readShapes(redo.pop());
        afterStructureChange();
    }

    private void updateUndoButtons() {
        undoBtn.setEnabled(!undo.isEmpty());
        redoBtn.setEnabled(!redo.isEmpty());
    }

    private static String writeShapes(List<ScadaShapeDto> s) {
        try {
            return JSON.writeValueAsString(s);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<ScadaShapeDto> readShapes(String json) {
        try {
            return new ArrayList<>(JSON.readValue(json, new TypeReference<List<ScadaShapeDto>>() {}));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // ---------------- сохранение / обмен / подложка ----------------

    private void saveScreen() {
        if (!canEdit || screen == null) {
            return;
        }
        try {
            ScadaScreenDto saved = screens.save(screen.withShapes(shapes));
            screen = saved;
            shapes = new ArrayList<>(saved.shapes());
            undo.clear();
            redo.clear();
            reloadScreenList();
            explication.setShapes(shapes);
            pushScreen();
            forceEval = true;
            updateUndoButtons();
            Notification.show("Мнемосхема сохранена (версия " + saved.version() + ")",
                    2500, Notification.Position.BOTTOM_END);
        } catch (org.springframework.dao.OptimisticLockingFailureException ex) {
            ConfirmDialog c = new ConfirmDialog();
            c.setHeader("Экран изменён другим пользователем");
            c.setText(ex.getMessage() + "\nПерезагрузить экран и потерять локальные правки?");
            c.setCancelable(true);
            c.setConfirmText("Перезагрузить");
            c.addConfirmListener(e -> loadScreen(screen.code()));
            c.open();
        } catch (Exception ex) {
            Notification.show(ex.getMessage(), 6000, Notification.Position.MIDDLE);
        }
    }

    private void exportJson() {
        if (screen == null) {
            return;
        }
        ClientDownload.save(writeShapes(shapes).getBytes(StandardCharsets.UTF_8),
                "scada-" + screen.code() + ".json", "application/json;charset=utf-8");
    }

    private void importJson(byte[] bytes) {
        if (!canEdit || screen == null) {
            return;
        }
        try {
            List<ScadaShapeDto> imported = JSON.readValue(
                    new String(bytes, StandardCharsets.UTF_8),
                    new TypeReference<List<ScadaShapeDto>>() {});
            pushUndo();
            shapes = new ArrayList<>(imported);
            afterStructureChange();
            Notification.show("Импортировано фигур: " + shapes.size() + " — сохраните экран",
                    4000, Notification.Position.BOTTOM_END);
        } catch (Exception ex) {
            Notification.show("JSON не разобран: " + ex.getMessage(),
                    5000, Notification.Position.MIDDLE);
        }
    }

    private void uploadBackground() {
        Dialog d = new Dialog();
        d.setHeaderTitle("Подложка экрана (SVG/PNG/JPG, ≤2 МБ)");
        Upload up = new Upload();
        up.setAcceptedFileExtensions(".svg", ".png", ".jpg", ".jpeg");
        up.setMaxFileSize(2 * 1024 * 1024);
        up.setUploadHandler((UploadHandler) ctx -> {
            try {
                String name = backgrounds.store(ctx.getFileName(), ctx.getInputStream());
                getUI().ifPresent(ui -> ui.access(() -> {
                    try {
                        screen = screens.save(screen.withBackgroundImage(name).withShapes(shapes));
                        shapes = new ArrayList<>(screen.shapes());
                        pushScreen();
                        forceEval = true;
                        d.close();
                        Notification.show("Подложка применена", 2500, Notification.Position.BOTTOM_END);
                    } catch (Exception ex) {
                        Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
                    }
                }));
            } catch (Exception ex) {
                getUI().ifPresent(ui -> ui.access(() ->
                        Notification.show("Подложка не принята: " + ex.getMessage(),
                                5000, Notification.Position.MIDDLE)));
            }
        });
        d.add(up);
        d.getFooter().add(new Button("Закрыть", e -> d.close()));
        d.open();
    }

    private void deleteBackground() {
        if (screen.backgroundImage() == null) {
            Notification.show("Подложки нет", 2000, Notification.Position.BOTTOM_END);
            return;
        }
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Удалить подложку");
        c.setText("Файл подложки будет удалён с диска. Фигуры останутся на месте.");
        c.setCancelable(true);
        c.setConfirmText("Удалить");
        c.setConfirmButtonTheme("error primary");
        c.addConfirmListener(e -> {
            try {
                screen = screens.save(screen.withBackgroundImage(null).withShapes(shapes));
                shapes = new ArrayList<>(screen.shapes());
                pushScreen();
                forceEval = true;
                Notification.show("Подложка удалена", 2500, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        c.open();
    }

    private void pickBackgroundColor() {
        Dialog d = new Dialog();
        d.setHeaderTitle("Цвет фона мнемосхемы");
        NativeColorField color = new NativeColorField("Цвет", screen.backgroundColor());
        d.add(color);
        Button ok = new Button("Применить", e -> {
            try {
                screen = screens.save(screen.withBackgroundColor(color.getValue()).withShapes(shapes));
                shapes = new ArrayList<>(screen.shapes());
                pushScreen();
                forceEval = true;
                d.close();
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);
        d.open();
    }

    private void openManager() {
        new ScadaScreenDialog(screens, code -> {
            historyCodes.clear();
            reloadScreenList();
            loadScreen(code);
        }).open();
    }

    // ---------------- тема / звук / графики ----------------

    private boolean readTheme() {
        Object v = VaadinSession.getCurrent().getAttribute(THEME_KEY);
        return "light".equals(v);
    }

    /** Тема меняет хром; цвета фигур и тревог не трогает (ISA-101). */
    private void applyTheme(boolean light) {
        lightTheme = light;
        VaadinSession.getCurrent().setAttribute(THEME_KEY, light ? "light" : "dark");
        getElement().setAttribute("theme", light ? "light" : "dark");
        getStyle().set("background", light ? "#eef2f7" : "#161b22");
        canvas.setTheme(light ? "light" : "dark");
        themeBtn.setIcon(light ? VaadinIcon.SUN_O.create() : VaadinIcon.MOON.create());
        themeBtn.setTooltipText(light ? "Тёмная тема" : "Светлая тема");
    }

    private void unlockSound() {
        canvas.unlockAudio();
        audioUnlocked = true;
        muteBtn.setEnabled(true);
        soundBtn.setText("Звук разрешён");
        soundBtn.setIcon(VaadinIcon.VOLUME_UP.create());
        soundBtn.setEnabled(false);
    }

    private void toggleMute() {
        if (!audioUnlocked) {
            return;
        }
        muted = !muted;
        canvas.setMuted(muted);
        muteBtn.setIcon(muted ? VaadinIcon.VOLUME_OFF.create() : VaadinIcon.VOLUME.create());
        muteBtn.setTooltipText(muted ? "Звук заглушён (сессия)" : "Заглушить звук (сессия)");
    }

    /** Тренд позиции: основной тег фигуры; иначе первый привязанный в правилах. */
    private void openTrendByShape(String shapeId) {
        resolveTag(shapeId).ifPresentOrElse(this::openTrend,
                () -> Notification.show("У позиции нет привязанного тега — нечего показывать",
                        2500, Notification.Position.BOTTOM_END));
    }

    private void openHistoryByShape(String shapeId) {
        resolveTag(shapeId).ifPresentOrElse(t -> {
            if (!Boolean.TRUE.equals(t.getHistorize())) {
                Notification.show("У тега " + t.getName() + " выключена историзация",
                        3000, Notification.Position.BOTTOM_END);
                return;
            }
            new HistoryChartDialog(history, t).open();
        }, () -> Notification.show("У позиции нет привязанного тега",
                2500, Notification.Position.BOTTOM_END));
    }

    private Optional<Tag> resolveTag(String shapeId) {
        Optional<ScadaShapeDto> s = shapeById(shapeId);
        if (s.isEmpty()) {
            return Optional.empty();
        }
        Long id = s.get().effectivePrimaryTagId();
        if (id == null) {
            for (ShapeBindingRuleDto r : s.get().rules()) {
                if (r.tagId() != null) {
                    id = r.tagId();
                    break;
                }
            }
        }
        return id == null ? Optional.empty() : tags.findById(id);
    }

    private void openTrend(Tag tag) {
        TrendDialog d = new TrendDialog(tag.getName(), "", win -> live.trend(tag.getId(), win));
        if (Boolean.TRUE.equals(tag.getHistorize())) {
            Button toHistory = new Button("История (БД)", VaadinIcon.CHART.create(),
                    e -> new HistoryChartDialog(history, tag).open());
            toHistory.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
            d.addFooterAction(toHistory);
        }
        d.open();
    }

    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        explication.installCss(event.getUI());
        pump = LiveUpdatePump.start(event.getUI(), 400, this::drain);
        unsubscribe = broadcaster.subscribe(ev -> {
            if (screen != null && screen.code().equals(ev.code())) {
                screenDirty = true;
                if (pump != null) {
                    pump.markDirty();
                }
            }
            getUI().ifPresent(ui -> ui.access(this::reloadScreenList));
        });
        if (screen == null) {
            reloadScreenList();
        }
        forceEval = true;
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pump != null) {
            try {
                pump.stop();
            } catch (Exception e) {
                log.warn("SCADA: pump.stop() в leave-фазе: {}", e.toString());
            }
            pump = null;
        }
        if (unsubscribe != null) {
            unsubscribe.run();
            unsubscribe = null;
        }
        live.forget(boundTags.stream().map(Tag::getId).toList());
        super.onDetach(event);
    }

    private static String resolveActor() {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())
                ? auth.getName() : "operator";
    }
}