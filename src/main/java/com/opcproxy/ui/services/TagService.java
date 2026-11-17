package com.opcproxy.ui.services;

import com.opcproxy.calc.SpelCalcEngine;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.*;

@Service
@RequiredArgsConstructor
public class TagService {

    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;
    private final SpelCalcEngine calcEngine;
    private final ApplicationEventPublisher eventPublisher;

    public List<Tag> findAll() {
        return tagRepository.findAll();
    }

    public Optional<Tag> findById(Long id) {
        return tagRepository.findById(id);
    }

    public boolean existsByName(String name) {
        return tagRepository.existsByName(name);
    }

    /** ТЗ §11.3.6: сохранение + событие для немедленного wakeUp поллера. */
    @Transactional
    public Tag save(Tag tag) {
        // Имитация, Default и Алармы — независимые настройки, сохраняются вместе.
        // Единственные инварианты: имитация только у DA; CALC-переменные только у CALC.
        if (Boolean.TRUE.equals(tag.getSimulated())) {
            tag.setSourceType(SourceType.DA);
            tag.setCalcVariables(null);
        } else {
            tag.setSimulationConfig(null);
        }
        if (tag.getSourceType() != SourceType.DA) {
            // Default/Алармы runtime работают только для DA
            tag.setUseDefaultValue(false);
            tag.setDefaultValue(null);
            tag.setDefaultQualityMode(DefaultQualityMode.KEEP_ORIGINAL);
            tag.setAttributes(null);
        }
        if (tag.getSourceType() != SourceType.CALC) {
            tag.setCalcVariables(null);
        }
        Tag saved = tagRepository.save(tag);
        eventPublisher.publishEvent(new com.opcproxy.opcda.async.TagConfigChangedEvent(
                saved.getId(),
                saved.getConnection() != null ? saved.getConnection().getId() : null));
        return saved;
    }

    /** Массовое сохранение (копирование сервера, автоимпорт — Этапы 3/6):
     *  ОДНА транзакция + ОДНО событие на подключение — без шторма wakeUp (Q-18). */
    @Transactional
    public List<Tag> saveAll(List<Tag> tags) {
        List<Tag> saved = tagRepository.saveAll(tags);
        Set<Long> connIds = saved.stream()
                .map(t -> t.getConnection() != null ? t.getConnection().getId() : null)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        boolean hasCalcOnly = connIds.contains(null);
        connIds.stream().filter(Objects::nonNull).distinct()
                .forEach(connId -> eventPublisher.publishEvent(
                        new com.opcproxy.opcda.async.TagConfigChangedEvent(null, connId)));
        if (hasCalcOnly) {
            eventPublisher.publishEvent(new com.opcproxy.opcda.async.TagConfigChangedEvent(null, null));
        }
        return saved;
    }

    @Transactional
    public void delete(Long id) {
        Tag tag = tagRepository.findById(id).orElse(null);
        tagRepository.deleteById(id);
        if (tag != null) {
            eventPublisher.publishEvent(new com.opcproxy.opcda.async.TagConfigChangedEvent(
                    id, tag.getConnection() != null ? tag.getConnection().getId() : null));
        }
    }
    /**
     * P2-10: удаление ВСЕХ тегов (CSV replace) ОДНОЙ транзакцией и ОДНИМ
     * агрегированным событием (принцип Q-18) — раньше replace-импорт звал
     * delete(id) в цикле: шторм wakeUp + пересборок UA-узлов.
     * connectionId=null: поллеры не будим (набор тегов пересчитывают каждый цикл),
     * AddressSpaceBuilder.syncAll() снимет UA-узлы после коммита.
     */
    @Transactional
    public int deleteAll() {
        List<Tag> tags = tagRepository.findAll();
        tagRepository.deleteAllInBatch();
        if (!tags.isEmpty()) {
            eventPublisher.publishEvent(new com.opcproxy.opcda.async.TagConfigChangedEvent(null, null));
        }
        return tags.size();
    }


    @Transactional
    public void setEnabled(Long id, boolean enabled) {
        tagRepository.findById(id).ifPresent(tag -> applyEnabled(tag, enabled));
    }
    /**
     * S-10: bulk enable/disable — saveAll + ОДНО агрегированное событие.
     * Было: applyEnabled на каждый тег => 7000 save + 7000 событий (шторм wakeUp/syncAll).
     * ТЗ 5.0 §5.3 (Bulk), решение Q-18.
     */
    @Transactional
    public int setEnabledByConnection(Long connectionId, boolean enabled) {
        return applyEnabledBulk(tagRepository.findByConnectionId(connectionId), enabled, connectionId);
    }

    @Transactional
    public int setEnabledMany(Collection<Long> ids, boolean enabled) {
        return applyEnabledBulk(tagRepository.findAllById(ids), enabled, null);
    }

    private int applyEnabledBulk(List<Tag> tags, boolean enabled, Long connIdForEvent) {
        int changed = 0;
        for (Tag t : tags) {
            boolean cur = Boolean.TRUE.equals(t.getEnabled());
            if (cur == enabled) continue;
            t.setEnabled(enabled);
            changed++;
        }
        if (changed > 0) {
            tagRepository.saveAll(tags);
            // «Bad_Disabled» проставит TagRegistry.onTagConfigChanged → registerTag.
            // Для уже включённых/выключенных тегов (cur==enabled) — ничего не делаем.
            eventPublisher.publishEvent(new com.opcproxy.opcda.async.TagConfigChangedEvent(
                    null, connIdForEvent));
        }
        return changed;
    }

    /** Этап 3 (ТЗ 4.2 §4.5, T-05): уникальное имя копии — base, base_1, base_2… */
    public String uniqueTagName(String base) {
        String name = base;
        int i = 1;
        while (tagRepository.existsByName(name)) {
            name = base + "_" + i++;
        }
        return name;
    }
    /** П.1.2 + ТЗ §11.3.6: изменение enabled меняет набор подписки — событие поллеру. */
    private boolean applyEnabled(Tag tag, boolean enabled) {
        boolean cur = Boolean.TRUE.equals(tag.getEnabled());
        if (cur == enabled) return false;
        tag.setEnabled(enabled);
        tagRepository.save(tag);
        eventPublisher.publishEvent(new com.opcproxy.opcda.async.TagConfigChangedEvent(
                tag.getId(), tag.getConnection() != null ? tag.getConnection().getId() : null));
        return true;
    }

    /**
     * A-п.1: имя копии тега — X_copy, X_copy1, X_copy2… (без "_1" через подчёркивание).
     */
    public String copyTagName(String base) {
        String name = base + "_copy";
        int i = 1;
        while (tagRepository.existsByName(name)) {
            name = base + "_copy" + i++;
        }
        return name;
    }

    /**
     * A-п.1: копия тега на ТОМ ЖЕ сервере. Копируются все свойства источника;
     * publishMqtt=false (безопасность: копия не публикуется, пока не включат),
     * copiedFromId — трассировка происхождения (T-05-семантика). enabled=true —
     * копия сразу живая, пользователь правит её в открытом диалоге.
     */
    @Transactional
    public Tag copyTag(Long tagId) {
        Tag src = tagRepository.findById(tagId)
                .orElseThrow(() -> new IllegalArgumentException("Tag not found: " + tagId));
        Tag copy = new Tag();
        copy.setName(copyTagName(src.getName()));
        copy.setSourceType(src.getSourceType());
        copy.setConnection(src.getConnection());
        copy.setSourceItemId(src.getSourceItemId());
        copy.setExpression(src.getExpression());
        copy.setDataType(src.getDataType());
        copy.setReadMode(src.getReadMode());
        copy.setRefreshPeriodMs(src.getRefreshPeriodMs());
        copy.setUaSamplingIntervalMs(src.getUaSamplingIntervalMs());
        copy.setIntervalProfile(src.getIntervalProfile());
        copy.setPublishMqtt(false);                          // копия не публикуется
        copy.setMqttDeadband(src.getMqttDeadband());
        copy.setMqttTopicOverride(null);                     // не публикуется — override не нужен
        copy.setSimulated(src.getSimulated());
        copy.setSimulationConfig(src.getSimulationConfig());
        copy.setSimulationQualityMode(src.getSimulationQualityMode());
        // === ФИКС: переносим критичные поля ===
        copy.setUseDefaultValue(src.getUseDefaultValue());
        copy.setDefaultValue(src.getDefaultValue());
        copy.setDefaultQualityMode(src.getDefaultQualityMode());
        copy.setCalcVariables(src.getCalcVariables());       // ← без этого CALC-копия не работает
        copy.setEnabled(true);
        copy.setDescription("Копия " + src.getName());
        return save(copy);
    }
    /**
     * D1-фикс (ТЗ §5.1 «удаление всех тегов сервера»): удаление всех тегов
     * подключения ОДНОЙ транзакцией. Раньше ConnectionService.delete оставлял
     * теги-сироты (FK violation -> тихий откат при «Server deleted» в UI).
     * Реестр чистим явно; ОДНО агрегированное событие (null tagId) =>
     * AddressSpaceBuilder.syncAll() снимет UA-узлы после коммита (без шторма, Q-18).
     */
    @Transactional
    public int deleteByConnection(Long connectionId) {
        List<Tag> tags = tagRepository.findByConnectionId(connectionId);
        tags.forEach(tagRepository::delete);
        if (!tags.isEmpty()) {
            eventPublisher.publishEvent(new TagConfigChangedEvent(null, connectionId));
        }
        return tags.size();
    }

    /** Пагинируемый список для REST (7000 тегов одним ответом — не вариант, НФТ-06). */
    @Transactional(readOnly = true)
    public Page<Tag> findPage(String connectionName,
                              Pageable pageable) {
        Specification<Tag> spec = (root, q, cb) ->
                (connectionName == null || connectionName.isBlank())
                        ? cb.conjunction()
                        : cb.equal(root.get("connection").get("name"), connectionName);
        return tagRepository.findAll(spec, pageable);
    }

    /** Имена всех тегов для ComboBox в редакторе переменных (без загрузки entity). */
    public List<String> findAllNames() {
        return tagRepository.findAllNames();   // SELECT name FROM tag — уже в репозитории
    }
}