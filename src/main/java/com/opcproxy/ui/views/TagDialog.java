package com.opcproxy.ui.views;

import com.opcproxy.calc.CalcDependencyValidator;
import com.opcproxy.persistence.entity.IntervalProfile;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.simulation.SimulationConfig;
import com.opcproxy.simulation.SimulationMode;
import com.opcproxy.simulation.SimulationQualityMode;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.ui.components.NativeColorField;
import com.opcproxy.ui.components.UiFormUtils;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.HierarchyService;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.datetimepicker.DateTimePicker;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.NumberField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.binder.Binder;
import com.vaadin.flow.data.binder.ValidationException;
import com.vaadin.flow.data.binder.ValidationResult;
import com.vaadin.flow.data.binder.ValueContext;
import com.vaadin.flow.data.validator.StringLengthValidator;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

/**
 * Диалог тега. Аларм / Default / Имитация — НЕЗАВИСИМЫЕ настройки DA-тега.
 *
 * <p>Вкладка «Алармы»: мастер-галочка «Включить аларм».
 * Включена → колокольчик в таблице виден ВСЕГДА: цвет нормы в норме,
 * цвет сработавшей уставки при отклонении. Выключена → уставки сохранены
 * (не теряются), но не вычисляются и колокольчик скрыт.
 */
@Slf4j
public class TagDialog extends VerticalLayout {

    private final TagService tagService;
    private final OpcDaConnectionRepository connectionRepository;
    private final CalcDependencyValidator calcValidator;
    private final Runnable onSaveCallback;
    private final IntervalProfileRepository profileRepository;
    private final HierarchyService hierarchyService;
    private Runnable onCancelCallback;

    private final Checkbox historizeCheckbox = new Checkbox("Историзация (писать историю)");

    private boolean populating = false;

    private HorizontalLayout defaultValueContainer;
    private VerticalLayout alarmNumericContainer;
    private HorizontalLayout alarmBooleanContainer;
    private HorizontalLayout alarmSharedRow;

    private final ComboBox<Boolean> defaultBoolBox = new ComboBox<>("Значение при Bad/Uncertain");
    private final ComboBox<Boolean> simulationBoolBox = new ComboBox<>("Значение (CONSTANT)");
    private final ComboBox<String> alarmBoolBox = new ComboBox<>("Срабатывание аларма");

    // ---- Алармы: мастер-галочка + уставки + цвета ----
    private final Checkbox alarmEnabledCheckbox = new Checkbox("Включить аларм");
    private final NumberField highPresetField = new NumberField("High preset");
    private final Checkbox highActiveCheckbox = new Checkbox("High active");
    private final NumberField lowPresetField = new NumberField("Low preset");
    private final Checkbox lowActiveCheckbox = new Checkbox("Low active");
    private final Checkbox highHighActiveCheckbox = new Checkbox("Использовать HH (HighHigh)");
    private final Checkbox lowLowActiveCheckbox = new Checkbox("Использовать LL (LowLow)");
    private final NumberField highHighPresetField = new NumberField("Уставка HH");
    private final NumberField lowLowPresetField = new NumberField("Уставка LL");
    private final Button hhSettingsBtn = new Button(new Icon(VaadinIcon.COG));
    private final Button hSettingsBtn = new Button(new Icon(VaadinIcon.COG));
    private final Button llSettingsBtn = new Button(new Icon(VaadinIcon.COG));
    private final Button lSettingsBtn = new Button(new Icon(VaadinIcon.COG));
    private final Map<String, TagAttributesConfig.LevelTuning> pendingTuning = new java.util.HashMap<>();

    private final NumberField scaleFactorField = new NumberField("Scale factor");
    private final Checkbox alarmOnScaledValueCheckbox =
            new Checkbox("Алармы на масштабированном значении (EU)");
    private final NativeColorField highColorField =
            new NativeColorField("Цвет High", TagAttributesConfig.DEFAULT_HIGH_COLOR);
    private final NativeColorField lowColorField =
            new NativeColorField("Цвет Low", TagAttributesConfig.DEFAULT_LOW_COLOR);
    private final NativeColorField normalColorField =
            new NativeColorField("Цвет нормы", TagAttributesConfig.DEFAULT_NORMAL_COLOR);

    private final TextField nameField = new TextField("Tag Name");
    private final ComboBox<SourceType> sourceTypeBox = new ComboBox<>("Source Type");
    private final ComboBox<OpcDaConnection> connectionBox = new ComboBox<>("Connection");
    private final ComboBox<HierarchyNodeDto> hierarchyNodeBox = new ComboBox<>("Папка иерархии");
    private final TextField sourceItemIdField = new TextField("Source ItemID");
    private final TextArea expressionArea = new TextArea("Expression (SpEL)");
    private final ComboBox<DataType> dataTypeBox = new ComboBox<>("Data Type");
    private final ComboBox<ReadMode> readModeBox = new ComboBox<>("Read Mode");
    private final IntegerField refreshPeriodField = new IntegerField("Refresh Period (ms)");
    private final IntegerField uaSamplingIntervalField = new IntegerField("UA Sampling (ms)");
    private final Checkbox enabledCheckbox = new Checkbox("Enabled");
    private final Checkbox publishMqttCheckbox = new Checkbox("Publish to MQTT");
    private final Checkbox useDefaultValueCheckbox =
            new Checkbox("Значение по умолчанию при Bad/Uncertain");
    private final ComboBox<DefaultQualityMode> defaultQualityModeBox =
            new ComboBox<>("Режим качества");
    private final TextArea calcVariablesArea = new TextArea("Переменные CALC (JSON)");
    private final NumberField mqttDeadbandField = new NumberField("MQTT Deadband");
    private final TextArea descriptionArea = new TextArea("Description");
    private final ComboBox<IntervalProfile> profileBox = new ComboBox<>("UA Interval Profile");

    private final Checkbox simulatedCheckbox = new Checkbox("Имитация значения");
    private final ComboBox<SimulationMode> simulationModeBox = new ComboBox<>("Режим симуляции");
    private final TextField simulationValueField = new TextField("Значение (CONSTANT)");
    private final NumberField simulationMinField = new NumberField("Min (RANDOM / RAMP)");
    private final NumberField simulationMaxField = new NumberField("Max (RANDOM / RAMP)");
    private final IntegerField simulationPeriodField = new IntegerField("Период, мс");
    private final IntegerField simulationProbabilityField =
            new IntegerField("Вероятность true, %");
    private final ComboBox<SimulationQualityMode> simulationQualityModeBox =
            new ComboBox<>("Режим качества");

    private final TextField mqttTopicOverrideField = new TextField("MQTT topic override");
    private final ComboBox<HierarchyNodeDto> mqttHierarchyBox =
            new ComboBox<>("Иерархия для топика");

    private final TextField effectiveTopicField = new TextField("Итоговый MQTT topic");
    /** Предыдущая UA-папка — для исхода «Отменить смену папки». */
    private HierarchyNodeDto prevHierarchySelection;
    /** Программная установка топика (не считать ручной правкой). */
    private boolean topicProgrammatic = false;

    private final Tabs tabs = new Tabs();
    private Tab tabBasic, tabSource, tabType, tabUa, tabMqtt, tabDefault, tabAlarm, tabSimulation;

    private final HorizontalLayout calcVarsToolbar = new HorizontalLayout();
    private final Button editCalcVarsButton = new Button("Редактировать переменные", new Icon(VaadinIcon.EDIT));
    private final Button clearCalcVarsButton = new Button("Очистить все", new Icon(VaadinIcon.TRASH));

    private final Binder<Tag> binder = new Binder<>(Tag.class);
    private Tag currentTag;

    public TagDialog(TagService tagService, OpcDaConnectionRepository connectionRepository,
                     Runnable onSaveCallback, IntervalProfileRepository profileRepository,
                     HierarchyService hierarchyService) {
        this(tagService, connectionRepository, null, onSaveCallback, profileRepository, hierarchyService);
    }

    public TagDialog(TagService tagService, OpcDaConnectionRepository connectionRepository,
                     CalcDependencyValidator calcValidator, Runnable onSaveCallback,
                     IntervalProfileRepository profileRepository, HierarchyService hierarchyService) {
        this.tagService = tagService;
        this.connectionRepository = connectionRepository;
        this.calcValidator = calcValidator;
        this.onSaveCallback = onSaveCallback;
        this.profileRepository = profileRepository;
        this.hierarchyService = hierarchyService;
        setPadding(true);
        setSpacing(true);
        setSizeFull();
        getStyle().set("overflow-y", "auto");
        configureFields();
        configureBinder();
        buildLayout();
        installHierarchyTopicSync();
    }

    public void setOnCancelCallback(Runnable onCancelCallback) {
        this.onCancelCallback = onCancelCallback;
    }
    /**
     * MQTT-07…13: связь UA-папки и MQTT-маршрута.
     * override пуст → автозаполнение; непуст → диалог «Заменить/Оставить/Отменить».
     * «Оставить» фиксирует autoGenerated=false — фоновая синхронизация не перезапишет.
     * Итоговый топик виден в read-only поле (генератор/override/effective разделены).
     */
    private void installHierarchyTopicSync() {
        effectiveTopicField.setReadOnly(true);
        effectiveTopicField.setWidthFull();
        effectiveTopicField.setHelperText(
                "Фактический адрес публикации: override или автопуть из иерархии");
        // Вставляем сразу под override во вкладку MQTT (контейнер — VerticalLayout)
        mqttTopicOverrideField.getParent().ifPresent(p -> {
            if (p instanceof VerticalLayout vl) {
                int idx = vl.indexOf(mqttTopicOverrideField);
                vl.addComponentAtIndex(idx + 1, effectiveTopicField);
            }
        });

        hierarchyNodeBox.addValueChangeListener(e -> {
            if (populating) {
                prevHierarchySelection = e.getValue();
                return;
            }
            HierarchyNodeDto chosen = e.getValue();
            String proposed = generatedTopic(chosen);
            String current = mqttTopicOverrideField.getValue() == null
                    ? "" : mqttTopicOverrideField.getValue().trim();
            if (proposed == null) {
                prevHierarchySelection = chosen;
                refreshEffectiveTopic();
                return;
            }
            if (current.isEmpty()) {
                // 1.1.1: пусто → автозаполнение без диалога
                setTopicProgrammatically(proposed, true);
                syncTopicHierarchy(chosen);
                prevHierarchySelection = chosen;
                refreshEffectiveTopic();
                return;
            }
            if (current.equals(proposed)) {
                syncTopicHierarchy(chosen);
                prevHierarchySelection = chosen;
                refreshEffectiveTopic();
                return;
            }
            // 1.1.2: непустой и отличается → три исхода
            ConfirmDialog c = new ConfirmDialog();
            c.setHeader("MQTT-маршрут уже заполнен");
            c.setText("Текущий маршрут:\n" + current
                    + "\n\nНовый по иерархии:\n" + proposed
                    + "\n\nЗаменить маршрут?");
            c.setConfirmText("Заменить");
            c.setRejectText("Оставить текущий");
            c.setCancelText("Отменить смену папки");
            c.setCancelable(true);
            c.setRejectable(true);
            c.addConfirmListener(ev -> {
                setTopicProgrammatically(proposed, true);
                syncTopicHierarchy(chosen);
                prevHierarchySelection = chosen;
                refreshEffectiveTopic();
            });
            c.addRejectListener(ev -> {
                // UA-папка меняется, маршрут остаётся; помечаем ручным
                if (currentTag != null) currentTag.setMqttTopicAutoGenerated(false);
                prevHierarchySelection = chosen;
                refreshEffectiveTopic();
            });
            c.addCancelListener(ev -> {
                populating = true;
                try {
                    hierarchyNodeBox.setValue(prevHierarchySelection);
                } finally {
                    populating = false;
                }
                refreshEffectiveTopic();
            });
            c.open();
        });

        mqttTopicOverrideField.addValueChangeListener(e -> {
            if (populating || topicProgrammatic) {
                refreshEffectiveTopic();
                return;
            }
            // Ручная правка → MANUAL, автоперезапись запрещена
            if (currentTag != null) currentTag.setMqttTopicAutoGenerated(false);
            refreshEffectiveTopic();
        });
        refreshEffectiveTopic();
    }

    /** Единый генератор топика: baseTopic + pathByNode + имя тега. */
    private String generatedTopic(HierarchyNodeDto node) {
        String tagName = nameField.getValue() == null ? "" : nameField.getValue().trim();
        if (node == null || tagName.isEmpty()) return null;
        return "gateway/default/" + node.pathByNode() + "/" + tagName;
    }

    private void setTopicProgrammatically(String topic, boolean auto) {
        topicProgrammatic = true;
        try {
            mqttTopicOverrideField.setValue(topic != null ? topic : "");
        } finally {
            topicProgrammatic = false;
        }
        if (currentTag != null) currentTag.setMqttTopicAutoGenerated(auto);
    }

    private void syncTopicHierarchy(HierarchyNodeDto node) {
        boolean was = populating;
        populating = true;
        try {
            mqttHierarchyBox.setValue(node);
        } finally {
            populating = was;
        }
    }

    /** 1.1.3: итоговое значение всегда видно и сохраняется в override при Save. */
    private void refreshEffectiveTopic() {
        String ov = mqttTopicOverrideField.getValue() == null
                ? "" : mqttTopicOverrideField.getValue().trim();
        String gen = generatedTopic(hierarchyNodeBox.getValue());
        effectiveTopicField.setValue(!ov.isEmpty() ? ov : (gen != null ? gen : ""));
    }
    // ============================ поля ============================
    private void configureFields() {
        UiFormUtils.setupTextField(nameField, "Tag Name", null, false);
        nameField.setRequired(true);
        UiFormUtils.setupComboBox(sourceTypeBox, "Source Type", "Тип источника данных (DA или CALC)");
        sourceTypeBox.setItems(SourceType.DA, SourceType.CALC);
        sourceTypeBox.setRequired(true);
        sourceTypeBox.addValueChangeListener(e -> {
            if (populating) return;
            if (Boolean.TRUE.equals(simulatedCheckbox.getValue()) && e.getValue() == SourceType.CALC) {
                sourceTypeBox.setValue(SourceType.DA);
                Notification.show("Имитация доступна только для DA тегов", 3000, Notification.Position.MIDDLE);
                return;
            }
            updateFieldVisibility(e.getValue());
            applySimulatedState(Boolean.TRUE.equals(simulatedCheckbox.getValue()));
        });
        UiFormUtils.setupComboBox(connectionBox, "Connection", null);
        connectionBox.setItems(connectionRepository.findAll());
        connectionBox.setItemLabelGenerator(OpcDaConnection::getName);
        UiFormUtils.setupTextField(sourceItemIdField, "Source ItemID", null, false);
        UiFormUtils.setupTextArea(expressionArea, "Expression (SpEL)", null, false);
        expressionArea.setPlaceholder("#Tank1_Level > 80 ? 'HIGH' : 'OK'");
        expressionArea.setMinHeight("90px");
        UiFormUtils.setupComboBox(hierarchyNodeBox, "Папка иерархии", null);
        hierarchyNodeBox.setItems(hierarchyService.findAllDtos());
        hierarchyNodeBox.setItemLabelGenerator(HierarchyNodeDto::path);
        UiFormUtils.setupComboBox(dataTypeBox, "Data Type", null);
        dataTypeBox.setItems(DataType.values());
        dataTypeBox.setItemLabelGenerator(Enum::name);
        dataTypeBox.addValueChangeListener(e -> {
            if (populating) return;
            onDataTypeChanged();
        });
        UiFormUtils.setupComboBox(readModeBox, "Read Mode", null);
        readModeBox.setItems(ReadMode.values());
        readModeBox.setItemLabelGenerator(Enum::name);
        UiFormUtils.setupIntegerField(refreshPeriodField, "Refresh Period (ms)", null, false);
        refreshPeriodField.setMin(100);
        refreshPeriodField.setStep(100);
        refreshPeriodField.setValue(1000);
        UiFormUtils.setupIntegerField(uaSamplingIntervalField, "UA Sampling (ms)", null, false);
        uaSamplingIntervalField.setMin(0);
        uaSamplingIntervalField.setStep(100);
        uaSamplingIntervalField.setPlaceholder("По умолчанию");
        UiFormUtils.setupCheckbox(publishMqttCheckbox, "Publish to MQTT", null);
        UiFormUtils.setupNumberField(mqttDeadbandField, "MQTT Deadband", null, false);
        mqttDeadbandField.setMin(0.0);
        publishMqttCheckbox.addValueChangeListener(e -> {
            if (populating) return;
            updateMqttDeadband();
        });
        UiFormUtils.setupTextField(mqttTopicOverrideField, "MQTT topic override", null, false);
        UiFormUtils.setupComboBox(mqttHierarchyBox, "Иерархия для топика", null);
        mqttHierarchyBox.setItems(hierarchyService.findAllDtos());
        mqttHierarchyBox.setItemLabelGenerator(HierarchyNodeDto::path);
        mqttHierarchyBox.addValueChangeListener(e -> {
            if (populating || e.getValue() == null) return;
            if (!Boolean.TRUE.equals(publishMqttCheckbox.getValue())) return;
            String cur = mqttTopicOverrideField.getValue();
            boolean auto = currentTag == null || Boolean.TRUE.equals(currentTag.getMqttTopicAutoGenerated());
            if (cur == null || cur.isBlank() || auto) {
                fillTopicFromHierarchy();
            } else {
                ConfirmDialog c = new ConfirmDialog();
                c.setHeader("Заменить MQTT топик?");
                c.setText("Топик уже заполнен вручную. Заменить его?");
                c.setConfirmText("Заменить");
                c.setCancelText("Оставить");
                c.setCancelable(true);
                c.addConfirmListener(ev -> fillTopicFromHierarchy());
                c.open();
            }
        });
        UiFormUtils.setupCheckbox(useDefaultValueCheckbox, "Значение по умолчанию при Bad/Uncertain", null);
        useDefaultValueCheckbox.addValueChangeListener(e -> {
            if (populating) return;
            updateDefaultVisibility();
        });
        UiFormUtils.setupComboBox(defaultQualityModeBox, "Режим качества", null);
        defaultQualityModeBox.setItems(DefaultQualityMode.values());
        defaultQualityModeBox.setItemLabelGenerator(Enum::name);
        defaultBoolBox.setItems(true, false);
        defaultBoolBox.setItemLabelGenerator(b -> b ? "True" : "False");
        defaultBoolBox.setWidthFull();
        defaultBoolBox.setClearButtonVisible(true);
        defaultBoolBox.addValueChangeListener(e -> {
            if (populating || currentTag == null) return;
            currentTag.setDefaultValue(e.getValue() != null ? String.valueOf(e.getValue()) : null);
        });
        UiFormUtils.setupTextArea(descriptionArea, "Description", null, false);
        descriptionArea.setMinHeight("70px");

        // ---------- Алармы: мастер + 4 уровня ----------
        UiFormUtils.setupCheckbox(alarmEnabledCheckbox, "Включить аларм",
                "Мастер-галочка. Выключено — уставки сохранены, но не вычисляются.");
        alarmEnabledCheckbox.addValueChangeListener(e -> {
            if (populating) return;
            updateAlarmContainers();
        });

        setupLevelCheckbox(highHighActiveCheckbox, TagAttributesConfig.LEVEL_HH);
        setupLevelCheckbox(highActiveCheckbox, TagAttributesConfig.LEVEL_H);
        setupLevelCheckbox(lowLowActiveCheckbox, TagAttributesConfig.LEVEL_LL);
        setupLevelCheckbox(lowActiveCheckbox, TagAttributesConfig.LEVEL_L);
        highActiveCheckbox.setLabel("Использовать H (High)");
        lowActiveCheckbox.setLabel("Использовать L (Low)");

        // HH и H, LL и L — НЕЗависимы (можно оба). Приоритет — на стороне индикации.
        // Listener'ы только пересчитывают доступность/цвета, НЕ снимают counterpart.
        highHighActiveCheckbox.addValueChangeListener(e -> { if (!populating) updateAlarmContainers(); });
        highActiveCheckbox.addValueChangeListener(e -> { if (!populating) updateAlarmContainers(); });
        lowLowActiveCheckbox.addValueChangeListener(e -> { if (!populating) updateAlarmContainers(); });
        lowActiveCheckbox.addValueChangeListener(e -> { if (!populating) updateAlarmContainers(); });

        UiFormUtils.setupNumberField(highHighPresetField, "Уставка HH", null, false);
        UiFormUtils.setupNumberField(highPresetField, "Уставка H", null, false);
        UiFormUtils.setupNumberField(lowLowPresetField, "Уставка LL", null, false);
        UiFormUtils.setupNumberField(lowPresetField, "Уставка L", null, false);

        hhSettingsBtn.setTooltipText("Настройка HH: deadband, задержки, цвет");
        hSettingsBtn.setTooltipText("Настройка H: deadband, задержки, цвет");
        llSettingsBtn.setTooltipText("Настройка LL: deadband, задержки, цвет");
        lSettingsBtn.setTooltipText("Настройка L: deadband, задержки, цвет");
        hhSettingsBtn.addClickListener(e -> openLevelSettings(TagAttributesConfig.LEVEL_HH));
        hSettingsBtn.addClickListener(e -> openLevelSettings(TagAttributesConfig.LEVEL_H));
        llSettingsBtn.addClickListener(e -> openLevelSettings(TagAttributesConfig.LEVEL_LL));
        lSettingsBtn.addClickListener(e -> openLevelSettings(TagAttributesConfig.LEVEL_L));

        UiFormUtils.setupNumberField(scaleFactorField, "Scale factor", null, false);
        UiFormUtils.setupCheckbox(alarmOnScaledValueCheckbox, "Алармы на масштабированном значении", null);
        alarmBoolBox.setItems("Сработать при TRUE", "Сработать при FALSE");
        alarmBoolBox.setWidthFull();
        alarmBoolBox.setClearButtonVisible(true);
        Runnable refreshAlarmOrderState = () -> {
            if (populating) return;
            updateAlarmContainers();
        };
        highPresetField.addValueChangeListener(e -> refreshAlarmOrderState.run());
        lowPresetField.addValueChangeListener(e -> refreshAlarmOrderState.run());
        alarmBoolBox.addValueChangeListener(e -> refreshAlarmOrderState.run());
        scaleFactorField.addValueChangeListener(e -> refreshAlarmOrderState.run());

        // ---------- Имитация ----------
        UiFormUtils.setupCheckbox(simulatedCheckbox, "Имитация значения",
                "Значение подменяется симулятором. DA-опрос продолжается (underlying).");
        simulatedCheckbox.addValueChangeListener(e -> {
            if (populating) return;
            applySimulatedState(Boolean.TRUE.equals(e.getValue()));
        });
        UiFormUtils.setupComboBox(simulationModeBox, "Режим симуляции", null);
        simulationModeBox.setItems(SimulationMode.values());
        simulationModeBox.setItemLabelGenerator(Enum::name);
        simulationModeBox.addValueChangeListener(e -> {
            if (populating) return;
            updateSimulationFieldVisibility();
        });
        UiFormUtils.setupTextField(simulationValueField, "Значение (CONSTANT)", null, false);
        UiFormUtils.setupNumberField(simulationMinField, "Min (RANDOM / RAMP)", null, false);
        UiFormUtils.setupNumberField(simulationMaxField, "Max (RANDOM / RAMP)", null, false);
        UiFormUtils.setupIntegerField(simulationPeriodField, "Период, мс", null, false);
        simulationPeriodField.setMin(100);
        simulationPeriodField.setStep(100);
        UiFormUtils.setupIntegerField(simulationProbabilityField, "Вероятность true, %", null, false);
        simulationProbabilityField.setMin(0);
        simulationProbabilityField.setMax(100);
        simulationProbabilityField.setStep(5);
        simulationProbabilityField.setValue(50);
        simulationProbabilityField.setHelperText("Только BOOLEAN + RANDOM");
        simulationBoolBox.setItems(true, false);
        simulationBoolBox.setItemLabelGenerator(b -> b ? "True" : "False");
        simulationBoolBox.setWidthFull();
        UiFormUtils.setupComboBox(simulationQualityModeBox, "Режим качества", null);
        simulationQualityModeBox.setItems(SimulationQualityMode.values());
        simulationQualityModeBox.setItemLabelGenerator(m -> switch (m) {
            case UNCERTAIN_SUBSTITUTED -> "Uncertain_Substituted";
            case GOOD_MARKER -> "Good + property Simulation=true";
        });
        UiFormUtils.setupComboBox(profileBox, "UA Interval Profile", null);
        profileBox.setItems(profileRepository.findAll());
        profileBox.setItemLabelGenerator(IntervalProfile::getName);
        calcVarsToolbar.add(editCalcVarsButton, clearCalcVarsButton);
        calcVarsToolbar.setVisible(false);
        editCalcVarsButton.addClickListener(e -> openCalcVariablesDialog());
        clearCalcVarsButton.addClickListener(e -> {
            calcVariablesArea.setValue("");
            if (currentTag != null) currentTag.setCalcVariables(null);
        });
    }

    /** Цветная метка уровня: цвет берётся из tuning (выбранный) или дефолт схемы. */
    private void setupLevelCheckbox(Checkbox cb, String level) {
        cb.getStyle().set("font-weight", "700");
        cb.getStyle().set("color", colorOf(level));
    }

    /** Эффективный цвет уровня из pendingTuning (без обращения к БД). */
    private String colorOf(String level) {
        return TagAttributesConfig.EMPTY.withTuning(pendingTuning).effectiveLevelColor(level);
    }

    private void openLevelSettings(String level) {
        NumberField pf = switch (level) {
            case TagAttributesConfig.LEVEL_HH -> highHighPresetField;
            case TagAttributesConfig.LEVEL_H  -> highPresetField;
            case TagAttributesConfig.LEVEL_LL -> lowLowPresetField;
            default -> lowPresetField;
        };
        Checkbox cb = switch (level) {
            case TagAttributesConfig.LEVEL_HH -> highHighActiveCheckbox;
            case TagAttributesConfig.LEVEL_H  -> highActiveCheckbox;
            case TagAttributesConfig.LEVEL_LL -> lowLowActiveCheckbox;
            default -> lowActiveCheckbox;
        };
        String label = switch (level) {
            case TagAttributesConfig.LEVEL_HH -> "HH (HighHigh)";
            case TagAttributesConfig.LEVEL_H  -> "H (High)";
            case TagAttributesConfig.LEVEL_LL -> "LL (LowLow)";
            default -> "L (Low)";
        };
        new LevelSettingsDialog(label, colorOf(level),
                pf.getValue(), pendingTuning.get(level), outcome -> {
            pf.setValue(outcome.preset());
            pendingTuning.put(level, outcome.tuning());
            cb.getStyle().set("color", colorOf(level));   // метка сразу перекрашивается
            updateAlarmContainers();
        }).open();
    }

    // ==================== тип данных → вкладки ====================
    private void onDataTypeChanged() {
        updateDefaultComponent();
        updateAlarmContainers();
        updateSimulationForType();
        updateMqttDeadband();
        updateDefaultVisibility();
    }

    private static boolean isNumeric(DataType t) {
        return t != null && t != DataType.BOOLEAN && t != DataType.STRING && t != DataType.DATETIME;
    }

    private static boolean isIntegral(DataType t) {
        if (t == null) return false;
        return switch (t) {
            case INT16, UINT16, INT32, UINT32, BYTE, SBYTE -> true;
            default -> false;
        };
    }

    private boolean hasAlarmInput() {
        return highPresetField.getValue() != null
                || lowPresetField.getValue() != null
                || alarmBoolBox.getValue() != null;
    }

    private void updateMqttDeadband() {
        DataType t = dataTypeBox.getValue();
        boolean publish = Boolean.TRUE.equals(publishMqttCheckbox.getValue());
        boolean numeric = isNumeric(t);
        mqttDeadbandField.setVisible(publish && numeric);
        if (numeric) {
            boolean integral = isIntegral(t);
            mqttDeadbandField.setStep(integral ? 1.0 : 0.01);
            mqttDeadbandField.setHelperText(integral
                    ? "Только целые значения (тип " + t.name() + ")"
                    : "Дробное значение, шаг 0.01");
            if (integral && mqttDeadbandField.getValue() != null) {
                mqttDeadbandField.setValue((double) Math.round(mqttDeadbandField.getValue()));
            }
        }
    }

    private void updateSimulationForType() {
        DataType t = dataTypeBox.getValue();
        List<SimulationMode> modes;
        if (t == DataType.BOOLEAN) modes = List.of(SimulationMode.CONSTANT, SimulationMode.RANDOM);
        else if (t == DataType.STRING) modes = List.of(SimulationMode.CONSTANT);
        else if (t == DataType.DATETIME || t == null) modes = List.of();
        else modes = List.of(SimulationMode.CONSTANT, SimulationMode.RANDOM, SimulationMode.RAMP);

        SimulationMode cur = simulationModeBox.getValue();
        boolean was = populating;
        populating = true;
        try {
            simulationModeBox.setItems(modes);
            simulationModeBox.setValue(modes.contains(cur) ? cur
                    : (modes.isEmpty() ? null : SimulationMode.CONSTANT));
        } finally {
            populating = was;
        }
        simulationModeBox.setEnabled(modes.size() > 1);
        updateSimulationFieldVisibility();
    }

    private void updateSimulationFieldVisibility() {
        DataType t = dataTypeBox.getValue();
        SimulationMode m = simulationModeBox.getValue();
        boolean bool = t == DataType.BOOLEAN;
        boolean str = t == DataType.STRING;
        if (t == DataType.DATETIME || t == null) {
            simulationModeBox.setVisible(false);
            simulationValueField.setVisible(false);
            simulationBoolBox.setVisible(false);
            simulationMinField.setVisible(false);
            simulationMaxField.setVisible(false);
            simulationPeriodField.setVisible(false);
            simulationProbabilityField.setVisible(false);
            simulationQualityModeBox.setVisible(false);
            return;
        }
        simulationModeBox.setVisible(true);
        simulationQualityModeBox.setVisible(true);
        simulationBoolBox.setVisible(bool && m == SimulationMode.CONSTANT);
        simulationValueField.setVisible((isNumeric(t) || str) && m == SimulationMode.CONSTANT);
        boolean range = isNumeric(t) && (m == SimulationMode.RANDOM || m == SimulationMode.RAMP);
        simulationMinField.setVisible(range);
        simulationMaxField.setVisible(range);
        simulationPeriodField.setVisible(m == SimulationMode.RANDOM || m == SimulationMode.RAMP);
        simulationProbabilityField.setVisible(bool && m == SimulationMode.RANDOM);
    }

    /**
     * Вкладка «Алармы»: доступ по типу источника/данных (DA + числовые/BOOLEAN).
     * Мастер-галочка управляет видимостью блоков уставок; Scale и цвет нормы
     * живут в общем ряду (Scale не зависит от алармов).
     */
    private void updateAlarmContainers() {
        DataType t = dataTypeBox.getValue();
        boolean da = sourceTypeBox.getValue() == SourceType.DA;
        boolean numeric = isNumeric(t);
        boolean bool = t == DataType.BOOLEAN;
        boolean tabOk = da && (numeric || bool);
        boolean enabled = Boolean.TRUE.equals(alarmEnabledCheckbox.getValue());
        if (alarmNumericContainer != null) alarmNumericContainer.setVisible(tabOk && enabled && numeric);
        if (alarmBooleanContainer != null) alarmBooleanContainer.setVisible(tabOk && enabled && bool);
        if (alarmSharedRow != null) alarmSharedRow.setVisible(tabOk);
        if (tabAlarm != null) tabAlarm.setEnabled(tabOk);
        normalColorField.setEnabled(enabled);
        // Кнопка настройки доступна только при включённом уровне (п.3.4)
        hhSettingsBtn.setEnabled(enabled && Boolean.TRUE.equals(highHighActiveCheckbox.getValue()));
        hSettingsBtn.setEnabled(enabled && Boolean.TRUE.equals(highActiveCheckbox.getValue()));
        llSettingsBtn.setEnabled(enabled && Boolean.TRUE.equals(lowLowActiveCheckbox.getValue()));
        lSettingsBtn.setEnabled(enabled && Boolean.TRUE.equals(lowActiveCheckbox.getValue()));
        highHighPresetField.setEnabled(enabled && Boolean.TRUE.equals(highHighActiveCheckbox.getValue()));
        highPresetField.setEnabled(enabled && Boolean.TRUE.equals(highActiveCheckbox.getValue()));
        lowLowPresetField.setEnabled(enabled && Boolean.TRUE.equals(lowLowActiveCheckbox.getValue()));
        lowPresetField.setEnabled(enabled && Boolean.TRUE.equals(lowActiveCheckbox.getValue()));
        boolean orderRelevant = enabled && scaleFactorField.getValue() != null && hasAlarmInput();
        alarmOnScaledValueCheckbox.setEnabled(orderRelevant);
        if (!orderRelevant) alarmOnScaledValueCheckbox.setValue(true);
        refreshAlarmOrderValidation();
    }
    private void updateDefaultComponent() {
        if (defaultValueContainer == null) return;
        defaultValueContainer.removeAll();
        DataType type = dataTypeBox.getValue();
        if (type == null) return;
        String currentVal = currentTag != null ? currentTag.getDefaultValue() : null;

        if (type == DataType.BOOLEAN) {
            boolean was = populating;
            populating = true;
            try {
                defaultBoolBox.setValue(currentVal != null ? Boolean.parseBoolean(currentVal) : null);
            } finally { populating = was; }
            defaultValueContainer.add(defaultBoolBox);
            return;
        }
        switch (type) {
            case INT16, UINT16, INT32, UINT32, BYTE, SBYTE -> {
                NumberField nf = new NumberField("Значение при Bad/Uncertain");
                nf.setStep(1.0);
                nf.setWidthFull();
                if (currentVal != null) try { nf.setValue(Double.parseDouble(currentVal)); } catch (Exception ignored) {}
                nf.addValueChangeListener(e -> {
                    if (currentTag != null)
                        currentTag.setDefaultValue(e.getValue() != null ? String.valueOf(e.getValue().longValue()) : null);
                });
                defaultValueContainer.add(nf);
            }
            case FLOAT, DOUBLE -> {
                NumberField nf = new NumberField("Значение при Bad/Uncertain");
                nf.setWidthFull();
                if (currentVal != null) try { nf.setValue(Double.parseDouble(currentVal)); } catch (Exception ignored) {}
                nf.addValueChangeListener(e -> {
                    if (currentTag != null)
                        currentTag.setDefaultValue(e.getValue() != null ? String.valueOf(e.getValue()) : null);
                });
                defaultValueContainer.add(nf);
            }
            case DATETIME -> {
                DateTimePicker dp = new DateTimePicker("Значение при Bad/Uncertain");
                dp.setWidthFull();
                if (currentVal != null) try { dp.setValue(java.time.LocalDateTime.parse(currentVal)); } catch (Exception ignored) {}
                dp.addValueChangeListener(e -> {
                    if (currentTag != null)
                        currentTag.setDefaultValue(e.getValue() != null ? e.getValue().toString() : null);
                });
                defaultValueContainer.add(dp);
            }
            default -> {
                TextField tf = new TextField("Значение при Bad/Uncertain");
                tf.setWidthFull();
                if (currentVal != null) tf.setValue(currentVal);
                tf.addValueChangeListener(e -> {
                    if (currentTag != null) currentTag.setDefaultValue(e.getValue());
                });
                defaultValueContainer.add(tf);
            }
        }
    }

    private void updateDefaultVisibility() {
        boolean da = sourceTypeBox.getValue() == SourceType.DA;
        boolean show = da && Boolean.TRUE.equals(useDefaultValueCheckbox.getValue());
        if (defaultValueContainer != null) {
            defaultValueContainer.setVisible(show);
            if (show) updateDefaultComponent();
        }
        if (defaultQualityModeBox != null) defaultQualityModeBox.setVisible(show);
        if (tabDefault != null) tabDefault.setEnabled(da);
    }

    private void updateFieldVisibility(SourceType type) {
        if (type == null) return;
        boolean isDA = type == SourceType.DA;
        boolean isCALC = type == SourceType.CALC;
        boolean sim = Boolean.TRUE.equals(simulatedCheckbox.getValue());
        connectionBox.setVisible(isDA);
        sourceItemIdField.setVisible(isDA);
        readModeBox.setVisible(isDA);
        expressionArea.setVisible(isCALC && !sim);
        calcVariablesArea.setVisible(isCALC && !sim);
        calcVarsToolbar.setVisible(isCALC && !sim);
        useDefaultValueCheckbox.setVisible(isDA);
        updateDefaultVisibility();
        updateAlarmContainers();
    }

    private void applySimulatedState(boolean sim) {
        if (sim && sourceTypeBox.getValue() == SourceType.CALC) {
            sourceTypeBox.setValue(SourceType.DA);
            if (currentTag != null) currentTag.setSourceType(SourceType.DA);
            Notification.show("Имитация доступна только для DA — Source Type переключён на DA",
                    3000, Notification.Position.MIDDLE);
        }
        if (tabSimulation != null) {
            tabSimulation.setEnabled(sim && sourceTypeBox.getValue() == SourceType.DA);
        }
        updateFieldVisibility(sourceTypeBox.getValue());
        updateSimulationFieldVisibility();
    }

    private void refreshAllVisibility() {
        if (sourceTypeBox.getValue() == null && currentTag != null && currentTag.getSourceType() != null) {
            sourceTypeBox.setValue(currentTag.getSourceType());
        }
        updateFieldVisibility(sourceTypeBox.getValue());
        onDataTypeChanged();
        applySimulatedState(Boolean.TRUE.equals(simulatedCheckbox.getValue()));
        updateMqttDeadband();
        refreshEffectiveTopic();
    }

    // ==================== binder ====================
    private void configureBinder() {
        binder.forField(nameField)
                .withValidator(new StringLengthValidator("Name must be 1-255 characters", 1, 255))
                .bind(Tag::getName, Tag::setName);
        binder.forField(sourceTypeBox)
                .withValidator(v -> v != null, "Выберите тип источника")
                .bind(Tag::getSourceType, Tag::setSourceType);
        binder.forField(connectionBox).withValidator(this::validateConnectionForDA)
                .bind(Tag::getConnection, Tag::setConnection);
        binder.forField(sourceItemIdField).withValidator(this::validateItemIdForDA)
                .bind(Tag::getSourceItemId, Tag::setSourceItemId);
        binder.forField(expressionArea).withValidator(this::validateExpression)
                .bind(Tag::getExpression, Tag::setExpression);
        binder.forField(profileBox).bind(Tag::getIntervalProfile, Tag::setIntervalProfile);
        binder.bind(useDefaultValueCheckbox, Tag::getUseDefaultValue, Tag::setUseDefaultValue);
        binder.bind(defaultQualityModeBox, Tag::getDefaultQualityMode, Tag::setDefaultQualityMode);
        binder.forField(calcVariablesArea).withValidator(this::validateCalcVariables)
                .bind(Tag::getCalcVariables, Tag::setCalcVariables);
        binder.forField(dataTypeBox).withValidator(v -> v != null, "Выберите тип данных")
                .bind(Tag::getDataType, Tag::setDataType);
        binder.forField(readModeBox).bind(Tag::getReadMode, Tag::setReadMode);
        binder.forField(refreshPeriodField)
                .withConverter(v -> v == null ? 1000 : v, v -> v)
                .bind(Tag::getRefreshPeriodMs, Tag::setRefreshPeriodMs);
        binder.forField(uaSamplingIntervalField)
                .withConverter(v -> (v == null || v <= 0) ? null : v, v -> v == null ? 0 : v)
                .bind(Tag::getUaSamplingIntervalMs, Tag::setUaSamplingIntervalMs);
        binder.bind(historizeCheckbox, Tag::getHistorize, Tag::setHistorize);
        binder.forField(mqttDeadbandField)
                .withConverter(new com.vaadin.flow.data.converter.Converter<Double, Float>() {
                    @Override
                    public com.vaadin.flow.data.binder.Result<Float> convertToModel(Double value, ValueContext ctx) {
                        if (value == null) return com.vaadin.flow.data.binder.Result.ok(null);
                        if (isIntegral(dataTypeBox.getValue()))
                            return com.vaadin.flow.data.binder.Result.ok((float) Math.round(value));
                        return com.vaadin.flow.data.binder.Result.ok((float) (Math.round(value * 1000.0) / 1000.0));
                    }
                    @Override
                    public Double convertToPresentation(Float value, ValueContext ctx) {
                        return value == null ? null : value.doubleValue();
                    }
                })
                .withValidator(d -> d == null || d >= 0.0f, "Число должно быть >= 0")
                .withValidator(d -> d == null || !isIntegral(dataTypeBox.getValue()) || d == Math.floor(d),
                        "Для целочисленного типа deadband — только целое значение")
                .bind(Tag::getMqttDeadband, Tag::setMqttDeadband);
        binder.bind(enabledCheckbox, Tag::getEnabled, Tag::setEnabled);
        binder.bind(publishMqttCheckbox, Tag::getPublishMqtt, Tag::setPublishMqtt);
        binder.bind(descriptionArea, Tag::getDescription, Tag::setDescription);
    }

    private ValidationResult validateCalcVariables(String json, ValueContext ctx) {
        if (json == null || json.isBlank()) return ValidationResult.ok();
        try {
            java.util.Map<String, String> vars = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            for (java.util.Map.Entry<String, String> e : vars.entrySet()) {
                if (!e.getKey().matches("[A-Z]"))
                    return ValidationResult.error("Ключ переменной должен быть A–Z: '" + e.getKey() + "'");
                if (e.getValue() == null || e.getValue().isBlank())
                    return ValidationResult.error("Значение '" + e.getKey() + "' не может быть пустым");
            }
            return ValidationResult.ok();
        } catch (Exception ex) {
            return ValidationResult.error("Ошибка JSON: " + ex.getMessage());
        }
    }

    private ValidationResult validateConnectionForDA(OpcDaConnection conn, ValueContext ctx) {
        if (sourceTypeBox.getValue() == SourceType.DA && conn == null)
            return ValidationResult.error("Для DA-тега обязательно подключение");
        return ValidationResult.ok();
    }

    private ValidationResult validateItemIdForDA(String itemId, ValueContext ctx) {
        if (sourceTypeBox.getValue() == SourceType.DA && (itemId == null || itemId.isBlank()))
            return ValidationResult.error("Для DA-тега обязателен ItemID");
        return ValidationResult.ok();
    }

    private ValidationResult validateExpression(String expr, ValueContext ctx) {
        if (sourceTypeBox.getValue() != SourceType.CALC) return ValidationResult.ok();
        if (expr == null || expr.isBlank())
            return ValidationResult.error("Для CALC-тега обязательна формула");
        if (calcValidator == null) return ValidationResult.ok();
        Tag probe = new Tag();
        probe.setName(nameField.getValue());
        probe.setSourceType(SourceType.CALC);
        probe.setExpression(expr);
        probe.setCalcVariables(calcVariablesArea.getValue());
        var result = calcValidator.validate(probe);
        return result.ok() ? ValidationResult.ok() : ValidationResult.error(String.join("; ", result.errors()));
    }

    // ==================== layout ====================
    private void buildLayout() {
        VerticalLayout root = new VerticalLayout();
        root.setPadding(false);
        root.setSpacing(true);
        root.setSizeFull();
        defaultValueContainer = new HorizontalLayout();
        defaultValueContainer.setWidthFull();
        VerticalLayout tabBasicContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                nameField, simulatedCheckbox, sourceTypeBox, enabledCheckbox, descriptionArea));
        VerticalLayout tabSourceContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                connectionBox, sourceItemIdField, expressionArea, calcVariablesArea, calcVarsToolbar));
        HorizontalLayout typeRow = UiFormUtils.setupHorizontalRow(
                dataTypeBox, readModeBox, refreshPeriodField, uaSamplingIntervalField);
        VerticalLayout tabTypeContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(typeRow));
        VerticalLayout tabUaContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                profileBox, historizeCheckbox, hierarchyNodeBox));
        VerticalLayout tabMqttContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                publishMqttCheckbox, mqttDeadbandField, mqttHierarchyBox, mqttTopicOverrideField,
                new Button("Заполнить из иерархии", e -> fillTopicFromHierarchy())));
        VerticalLayout tabDefaultContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                useDefaultValueCheckbox, defaultValueContainer, defaultQualityModeBox));

        // --- Алармы: 4 уровня, у каждого галочка + уставка + кнопка настройки ---
        HorizontalLayout hhRow = UiFormUtils.setupHorizontalRow(
                highHighActiveCheckbox, highHighPresetField, hhSettingsBtn);
        HorizontalLayout hRow = UiFormUtils.setupHorizontalRow(
                highActiveCheckbox, highPresetField, hSettingsBtn);
        HorizontalLayout llRow = UiFormUtils.setupHorizontalRow(
                lowLowActiveCheckbox, lowLowPresetField, llSettingsBtn);
        HorizontalLayout lRow = UiFormUtils.setupHorizontalRow(
                lowActiveCheckbox, lowPresetField, lSettingsBtn);
        alarmNumericContainer = new VerticalLayout(hhRow, hRow, llRow, lRow);
        alarmNumericContainer.setPadding(false);
        alarmNumericContainer.setSpacing(true);
        alarmNumericContainer.setWidthFull();
        alarmBooleanContainer = new HorizontalLayout(alarmBoolBox);
        alarmBooleanContainer.setWidthFull();
        alarmBooleanContainer.setVisible(false);
        alarmSharedRow = UiFormUtils.setupHorizontalRow(
                scaleFactorField, normalColorField, alarmOnScaledValueCheckbox);
        VerticalLayout tabAlarmContent = new VerticalLayout(
                new H4("Алармы и масштабирование"),
                alarmEnabledCheckbox,
                alarmNumericContainer, alarmBooleanContainer, alarmSharedRow);
        tabAlarmContent.setPadding(false);

        HorizontalLayout simMinMaxRow = UiFormUtils.setupHorizontalRow(simulationMinField, simulationMaxField);
        VerticalLayout tabSimContent = new VerticalLayout(
                simulationModeBox, simulationValueField, simulationBoolBox,
                simMinMaxRow, simulationPeriodField, simulationProbabilityField,
                simulationQualityModeBox);
        tabSimContent.setPadding(false);
        tabBasic = new Tab("Основное");
        tabSource = new Tab("Источник");
        tabType = new Tab("Тип/опрос");
        tabUa = new Tab("UA");
        tabMqtt = new Tab("MQTT");
        tabDefault = new Tab("Default");
        tabAlarm = new Tab("Алармы");
        tabSimulation = new Tab("Симуляция");
        tabs.add(tabBasic, tabSource, tabType, tabUa, tabMqtt, tabDefault, tabAlarm, tabSimulation);
        VerticalLayout tabContent = new VerticalLayout(tabBasicContent);
        tabContent.setPadding(false);
        tabContent.setSizeFull();
        tabContent.getStyle().set("overflow-y", "auto");
        tabs.addSelectedChangeListener(e -> {
            tabContent.removeAll();
            if (e.getSelectedTab() == tabBasic) tabContent.add(tabBasicContent);
            else if (e.getSelectedTab() == tabSource) tabContent.add(tabSourceContent);
            else if (e.getSelectedTab() == tabType) tabContent.add(tabTypeContent);
            else if (e.getSelectedTab() == tabUa) tabContent.add(tabUaContent);
            else if (e.getSelectedTab() == tabMqtt) tabContent.add(tabMqttContent);
            else if (e.getSelectedTab() == tabDefault) tabContent.add(tabDefaultContent);
            else if (e.getSelectedTab() == tabAlarm) tabContent.add(tabAlarmContent);
            else if (e.getSelectedTab() == tabSimulation) tabContent.add(tabSimContent);
        });
        Button saveButton = new Button("Save", e -> {
            try { save(); } catch (ValidationException ex) { throw new RuntimeException(ex); }
        });
        UiFormUtils.setupPrimaryButton(saveButton, "Save");
        Button cancelButton = new Button("Cancel", e -> {
            detachFromParent();
            if (onCancelCallback != null) onCancelCallback.run();
        });
        UiFormUtils.setupTertiaryButton(cancelButton, "Cancel");
        HorizontalLayout buttons = new HorizontalLayout(cancelButton, saveButton);
        buttons.setWidthFull();
        buttons.setJustifyContentMode(FlexComponent.JustifyContentMode.END);
        root.add(tabs, tabContent, buttons);
        root.expand(tabContent);
        add(root);
    }
    private void detachFromParent() {
        getParent().ifPresent(p -> p.getElement().removeChild(getElement()));
    }

    private void fillTopicFromHierarchy() {
        String topic = generatedTopic(mqttHierarchyBox.getValue());
        if (topic == null) return;
        setTopicProgrammatically(topic, true);
        refreshEffectiveTopic();
    }

    private void openCalcVariablesDialog() {
        if (currentTag == null) return;
        new CalcVariablesEditDialog(currentTag, tagService.findAllNames(), updatedJson -> {
            calcVariablesArea.setValue(updatedJson != null ? updatedJson : "");
            currentTag.setCalcVariables(calcVariablesArea.getValue());
            binder.validate();
        }).open();
    }

    // ==================== edit ====================
    public void edit(Tag tag) {
        populating = true;
        try {
            currentTag = (tag == null) ? new Tag() : tag;
            boolean isExisting = currentTag.getId() != null;
            connectionBox.setItems(connectionRepository.findAll());
            profileBox.setItems(profileRepository.findAll());
            List<HierarchyNodeDto> hierarchyItems = hierarchyService.findAllDtos();
            hierarchyNodeBox.setItems(hierarchyItems);
            mqttHierarchyBox.setItems(hierarchyItems);
            simulationModeBox.setItems(SimulationMode.values());
            binder.setBean(currentTag);
            sourceTypeBox.setEnabled(true);
            sourceTypeBox.setReadOnly(isExisting);
            if (currentTag.getHierarchyNode() != null) {
                Long nodeId = currentTag.getHierarchyNode().getId();
                hierarchyNodeBox.setValue(hierarchyItems.stream()
                        .filter(d -> d.id().equals(nodeId)).findFirst().orElse(null));
            } else {
                hierarchyNodeBox.clear();
            }
            mqttTopicOverrideField.setValue(currentTag.getMqttTopicOverride() != null
                    ? currentTag.getMqttTopicOverride() : "");
            TagAttributesConfig cfg = TagAttributesConfig.parse(currentTag.getAttributes());
            alarmEnabledCheckbox.setValue(cfg.effectiveAlarmEnabled());
            highHighActiveCheckbox.setValue(Boolean.TRUE.equals(cfg.highHighActive()));
            highActiveCheckbox.setValue(Boolean.TRUE.equals(cfg.highActive()));
            lowLowActiveCheckbox.setValue(Boolean.TRUE.equals(cfg.lowLowActive()));
            lowActiveCheckbox.setValue(Boolean.TRUE.equals(cfg.lowActive()));
            highHighPresetField.setValue(cfg.highHighPreset());
            highPresetField.setValue(cfg.highPreset());
            lowLowPresetField.setValue(cfg.lowLowPreset());
            lowPresetField.setValue(cfg.lowPreset());
            pendingTuning.clear();
            for (String lvl : TagAttributesConfig.LEVELS) {
                pendingTuning.put(lvl, cfg.tuningOf(lvl));
            }
            scaleFactorField.setValue(cfg.scaleFactor());
            alarmOnScaledValueCheckbox.setValue(cfg.effectiveAlarmOnScaledValue());
            normalColorField.setValue(cfg.effectiveNormalColor());
            if (Boolean.TRUE.equals(cfg.highActive())) alarmBoolBox.setValue("Сработать при TRUE");
            else if (Boolean.TRUE.equals(cfg.lowActive())) alarmBoolBox.setValue("Сработать при FALSE");
            else alarmBoolBox.clear();
            simulatedCheckbox.setValue(Boolean.TRUE.equals(currentTag.getSimulated()));
            SimulationConfig scfg = SimulationConfig.parse(currentTag.getSimulationConfig());
            simulationModeBox.setValue(scfg.mode() != null ? scfg.mode() : SimulationMode.CONSTANT);
            simulationValueField.setValue(scfg.value() != null ? scfg.value() : "");
            simulationBoolBox.setValue(scfg.value() != null ? Boolean.parseBoolean(scfg.value()) : null);
            simulationMinField.setValue(scfg.min() != null ? scfg.min() : 0.0);
            simulationMaxField.setValue(scfg.max() != null ? scfg.max() : 100.0);
            simulationPeriodField.setValue(scfg.periodMs() != null ? scfg.periodMs() : 1000);
            simulationProbabilityField.setValue((int) scfg.effectiveProbability());
            simulationQualityModeBox.setValue(currentTag.getSimulationQualityMode() != null
                    ? currentTag.getSimulationQualityMode() : SimulationQualityMode.UNCERTAIN_SUBSTITUTED);
        } finally {
            populating = false;
        }
        refreshAllVisibility();
        setWidth("100%");
    }

    public void edit(Tag tag, OpcDaConnection presetConnection) {
        edit(tag);
        if ((tag == null || tag.getId() == null) && presetConnection != null) {
            connectionRepository.findById(presetConnection.getId()).ifPresent(connectionBox::setValue);
        }
    }

    // ==================== save ====================

    private void save() throws ValidationException {
        if (!binder.validate().isOk()) {
            Notification.show("Please fix validation errors", 3000, Notification.Position.MIDDLE);
            return;
        }
        boolean sim = Boolean.TRUE.equals(simulatedCheckbox.getValue());
        DataType type = dataTypeBox.getValue();
        if (sim && type == DataType.DATETIME) {
            Notification.show("Симуляция для DATETIME не поддерживается", 3000, Notification.Position.MIDDLE);
            return;
        }
        if (sim && type == DataType.BOOLEAN
                && simulationModeBox.getValue() == SimulationMode.CONSTANT
                && simulationBoolBox.getValue() == null) {
            Notification.show("Выберите значение TRUE/FALSE для константной симуляции",
                    3000, Notification.Position.MIDDLE);
            return;
        }
        if (sim && isNumeric(type) && simulationModeBox.getValue() != SimulationMode.CONSTANT) {
            Double min = simulationMinField.getValue(), max = simulationMaxField.getValue();
            if (min == null || max == null || min >= max) {
                Notification.show("Для RANDOM/RAMP укажите Min < Max", 3000, Notification.Position.MIDDLE);
                return;
            }
        }
        binder.writeBean(currentTag);
        String orderErr = validateAlarmOrder();
        if (orderErr != null) {
            refreshAlarmOrderValidation();
            Notification.show(orderErr, 4000, Notification.Position.MIDDLE);
            return;
        }
        currentTag.setSimulated(sim);
        if (sim) {
            currentTag.setSourceType(SourceType.DA);
            currentTag.setCalcVariables(null);
            String simValue = null;
            SimulationMode mode;
            Double min = null, max = null, prob = null;
            if (type == DataType.BOOLEAN) {
                mode = simulationModeBox.getValue() == SimulationMode.RANDOM
                        ? SimulationMode.RANDOM : SimulationMode.CONSTANT;
                if (mode == SimulationMode.CONSTANT) simValue = String.valueOf(simulationBoolBox.getValue());
                else prob = simulationProbabilityField.getValue() != null
                        ? simulationProbabilityField.getValue().doubleValue() : 50.0;
            } else if (type == DataType.STRING) {
                mode = SimulationMode.CONSTANT;
                simValue = simulationValueField.getValue();
            } else {
                mode = simulationModeBox.getValue() != null ? simulationModeBox.getValue() : SimulationMode.CONSTANT;
                if (mode == SimulationMode.CONSTANT) simValue = simulationValueField.getValue();
                else { min = simulationMinField.getValue(); max = simulationMaxField.getValue(); }
            }
            currentTag.setSimulationConfig(new SimulationConfig(mode, simValue, min, max,
                    simulationPeriodField.getValue() != null ? simulationPeriodField.getValue() : 1000,
                    prob).toJson());
            currentTag.setSimulationQualityMode(simulationQualityModeBox.getValue());
        } else {
            currentTag.setSimulationConfig(null);
        }
        if (currentTag.getSourceType() == SourceType.DA) {
            if (Boolean.TRUE.equals(currentTag.getUseDefaultValue())) {
                if (type == DataType.BOOLEAN) {
                    currentTag.setDefaultValue(defaultBoolBox.getValue() != null
                            ? String.valueOf(defaultBoolBox.getValue()) : null);
                }
            } else {
                currentTag.setDefaultValue(null);
            }
        } else {
            currentTag.setUseDefaultValue(false);
            currentTag.setDefaultValue(null);
            currentTag.setDefaultQualityMode(DefaultQualityMode.KEEP_ORIGINAL);
        }

        // ---- Алармы: 4 уровня, НЕзависимые HH/H и LL/L, tuning+цвет ----
        boolean alarmCapable = currentTag.getSourceType() == SourceType.DA
                && (isNumeric(type) || type == DataType.BOOLEAN);
        boolean alarmEnabled = Boolean.TRUE.equals(alarmEnabledCheckbox.getValue());
        boolean hasAlarmOrScale = alarmEnabled || hasAlarmInput() || scaleFactorField.getValue() != null;
        if (alarmCapable && hasAlarmOrScale) {
            Boolean alarmOnScaled = alarmOnScaledValueCheckbox.getValue() ? null : Boolean.FALSE;
            String nc = normalColorField.getValue();
            TagAttributesConfig prev = TagAttributesConfig.parse(currentTag.getAttributes());
            boolean hh = Boolean.TRUE.equals(highHighActiveCheckbox.getValue());
            boolean h  = Boolean.TRUE.equals(highActiveCheckbox.getValue());   // без подавления
            boolean ll = Boolean.TRUE.equals(lowLowActiveCheckbox.getValue());
            boolean l  = Boolean.TRUE.equals(lowActiveCheckbox.getValue());    // без подавления
            if (type == DataType.BOOLEAN) {
                String trigger = alarmBoolBox.getValue();
                hh = false; ll = false;
                h = "Сработать при TRUE".equals(trigger);
                l = "Сработать при FALSE".equals(trigger);
                currentTag.setAttributes(new TagAttributesConfig(
                        h ? 1.0 : null, h ? Boolean.TRUE : null,
                        l ? 0.0 : null, l ? Boolean.TRUE : null,
                        null, null, null, null,
                        scaleFactorField.getValue(), alarmOnScaled, null, null, nc,
                        alarmEnabled)
                        .withTuning(new java.util.HashMap<>(pendingTuning))
                        .withEuRange(prev.euHigh(), prev.euLow()).toJson());
            } else {
                currentTag.setAttributes(new TagAttributesConfig(
                        highPresetField.getValue(), h ? Boolean.TRUE : null,
                        lowPresetField.getValue(), l ? Boolean.TRUE : null,
                        highHighPresetField.getValue(), hh ? Boolean.TRUE : null,
                        lowLowPresetField.getValue(), ll ? Boolean.TRUE : null,
                        scaleFactorField.getValue(), alarmOnScaled, null, null, nc,
                        alarmEnabled)
                        .withTuning(new java.util.HashMap<>(pendingTuning))
                        .withEuRange(prev.euHigh(), prev.euLow()).toJson());
            }
        } else {
            currentTag.setAttributes(null);
        }

        if (mqttTopicOverrideField.getValue() == null || mqttTopicOverrideField.getValue().isBlank()) {
            currentTag.setMqttTopicAutoGenerated(true);
            currentTag.setMqttTopicOverride(null);
        } else {
            currentTag.setMqttTopicOverride(mqttTopicOverrideField.getValue().trim());
        }
        if (!isNumeric(type)) currentTag.setMqttDeadband(null);
        if (currentTag.getId() == null && tagService.existsByName(currentTag.getName())) {
            Notification.show("Tag name must be unique", 3000, Notification.Position.MIDDLE);
            return;
        }
        HierarchyNodeDto selected = hierarchyNodeBox.getValue();
        currentTag.setHierarchyNode(selected != null
                ? hierarchyService.findById(selected.id()).orElse(null) : null);
        if (currentTag.getSourceType() != SourceType.CALC) currentTag.setCalcVariables(null);
        tagService.save(currentTag);
        detachFromParent();
        if (onSaveCallback != null) onSaveCallback.run();
        Notification.show("Tag saved", 2000, Notification.Position.BOTTOM_END);
    }
    /** п.3.4: живая валидация порядка уставок HH > H > LL > L. */
    private void installAlarmOrderGuards() {
        for (NumberField f : List.of(highHighPresetField, highPresetField,
                lowLowPresetField, lowPresetField)) {
            f.addValueChangeListener(e -> refreshAlarmOrderValidation());
        }
        for (Checkbox c : List.of(highHighActiveCheckbox, highActiveCheckbox,
                lowLowActiveCheckbox, lowActiveCheckbox)) {
            c.addValueChangeListener(e -> refreshAlarmOrderValidation());
        }
    }

    /** Порядок рангов: HH=3, H=2, LL=1, L=0; для любых двух включённых
     *  уровней старший обязан быть строго больше младшего. */
    private String validateAlarmOrder() {
        record Lv(int rank, Double v, NumberField f) {}
        List<Lv> on = new java.util.ArrayList<>();
        if (Boolean.TRUE.equals(highHighActiveCheckbox.getValue()) && highHighPresetField.getValue() != null)
            on.add(new Lv(3, highHighPresetField.getValue(), highHighPresetField));
        if (Boolean.TRUE.equals(highActiveCheckbox.getValue()) && highPresetField.getValue() != null)
            on.add(new Lv(2, highPresetField.getValue(), highPresetField));
        if (Boolean.TRUE.equals(lowLowActiveCheckbox.getValue()) && lowLowPresetField.getValue() != null)
            on.add(new Lv(1, lowLowPresetField.getValue(), lowLowPresetField));
        if (Boolean.TRUE.equals(lowActiveCheckbox.getValue()) && lowPresetField.getValue() != null)
            on.add(new Lv(0, lowPresetField.getValue(), lowPresetField));
        for (int i = 0; i < on.size(); i++) {
            for (int j = i + 1; j < on.size(); j++) {
                Lv a = on.get(i), b = on.get(j);
                Lv hi = a.rank() > b.rank() ? a : b;
                Lv lo = a.rank() > b.rank() ? b : a;
                if (hi.v() <= lo.v()) {
                    return "Уставки обязаны идти строго по порядку HH > H > LL > L: "
                            + hi.f().getLabel() + " должен быть больше " + lo.f().getLabel();
                }
            }
        }
        return null;
    }

    private void refreshAlarmOrderValidation() {
        String err = validateAlarmOrder();
        for (NumberField f : List.of(highHighPresetField, highPresetField,
                lowLowPresetField, lowPresetField)) {
            f.setInvalid(err != null);
            f.setErrorMessage(err);
        }
    }
}