package com.opcproxy.scada.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.persistence.audit.AuditContext;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.scada.event.ScadaScreenUpdatedEvent;
import com.opcproxy.scada.model.RuleConditionType;
import com.opcproxy.scada.model.ScadaScreen;
import com.opcproxy.scada.model.ScadaScreenDto;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeBindingRuleDto;
import com.opcproxy.scada.model.ShapeType;
import com.opcproxy.scada.repository.ScadaScreenRepository;
import com.opcproxy.ui.services.HierarchyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * CRUD мнемосхем: валидация, оптимистичная блокировка, аудит, событие.
 *
 * <p>Аудит: ScadaScreen — Auditable, строки CREATE/UPDATE/DELETE пишет
 * AuditInterceptor. Сервис задаёт correlationId + source на время операции,
 * чтобы строки одной правки группировались (AU-03). Методы AuditContext —
 * реальные одноаргументные setCorrelationId/setSource (не выдуманный
 * трёхаргументный set).
 *
 * <p>saveAndFlush, а не save: @Version инкрементируется на flush, который
 * при save() происходит уже ПОСЛЕ возврата из метода — DTO уходил бы со
 * старой версией, и следующее сохранение падало в ложный конфликт.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScadaScreenService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_\\-]{1,64}");
    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final int MAX_SHAPES = 2000;
    private static final int MAX_RULES = 64;

    private final ScadaScreenRepository repository;
    private final TagRepository tagRepository;
    private final HierarchyService hierarchyService;
    private final ScadaBackgroundStorage backgrounds;
    private final ApplicationEventPublisher eventPublisher;

    // ------------------------------------------------------------------
    // Чтение
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<ScadaScreen> all() {
        return repository.findAllByOrderBySortOrderAscCodeAsc();
    }

    @Transactional(readOnly = true)
    public Optional<ScadaScreenDto> byCode(String code) {
        return repository.findByCode(code).map(this::toDto);
    }

    /** DTO с разобраными фигурами; битый JSON не роняет экран — пустой список. */
    public ScadaScreenDto toDto(ScadaScreen e) {
        List<ScadaShapeDto> shapes = List.of();
        try {
            if (e.getShapesJson() != null && !e.getShapesJson().isBlank()) {
                shapes = JSON.readValue(e.getShapesJson(), new TypeReference<>() {
                });
            }
        } catch (Exception ex) {
            log.error("SCADA: shapes_json экрана '{}' не разобран: {}", e.getCode(), ex.getMessage());
        }
        return new ScadaScreenDto(e.getId(), e.getCode(), e.getTitle(), e.getSortOrder(),
                e.getWidth(), e.getHeight(), e.getBackgroundColor(), e.getBackgroundImage(),
                e.getVersion(), shapes, e.getBackgroundX(), e.getBackgroundY(),
                e.getBackgroundScale(), e.isBackgroundLocked());
    }

    // ------------------------------------------------------------------
    // Запись
    // ------------------------------------------------------------------

    /** Создать пустой экран (CRUD-диалог). */
    @Transactional
    public ScadaScreenDto create(String code, String title, int width, int height) {
        ScadaScreenDto dto = new ScadaScreenDto(null, code, title, nextSortOrder(),
                width, height, "#C0C0C0", null, 0L, List.of(), 0, 0, 1, true);
        return save(dto);
    }

    /**
     * Сохранить экран. Одна транзакция, один correlationId, событие после коммита.
     *
     * @throws IllegalArgumentException валидация не пройдена
     * @throws OptimisticLockingFailureException экран изменён другим редактором
     */
    @Transactional
    public ScadaScreenDto save(ScadaScreenDto dto) {
        List<String> errors = validate(dto);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }

        AuditContext.setCorrelationId("scada-save-" + UUID.randomUUID());
        AuditContext.setSource("UI");
        try {
            ScadaScreen entity;
            if (dto.id() != null) {
                entity = repository.findById(dto.id())
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Мнемосхема не найдена: id=" + dto.id()));
                if (entity.getVersion() != dto.version()) {
                    throw new OptimisticLockingFailureException(
                            "Мнемосхема «" + entity.getTitle() + "» изменена другим пользователем "
                                    + "(ваша версия " + dto.version()
                                    + ", в базе " + entity.getVersion()
                                    + "). Обновите экран и повторите правку.");
                }
                if (!entity.getCode().equals(dto.code())
                        && repository.existsByCode(dto.code())) {
                    throw new IllegalArgumentException("Код экрана уже занят: " + dto.code());
                }
            } else {
                if (repository.existsByCode(dto.code())) {
                    throw new IllegalArgumentException("Код экрана уже занят: " + dto.code());
                }
                entity = new ScadaScreen();
            }

            String previousImage = entity.getBackgroundImage();

            entity.setCode(dto.code());
            entity.setTitle(dto.title());
            entity.setSortOrder(dto.sortOrder());
            entity.setWidth(dto.width());
            entity.setHeight(dto.height());
            entity.setBackgroundColor(dto.backgroundColor());
            entity.setBackgroundImage(dto.backgroundImage());
            entity.setBackgroundX(dto.backgroundX());
            entity.setBackgroundY(dto.backgroundY());
            entity.setBackgroundScale(dto.backgroundScale());
            entity.setBackgroundLocked(dto.backgroundLocked());
            entity.setShapesJson(writeShapes(dto.shapes()));

            // saveAndFlush: версия в DTO обязана быть послесохранительной
            ScadaScreen saved = repository.saveAndFlush(entity);

            if (previousImage != null && !previousImage.equals(saved.getBackgroundImage())) {
                backgrounds.delete(previousImage);
            }

            eventPublisher.publishEvent(new ScadaScreenUpdatedEvent(
                    saved.getCode(), false, saved.getVersion()));
            log.info("SCADA: экран '{}' сохранён, фигур={}, версия={}",
                    saved.getCode(), dto.shapes().size(), saved.getVersion());
            return toDto(saved);
        } finally {
            AuditContext.clear();
        }
    }

    @Transactional
    public void delete(Long id) {
        ScadaScreen e = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Мнемосхема не найдена: id=" + id));
        AuditContext.setCorrelationId("scada-delete-" + UUID.randomUUID());
        AuditContext.setSource("UI");
        try {
            String code = e.getCode();
            String image = e.getBackgroundImage();
            repository.delete(e);
            repository.flush();
            if (image != null) {
                backgrounds.delete(image);
            }
            eventPublisher.publishEvent(new ScadaScreenUpdatedEvent(code, true, 0L));
            log.info("SCADA: экран '{}' удалён", code);
        } finally {
            AuditContext.clear();
        }
    }

    private int nextSortOrder() {
        return all().stream().mapToInt(ScadaScreen::getSortOrder).max().orElse(0) + 10;
    }

    private String writeShapes(List<ScadaShapeDto> shapes) {
        try {
            return JSON.writeValueAsString(shapes == null ? List.of() : shapes);
        } catch (Exception e) {
            throw new IllegalArgumentException("Фигуры не сериализуются: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // Валидация (A8) и отчёт битых привязок (A9)
    // ------------------------------------------------------------------

    /**
     * Пустой список = экран можно сохранять.
     *
     * <p>LINE и ARC описываются габаритом, а не points — требование непустых
     * точек относится только к POLYGON/POLYLINE.
     */
    public List<String> validate(ScadaScreenDto dto) {
        List<String> errors = new ArrayList<>();
        if (dto == null) {
            return List.of("Экран не передан");
        }
        if (dto.code() == null || !CODE.matcher(dto.code()).matches()) {
            errors.add("Код экрана: латиница/цифры/_/- до 64 символов");
        }
        if (dto.title() == null || dto.title().isBlank()) {
            errors.add("Название экрана обязательно");
        }
        if (dto.width() < 100 || dto.height() < 100) {
            errors.add("Размер экрана не меньше 100×100");
        }
        if (dto.backgroundColor() != null && !HEX.matcher(dto.backgroundColor()).matches()) {
            errors.add("Цвет фона — формат #RRGGBB");
        }
        if (dto.backgroundScale() < 0.2 || dto.backgroundScale() > 6) {
            errors.add("Масштаб подложки — от 0.2 до 6");
        }
        if (dto.shapes().size() > MAX_SHAPES) {
            errors.add("Фигур больше " + MAX_SHAPES);
        }

        Set<String> ids = new HashSet<>();
        Set<Long> existingTags = new HashSet<>(tagRepository.findAllIds());
        for (ScadaShapeDto s : dto.shapes()) {
            String label = s.label() == null || s.label().isBlank() ? s.id() : s.label();
            if (s.id() == null || s.id().isBlank()) {
                errors.add("Фигура без id");
            } else if (!ids.add(s.id())) {
                errors.add("Дубликат id фигуры: " + s.id());
            }
            if (s.type() == ShapeType.POLYGON || s.type() == ShapeType.POLYLINE) {
                if (s.points() == null || s.points().isBlank()) {
                    errors.add("Фигура «" + label + "»: не заданы точки");
                }
            }
            if (!HEX.matcher(s.defaultFill()).matches() && !"none".equalsIgnoreCase(s.defaultFill())) {
                errors.add("Фигура «" + label + "»: заливка — #RRGGBB или none");
            }
            if (!HEX.matcher(s.defaultStroke()).matches() && !"none".equalsIgnoreCase(s.defaultStroke())) {
                errors.add("Фигура «" + label + "»: рамка — #RRGGBB или none");
            }
            if (s.primaryTagId() != null && !existingTags.contains(s.primaryTagId())) {
                errors.add("Фигура «" + label + "»: основной тег #" + s.primaryTagId() + " не найден");
            }
            if (s.rules().size() > MAX_RULES) {
                errors.add("Фигура «" + label + "»: правил больше " + MAX_RULES);
            }
            for (ShapeBindingRuleDto r : s.rules()) {
                errors.addAll(validateRule(label, r, existingTags));
            }
        }
        return errors;
    }

    private List<String> validateRule(String shapeLabel, ShapeBindingRuleDto r,
                                      Set<Long> existingTags) {
        List<String> errors = new ArrayList<>();
        String where = "Фигура «" + shapeLabel + "», правило priority=" + r.priority();
        if (r.condition() == null) {
            errors.add(where + ": не задано условие");
        }
        if (r.target() == null) {
            errors.add(where + ": не задана область (FILL/BORDER/BOTH)");
        }
        if (!HEX.matcher(r.color()).matches() && !"none".equalsIgnoreCase(r.color())) {
            errors.add(where + ": цвет — #RRGGBB или none");
        }
        if (r.blink() && (r.blinkAltColor() == null
                || (!HEX.matcher(r.blinkAltColor()).matches()
                && !"transparent".equalsIgnoreCase(r.blinkAltColor())))) {
            errors.add(where + ": для мигания нужен второй цвет (#RRGGBB или transparent)");
        }
        if (r.condition() == RuleConditionType.CATEGORY_ACTIVE) {
            if (r.categoryCode() == null || r.categoryCode().isBlank()) {
                errors.add(where + ": CATEGORY_ACTIVE без кода категории");
            }
            return errors;
        }
        if (r.tagId() == null && r.hierarchyNodeId() == null) {
            errors.add(where + ": нужна привязка к тегу или объекту структуры");
        }
        if (r.tagId() != null && !existingTags.contains(r.tagId())) {
            errors.add(where + ": тег #" + r.tagId() + " не найден");
        }
        if (r.hierarchyNodeId() != null
                && hierarchyService.findById(r.hierarchyNodeId()).isEmpty()) {
            errors.add(where + ": объект структуры #" + r.hierarchyNodeId() + " не найден");
        }
        if ((r.condition() == RuleConditionType.VALUE_EQUALS
                || r.condition() == RuleConditionType.VALUE_GT
                || r.condition() == RuleConditionType.VALUE_LT)
                && (r.compareValue() == null || r.compareValue().isBlank())) {
            errors.add(where + ": не задано значение сравнения");
        }
        return errors;
    }

    /**
     * Отчёт битых привязок экрана (A9): фигура, правило, чего не хватает.
     * Пустой список = все привязки живы.
     */
    @Transactional(readOnly = true)
    public List<String> brokenBindings(String code) {
        Optional<ScadaScreenDto> dto = byCode(code);
        if (dto.isEmpty()) {
            return List.of("Экран '" + code + "' не найден");
        }
        Set<Long> tags = new HashSet<>(tagRepository.findAllIds());
        List<String> out = new ArrayList<>();
        for (ScadaShapeDto s : dto.get().shapes()) {
            String label = s.label() == null || s.label().isBlank() ? s.id() : s.label();
            if (s.primaryTagId() != null && !tags.contains(s.primaryTagId())) {
                out.add(label + ": основной тег #" + s.primaryTagId() + " удалён");
            }
            for (ShapeBindingRuleDto r : s.rules()) {
                if (r.tagId() != null && !tags.contains(r.tagId())) {
                    out.add(label + " [priority=" + r.priority() + "]: тег #" + r.tagId() + " удалён");
                }
                if (r.hierarchyNodeId() != null
                        && hierarchyService.findById(r.hierarchyNodeId()).isEmpty()) {
                    out.add(label + " [priority=" + r.priority() + "]: объект #"
                            + r.hierarchyNodeId() + " удалён");
                }
            }
        }
        return out;
    }

    /** Нормализация кода для диалога создания. */
    public static String normalizeCode(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }
}