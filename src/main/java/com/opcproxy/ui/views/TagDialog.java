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
import com.opcproxy.ui.components.ColorSelect;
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

/**
 * Диалог создания/редактирования тега (DA и CALC), встраивается в панель деталей.
 *
 * <p>Мини-ТЗ:
 * <ul>
 *   <li>п.2: цвета High/Low/Норма рядом с уставками ({@link ColorSelect});</li>
 *   <li>п.3: guard {@code populating} — программное заполнение формы НЕ запускает
 *       listener'ы; Source Type никогда не очищается (нет setItems после ctor,
 *       readOnly вместо disabled);</li>
 *   <li>п.4: Boolean-симуляция = CONSTANT (ComboBox true/false) + RANDOM (период);</li>
 *   <li>п.5: MQTT Deadband — скрыт для BOOLEAN/STRING/DATETIME, целый шаг для
 *       целых типов, дробный для FLOAT/DOUBLE;</li>
 *   <li>Boolean Default — ComboBox true/false; сохранённое defaultValue не стирается.</li>
 * </ul>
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

    /** MINI-ТЗ п.3: во время программного заполнения формы listener'ы молчат. */
    private boolean populating = false;

    // ---------- контейнеры ----------
    private HorizontalLayout defaultValueContainer;
    private VerticalLayout alarmNumericContainer;
    private HorizontalLayout alarmBooleanContainer;
    private HorizontalLayout alarmSharedRow;

    // ---------- Boolean-поля ----------
    private final ComboBox<Boolean> defaultBoolBox = new ComboBox<>("Значение при Bad/Uncertain");
    private final ComboBox<Boolean> simulationBoolBox = new ComboBox<>("Значение (CONSTANT)");
    private final ComboBox<String> alarmBoolBox = new ComboBox<>("Срабатывание аларма");

    // ---------- алармы / масштаб ----------
    private final NumberField highPresetField = new NumberField("High preset");
    private final Checkbox highActiveCheckbox = new Checkbox("High active");
    private final NumberField lowPresetField = new NumberField("Low preset");
    private final Checkbox lowActiveCheckbox = new Checkbox("Low active");
    private final NumberField scaleFactorField = new NumberField("Scale factor");
    private final Checkbox alarmOnScaledValueCheckbox =
            new Checkbox("Алармы на масштабированном значении (EU)");
    private final ColorSelect highColorSelect = new ColorSelect("Цвет High");
    private final ColorSelect lowColorSelect = new ColorSelect("Цвет Low");
    private final ColorSelect normalColorSelect = new ColorSelect("Цвет нормы");

    // ---------- основные ----------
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

    // ---------- симуляция ----------
    private final Checkbox simulatedCheckbox = new Checkbox("Имитация значения");
    private final ComboBox<SimulationMode> simulationModeBox = new ComboBox<>("Режим симуляции");
    private final TextField simulationValueField = new TextField("Значение (CONSTANT)");
    private final NumberField simulationMinField = new NumberField("Min (RANDOM / RAMP)");
    private final NumberField simulationMaxField = new NumberField("Max (RANDOM / RAMP)");
    private final IntegerField simulationPeriodField = new IntegerField("Период, мс");
    private final ComboBox<SimulationQualityMode> simulationQualityModeBox =
            new ComboBox<>("Режим качества");

    // ---------- MQTT ----------
    private final TextField mqttTopicOverrideField = new TextField("MQTT topic override");
    private final ComboBox<HierarchyNodeDto> mqttHierarchyBox =
            new ComboBox<>("Иерархия для топика");

    // ---------- tabs ----------
    private final Tabs tabs = new Tabs();
    private Tab tabBasic, tabSource, tabType, tabUa, tabMqtt, tabDefault, tabAlarm, tabSimulation;

    private final HorizontalLayout calcVarsToolbar = new HorizontalLayout();
    private final Button editCalcVarsButton = new Button("Редактировать переменные", new Icon(VaadinIcon.EDIT));
    private final Button clearCalcVarsButton = new Button("Очистить все", new Icon(VaadinIcon.TRASH));

    private final Binder<Tag> binder = new Binder<>(Tag.class);
    private Tag currentTag;

    // =====================================================================
    public TagDialog(TagService tagService,
                     OpcDaConnectionRepository connectionRepository,
                     Runnable onSaveCallback,
                     IntervalProfileRepository profileRepository,
                     HierarchyService hierarchyService) {
        this(tagService, connectionRepository, null, onSaveCallback, profileRepository, hierarchyService);
    }

    public TagDialog(TagService tagService,
                     OpcDaConnectionRepository connectionRepository,
                     CalcDependencyValidator calcValidator,
                     Runnable onSaveCallback,
                     IntervalProfileRepository profileRepository,
                     HierarchyService hierarchyService) {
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
    }

    public void setOnCancelCallback(Runnable onCancelCallback) {
        this.onCancelCallback = onCancelCallback;
    }

    // =====================================================================
    // Настройка полей
    // =====================================================================
    private void configureFields() {
        UiFormUtils.setupTextField(nameField, "Tag Name", null, false);
        nameField.setRequired(true);

        UiFormUtils.setupComboBox(sourceTypeBox, "Source Type", "Тип источника данных (DA или CALC)");
        // MINI-ТЗ п.3: items задаются ОДИН РАЗ. Никогда не пересоздаются —
        // setItems() очищает value, что и стирало Source Type.
        sourceTypeBox.setItems(SourceType.DA, SourceType.CALC);
        sourceTypeBox.setRequired(true);
        sourceTypeBox.addValueChangeListener(e -> {
            if (populating) return;
            if (Boolean.TRUE.equals(simulatedCheckbox.getValue()) && e.getValue() == SourceType.CALC) {
                sourceTypeBox.setValue(SourceType.DA);
                Notification.show("Имитация доступна только для DA тегов", 3000,
                        Notification.Position.MIDDLE);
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

        // ---------- MQTT ----------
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
            String currentTopic = mqttTopicOverrideField.getValue();
            boolean isAutoGen = currentTag == null
                    || Boolean.TRUE.equals(currentTag.getMqttTopicAutoGenerated());
            if (currentTopic == null || currentTopic.isBlank() || isAutoGen) {
                fillTopicFromHierarchy();
            } else {
                ConfirmDialog confirm = new ConfirmDialog();
                confirm.setHeader("Заменить MQTT топик?");
                confirm.setText("Топик уже заполнен вручную. Заменить его?");
                confirm.setConfirmText("Заменить");
                confirm.setCancelText("Оставить");
                confirm.setCancelable(true);
                confirm.addConfirmListener(ev -> fillTopicFromHierarchy());
                confirm.open();
            }
        });

        // ---------- Default ----------
        UiFormUtils.setupCheckbox(useDefaultValueCheckbox,
                "Значение по умолчанию при Bad/Uncertain", null);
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

        // ---------- Алармы ----------
        UiFormUtils.setupNumberField(highPresetField, "High preset", null, false);
        UiFormUtils.setupCheckbox(highActiveCheckbox, "High active", null);
        UiFormUtils.setupNumberField(lowPresetField, "Low preset", null, false);
        UiFormUtils.setupCheckbox(lowActiveCheckbox, "Low active", null);
        UiFormUtils.setupNumberField(scaleFactorField, "Scale factor", null, false);
        UiFormUtils.setupCheckbox(alarmOnScaledValueCheckbox,
                "Алармы на масштабированном значении", null);
        alarmBoolBox.setItems("Сработать при TRUE", "Сработать при FALSE");
        alarmBoolBox.setWidthFull();
        alarmBoolBox.setClearButtonVisible(true);

        Runnable refreshAlarmOrderState = () -> {
            if (populating) return;
            boolean relevant = scaleFactorField.getValue() != null
                    && (highPresetField.getValue() != null || lowPresetField.getValue() != null
                    || alarmBoolBox.getValue() != null);
            alarmOnScaledValueCheckbox.setEnabled(relevant);
            if (!relevant) alarmOnScaledValueCheckbox.setValue(true);
        };
        highPresetField.addValueChangeListener(e -> refreshAlarmOrderState.run());
        lowPresetField.addValueChangeListener(e -> refreshAlarmOrderState.run());
        scaleFactorField.addValueChangeListener(e -> refreshAlarmOrderState.run());
        alarmBoolBox.addValueChangeListener(e -> refreshAlarmOrderState.run());

        // ---------- Симуляция ----------
        UiFormUtils.setupCheckbox(simulatedCheckbox, "Имитация значения",
                "Значение подменяется симулятором. DA-опрос продолжается.");
        simulatedCheckbox.addValueChangeListener(e -> {
            if (populating) return;
            applySimulatedState(Boolean.TRUE.equals(e.getValue()));
        });

        UiFormUtils.setupComboBox(simulationModeBox, "Режим симуляции", null);
        simulationModeBox.setItems(SimulationMode.values());   // ← ДОБАВИТЬ: стартовый набор items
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

    // =====================================================================
    // Тип данных → все зависимые вкладки
    // =====================================================================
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

    /** MINI-ТЗ п.5: deadband по типу данных. */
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

    /** MINI-ТЗ п.4: наборы режимов симуляции по типу. */
    private void updateSimulationForType() {
        DataType t = dataTypeBox.getValue();
        List<SimulationMode> modes;
        if (t == DataType.BOOLEAN)      modes = List.of(SimulationMode.CONSTANT, SimulationMode.RANDOM);
        else if (t == DataType.STRING)  modes = List.of(SimulationMode.CONSTANT);
        else if (t == DataType.DATETIME || t == null) modes = List.of();
        else                            modes = List.of(SimulationMode.CONSTANT, SimulationMode.RANDOM, SimulationMode.RAMP);

        SimulationMode cur = simulationModeBox.getValue();
        populating = true;                 // setItems очищает value — восстанавливаем без побочных эффектов
        try {
            simulationModeBox.setItems(modes);
            simulationModeBox.setValue(modes.contains(cur) ? cur
                    : (modes.isEmpty() ? null : SimulationMode.CONSTANT));
        } finally {
            populating = false;
        }
        simulationModeBox.setEnabled(modes.size() > 1);
        updateSimulationFieldVisibility();
    }

    private void updateSimulationFieldVisibility() {
        DataType t = dataTypeBox.getValue();
        SimulationMode m = simulationModeBox.getValue();
        boolean bool = t == DataType.BOOLEAN;
        boolean str = t == DataType.STRING;
        datetimeHide:
        {
            if (t == DataType.DATETIME || t == null) {
                simulationModeBox.setVisible(false);
                simulationValueField.setVisible(false);
                simulationBoolBox.setVisible(false);
                simulationMinField.setVisible(false);
                simulationMaxField.setVisible(false);
                simulationPeriodField.setVisible(false);
                simulationQualityModeBox.setVisible(false);
                break datetimeHide;
            }
            simulationModeBox.setVisible(true);
            simulationQualityModeBox.setVisible(true);
            simulationBoolBox.setVisible(bool && m == SimulationMode.CONSTANT);
            simulationValueField.setVisible((isNumeric(t) || str) && m == SimulationMode.CONSTANT);
            boolean range = isNumeric(t) && (m == SimulationMode.RANDOM || m == SimulationMode.RAMP);
            simulationMinField.setVisible(range);
            simulationMaxField.setVisible(range);
            // Период нужен для RANDOM/RAMP (в т.ч. Boolean RANDOM — п.4)
            simulationPeriodField.setVisible(m == SimulationMode.RANDOM || m == SimulationMode.RAMP);
        }
    }

    private void updateAlarmContainers() {
        DataType t = dataTypeBox.getValue();
        boolean da = sourceTypeBox.getValue() == SourceType.DA;
        boolean numeric = isNumeric(t);
        boolean bool = t == DataType.BOOLEAN;
        if (alarmNumericContainer != null) alarmNumericContainer.setVisible(da && numeric);
        if (alarmBooleanContainer != null) alarmBooleanContainer.setVisible(da && bool);
        if (alarmSharedRow != null) alarmSharedRow.setVisible(da && (numeric || bool));
        if (tabAlarm != null) tabAlarm.setEnabled(da && (numeric || bool));
    }

    /** Перестройка Default-поля под тип. Сохранённое значение НЕ стирается. */
    private void updateDefaultComponent() {
        if (defaultValueContainer == null) return;
        defaultValueContainer.removeAll();
        DataType type = dataTypeBox.getValue();
        if (type == null) return;

        String currentVal = currentTag != null ? currentTag.getDefaultValue() : null;

        if (type == DataType.BOOLEAN) {
            populating = true;
            try {
                defaultBoolBox.setValue(currentVal != null ? Boolean.parseBoolean(currentVal) : null);
            } finally { populating = false; }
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
                        currentTag.setDefaultValue(e.getValue() != null
                                ? String.valueOf(e.getValue().longValue()) : null);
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
        boolean show = sourceTypeBox.getValue() == SourceType.DA
                && !Boolean.TRUE.equals(simulatedCheckbox.getValue())
                && Boolean.TRUE.equals(useDefaultValueCheckbox.getValue());
        if (defaultValueContainer != null) {
            defaultValueContainer.setVisible(show);
            if (show) updateDefaultComponent();
        }
        if (defaultQualityModeBox != null) defaultQualityModeBox.setVisible(show);
    }

    // =====================================================================
    // Видимость по Source Type + симуляция (MINI-ТЗ п.3)
    // =====================================================================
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

        useDefaultValueCheckbox.setVisible(isDA && !sim);
        if (tabDefault != null) tabDefault.setEnabled(isDA && !sim);
        updateDefaultVisibility();
        updateAlarmContainers();
    }

    /**
     * MINI-ТЗ п.3: единственный переход, который здесь разрешён — CALC→DA
     * (с уведомлением). Source Type НИКОГДА не очищается; вкладка «Симуляция»
     * включается вместе с галочкой.
     */
    private void applySimulatedState(boolean sim) {
        if (sim && sourceTypeBox.getValue() == SourceType.CALC) {
            sourceTypeBox.setValue(SourceType.DA);
            if (currentTag != null) currentTag.setSourceType(SourceType.DA);
            Notification.show("Имитация доступна только для DA — Source Type переключён на DA",
                    3000, Notification.Position.MIDDLE);
        }
        if (sim && Boolean.TRUE.equals(useDefaultValueCheckbox.getValue())) {
            useDefaultValueCheckbox.setValue(false);   // симуляция и подмена взаимоисключающи
        }
        boolean isCalc = sourceTypeBox.getValue() == SourceType.CALC;
        if (tabSimulation != null) tabSimulation.setEnabled(sim && !isCalc);
        updateFieldVisibility(sourceTypeBox.getValue());
        updateSimulationFieldVisibility();
    }

    /** Полная синхронизация UI после программного заполнения. */
    private void refreshAllVisibility() {
        // страховка п.3: значение Source Type всегда восстановлено из entity
        if (sourceTypeBox.getValue() == null && currentTag != null && currentTag.getSourceType() != null) {
            sourceTypeBox.setValue(currentTag.getSourceType());
        }
        updateFieldVisibility(sourceTypeBox.getValue());
        onDataTypeChanged();
        applySimulatedState(Boolean.TRUE.equals(simulatedCheckbox.getValue()));
        updateMqttDeadband();
    }

    // =====================================================================
    // Binder
    // =====================================================================
    private void configureBinder() {
        binder.forField(nameField)
                .withValidator(new StringLengthValidator("Name must be 1-255 characters", 1, 255))
                .bind(Tag::getName, Tag::setName);
        binder.forField(sourceTypeBox)
                .withValidator(v -> v != null, "Выберите тип источника")
                .bind(Tag::getSourceType, Tag::setSourceType);
        binder.forField(connectionBox)
                .withValidator(this::validateConnectionForDA)
                .bind(Tag::getConnection, Tag::setConnection);
        binder.forField(sourceItemIdField)
                .withValidator(this::validateItemIdForDA)
                .bind(Tag::getSourceItemId, Tag::setSourceItemId);
        binder.forField(expressionArea)
                .withValidator(this::validateExpression)
                .bind(Tag::getExpression, Tag::setExpression);
        binder.forField(profileBox).bind(Tag::getIntervalProfile, Tag::setIntervalProfile);
        binder.bind(useDefaultValueCheckbox, Tag::getUseDefaultValue, Tag::setUseDefaultValue);
        binder.bind(defaultQualityModeBox, Tag::getDefaultQualityMode, Tag::setDefaultQualityMode);
        binder.forField(calcVariablesArea)
                .withValidator(this::validateCalcVariables)
                .bind(Tag::getCalcVariables, Tag::setCalcVariables);
        binder.forField(dataTypeBox)
                .withValidator(v -> v != null, "Выберите тип данных")
                .bind(Tag::getDataType, Tag::setDataType);
        binder.forField(readModeBox).bind(Tag::getReadMode, Tag::setReadMode);
        binder.forField(refreshPeriodField)
                .withConverter(v -> v == null ? 1000 : v, v -> v)
                .bind(Tag::getRefreshPeriodMs, Tag::setRefreshPeriodMs);
        binder.forField(uaSamplingIntervalField)
                .withConverter(v -> (v == null || v <= 0) ? null : v, v -> v == null ? 0 : v)
                .bind(Tag::getUaSamplingIntervalMs, Tag::setUaSamplingIntervalMs);
        binder.forField(mqttDeadbandField)
                .withConverter(new com.vaadin.flow.data.converter.Converter<Double, Float>() {
                    @Override
                    public com.vaadin.flow.data.binder.Result<Float> convertToModel(Double value, ValueContext ctx) {
                        if (value == null) return com.vaadin.flow.data.binder.Result.ok(null);
                        // MINI-ТЗ п.5: целые типы — целый deadband
                        if (isIntegral(dataTypeBox.getValue()))
                            return com.vaadin.flow.data.binder.Result.ok((float) Math.round(value));
                        return com.vaadin.flow.data.binder.Result.ok(
                                (float) (Math.round(value * 1000.0) / 1000.0));
                    }
                    @Override
                    public Double convertToPresentation(Float value, ValueContext ctx) {
                        return value == null ? null : value.doubleValue();
                    }
                })
                .withValidator(d -> d == null || d >= 0.0f, "Число должно быть >= 0")
                .withValidator(d -> d == null || !isIntegral(dataTypeBox.getValue())
                                || d == Math.floor(d),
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
        return result.ok() ? ValidationResult.ok()
                : ValidationResult.error(String.join("; ", result.errors()));
    }

    // =====================================================================
    // Layout
    // =====================================================================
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
                profileBox, hierarchyNodeBox));

        VerticalLayout tabMqttContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                publishMqttCheckbox, mqttDeadbandField, mqttHierarchyBox, mqttTopicOverrideField,
                new Button("Заполнить из иерархии", e -> fillTopicFromHierarchy())));

        VerticalLayout tabDefaultContent = UiFormUtils.setupVerticalLayout(new VerticalLayout(
                useDefaultValueCheckbox, defaultValueContainer, defaultQualityModeBox));

        // ---- Алармы: цвета рядом с уставками (мини-ТЗ п.2) ----
        HorizontalLayout highRow = UiFormUtils.setupHorizontalRow(
                highPresetField, highActiveCheckbox, highColorSelect);
        HorizontalLayout lowRow = UiFormUtils.setupHorizontalRow(
                lowPresetField, lowActiveCheckbox, lowColorSelect);
        alarmNumericContainer = new VerticalLayout(highRow, lowRow);
        alarmNumericContainer.setPadding(false);
        alarmNumericContainer.setSpacing(true);
        alarmNumericContainer.setWidthFull();

        alarmBooleanContainer = new HorizontalLayout(alarmBoolBox);
        alarmBooleanContainer.setWidthFull();
        alarmBooleanContainer.setVisible(false);

        // Общий ряд: Scale (доступен и Boolean — по мини-ТЗ), цвет нормы, порядок chain
        alarmSharedRow = UiFormUtils.setupHorizontalRow(
                scaleFactorField, normalColorSelect, alarmOnScaledValueCheckbox);

        VerticalLayout tabAlarmContent = new VerticalLayout(
                new H4("Алармы и масштабирование"),
                alarmNumericContainer, alarmBooleanContainer, alarmSharedRow);
        tabAlarmContent.setPadding(false);

        HorizontalLayout simMinMaxRow = UiFormUtils.setupHorizontalRow(
                simulationMinField, simulationMaxField);
        VerticalLayout tabSimContent = new VerticalLayout(
                simulationModeBox, simulationValueField, simulationBoolBox,
                simMinMaxRow, simulationPeriodField, simulationQualityModeBox);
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
        if (mqttHierarchyBox.getValue() == null) return;
        String tagName = nameField.getValue();
        if (tagName == null || tagName.isBlank()) return;
        mqttTopicOverrideField.setValue("gateway/default/"
                + mqttHierarchyBox.getValue().pathByNode() + "/" + tagName);
        if (currentTag != null) currentTag.setMqttTopicAutoGenerated(true);
    }

    private void openCalcVariablesDialog() {
        if (currentTag == null) return;
        new CalcVariablesEditDialog(currentTag, tagService.findAllNames(), updatedJson -> {
            calcVariablesArea.setValue(updatedJson != null ? updatedJson : "");
            currentTag.setCalcVariables(calcVariablesArea.getValue());
            binder.validate();
        }).open();
    }

    // =====================================================================
    // edit()
    // =====================================================================
    public void edit(Tag tag) {
        populating = true;
        try {
            currentTag = (tag == null) ? new Tag() : tag;
            boolean isExisting = currentTag.getId() != null;

            // ===== ШАГ 1: items ВСЕХ ComboBox — ДО любых setValue / binder.setBean =====
            // setItems() сбрасывает value, поэтому обновляем списки ПЕРВЫМИ.
            // Фикс IllegalStateException "Cannot set a value for a ComboBox without items"
            // + защита от устаревших списков (узлы/подключения/профили, созданные
            // после конструирования диалога).
            connectionBox.setItems(connectionRepository.findAll());
            profileBox.setItems(profileRepository.findAll());
            List<HierarchyNodeDto> hierarchyItems = hierarchyService.findAllDtos();
            hierarchyNodeBox.setItems(hierarchyItems);
            mqttHierarchyBox.setItems(hierarchyItems);
            // Полный набор режимов; сужение по типу данных выполнит
            // refreshAllVisibility() -> updateSimulationForType() ПОСЛЕ заполнения.
            simulationModeBox.setItems(SimulationMode.values());

            // ===== ШАГ 2: bean -> поля =====
            binder.setBean(currentTag);

            // readOnly (не disabled!) — значение видно и никогда не теряется (п.3 мини-ТЗ)
            sourceTypeBox.setEnabled(true);
            sourceTypeBox.setReadOnly(isExisting);

            // ===== ШАГ 3: иерархия — ищем в уже загруженном списке =====
            if (currentTag.getHierarchyNode() != null) {
                Long nodeId = currentTag.getHierarchyNode().getId();
                hierarchyNodeBox.setValue(hierarchyItems.stream()
                        .filter(d -> d.id().equals(nodeId))
                        .findFirst().orElse(null));
            } else {
                hierarchyNodeBox.clear();
            }

            // MQTT topic
            mqttTopicOverrideField.setValue(currentTag.getMqttTopicOverride() != null
                    ? currentTag.getMqttTopicOverride() : "");

            // ===== Алармы + цвета =====
            TagAttributesConfig cfg = TagAttributesConfig.parse(currentTag.getAttributes());
            highPresetField.setValue(cfg.highPreset());
            highActiveCheckbox.setValue(Boolean.TRUE.equals(cfg.highActive()));
            lowPresetField.setValue(cfg.lowPreset());
            lowActiveCheckbox.setValue(Boolean.TRUE.equals(cfg.lowActive()));
            scaleFactorField.setValue(cfg.scaleFactor());
            alarmOnScaledValueCheckbox.setValue(cfg.effectiveAlarmOnScaledValue());
            highColorSelect.select(cfg.effectiveHighColor());
            lowColorSelect.select(cfg.effectiveLowColor());
            normalColorSelect.select(cfg.effectiveNormalColor());
            if (Boolean.TRUE.equals(cfg.highActive())) alarmBoolBox.setValue("Сработать при TRUE");
            else if (Boolean.TRUE.equals(cfg.lowActive())) alarmBoolBox.setValue("Сработать при FALSE");
            else alarmBoolBox.clear();

            // ===== Симуляция (items заданы на ШАГЕ 1 — setValue безопасен) =====
            simulatedCheckbox.setValue(Boolean.TRUE.equals(currentTag.getSimulated()));
            SimulationConfig scfg = SimulationConfig.parse(currentTag.getSimulationConfig());
            simulationModeBox.setValue(scfg.mode() != null ? scfg.mode() : SimulationMode.CONSTANT);
            simulationValueField.setValue(scfg.value() != null ? scfg.value() : "");
            simulationBoolBox.setValue(scfg.value() != null ? Boolean.parseBoolean(scfg.value()) : null);
            simulationMinField.setValue(scfg.min() != null ? scfg.min() : 0.0);
            simulationMaxField.setValue(scfg.max() != null ? scfg.max() : 100.0);
            simulationPeriodField.setValue(scfg.periodMs() != null ? scfg.periodMs() : 1000);
            simulationQualityModeBox.setValue(currentTag.getSimulationQualityMode() != null
                    ? currentTag.getSimulationQualityMode()
                    : SimulationQualityMode.UNCERTAIN_SUBSTITUTED);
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

    // =====================================================================
    // save()
    // =====================================================================
    private void save() throws ValidationException {
        if (!binder.validate().isOk()) {
            Notification.show("Please fix validation errors", 3000, Notification.Position.MIDDLE);
            return;
        }

        boolean sim = Boolean.TRUE.equals(simulatedCheckbox.getValue());
        DataType type = dataTypeBox.getValue();

        // ---- валидация симуляции (п.4) ----
        if (sim) {
            if (type == DataType.BOOLEAN
                    && simulationModeBox.getValue() == SimulationMode.CONSTANT
                    && simulationBoolBox.getValue() == null) {
                Notification.show("Выберите значение TRUE/FALSE для константной симуляции",
                        3000, Notification.Position.MIDDLE);
                return;
            }
            if (isNumeric(type) && simulationModeBox.getValue() != SimulationMode.CONSTANT) {
                Double min = simulationMinField.getValue();
                Double max = simulationMaxField.getValue();
                if (min == null || max == null || min >= max) {
                    Notification.show("Для RANDOM/RAMP укажите Min < Max", 3000,
                            Notification.Position.MIDDLE);
                    return;
                }
            }
        }

        binder.writeBean(currentTag);

        // ---- симуляция ----
        currentTag.setSimulated(sim);
        if (sim) {
            currentTag.setSourceType(SourceType.DA);
            currentTag.setCalcVariables(null);
            String simValue = null;
            SimulationMode mode;
            Double min = null, max = null;
            if (type == DataType.BOOLEAN) {
                mode = simulationModeBox.getValue() == SimulationMode.RANDOM
                        ? SimulationMode.RANDOM : SimulationMode.CONSTANT;
                if (mode == SimulationMode.CONSTANT)
                    simValue = String.valueOf(simulationBoolBox.getValue());
            } else if (type == DataType.STRING) {
                mode = SimulationMode.CONSTANT;
                simValue = simulationValueField.getValue();
            } else {
                mode = simulationModeBox.getValue() != null
                        ? simulationModeBox.getValue() : SimulationMode.CONSTANT;
                if (mode == SimulationMode.CONSTANT) simValue = simulationValueField.getValue();
                else { min = simulationMinField.getValue(); max = simulationMaxField.getValue(); }
            }
            currentTag.setSimulationConfig(new SimulationConfig(mode, simValue, min, max,
                    simulationPeriodField.getValue() != null ? simulationPeriodField.getValue() : 1000
            ).toJson());
            currentTag.setSimulationQualityMode(simulationQualityModeBox.getValue());
        } else {
            currentTag.setSimulationConfig(null);
        }

        // ---- MQTT topic ----
        if (mqttTopicOverrideField.getValue() == null || mqttTopicOverrideField.getValue().isBlank()) {
            currentTag.setMqttTopicAutoGenerated(true);
            currentTag.setMqttTopicOverride(null);
        } else {
            currentTag.setMqttTopicOverride(mqttTopicOverrideField.getValue().trim());
        }

        // ---- MQTT deadband (п.5): нечисловые типы — null ----
        if (!isNumeric(type)) currentTag.setMqttDeadband(null);

        // ---- уникальность имени ----
        if (currentTag.getId() == null && tagService.existsByName(currentTag.getName())) {
            Notification.show("Tag name must be unique", 3000, Notification.Position.MIDDLE);
            return;
        }

        // ---- иерархия ----
        HierarchyNodeDto selected = hierarchyNodeBox.getValue();
        currentTag.setHierarchyNode(selected != null
                ? hierarchyService.findById(selected.id()).orElse(null) : null);

        // ---- алармы / масштаб / цвета (п.2) ----
        if (currentTag.getSourceType() == SourceType.DA && (isNumeric(type) || type == DataType.BOOLEAN)) {
            Boolean alarmOnScaled = alarmOnScaledValueCheckbox.getValue() ? null : Boolean.FALSE;
            String hc = highColorSelect.getValue();
            String lc = lowColorSelect.getValue();
            String nc = normalColorSelect.getValue();
            if (type == DataType.BOOLEAN) {
                String trigger = alarmBoolBox.getValue();
                TagAttributesConfig cfg = new TagAttributesConfig(
                        "Сработать при TRUE".equals(trigger) ? 1.0 : null,
                        "Сработать при TRUE".equals(trigger) ? Boolean.TRUE : null,
                        "Сработать при FALSE".equals(trigger) ? 0.0 : null,
                        "Сработать при FALSE".equals(trigger) ? Boolean.TRUE : null,
                        null, null, null, null,
                        scaleFactorField.getValue(),          // Scale доступен Boolean (мини-ТЗ)
                        alarmOnScaled, hc, lc, nc);
                currentTag.setAttributes(cfg.toJson());
            } else {
                TagAttributesConfig cfg = new TagAttributesConfig(
                        highPresetField.getValue(),
                        Boolean.TRUE.equals(highActiveCheckbox.getValue()) ? Boolean.TRUE : null,
                        lowPresetField.getValue(),
                        Boolean.TRUE.equals(lowActiveCheckbox.getValue()) ? Boolean.TRUE : null,
                        null, null, null, null,
                        scaleFactorField.getValue(),
                        alarmOnScaled, hc, lc, nc);
                currentTag.setAttributes(cfg.toJson());
            }
        } else {
            currentTag.setAttributes(null);
        }

        // ---- CALC-переменные ----
        if (currentTag.getSourceType() != SourceType.CALC || sim) {
            if (currentTag.getSourceType() != SourceType.CALC) currentTag.setCalcVariables(null);
        }

        // ---- Default для Boolean ----
        if (type == DataType.BOOLEAN) {
            currentTag.setDefaultValue(Boolean.TRUE.equals(currentTag.getUseDefaultValue())
                    && defaultBoolBox.getValue() != null
                    ? String.valueOf(defaultBoolBox.getValue()) : null);
        }

        tagService.save(currentTag);
        detachFromParent();
        if (onSaveCallback != null) onSaveCallback.run();
        Notification.show("Tag saved", 2000, Notification.Position.BOTTOM_END);
    }
}