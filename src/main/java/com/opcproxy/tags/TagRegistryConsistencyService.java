package com.opcproxy.tags;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Сверка TagRegistry с БД и самовосстановление при расхождении.
 *
 * <p>Причина существования: конфигурация, внесённая в БД мимо TagService
 * (SQL-скрипт, миграция, ручной UPDATE), не публикует TagConfigChangedEvent —
 * реестр о ней не узнаёт до рестарта. Симптом на стенде: 14 тегов в БД,
 * «в реестре=0» в ALARM-DIAG, TYPE-AUDIT «без данных=14».
 *
 * <p>Сверка лёгкая (проекция id→name), выполняется нечасто и молчит, когда
 * расхождений нет. Правки через TagService по-прежнему основной путь —
 * этот сервис только страховка.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TagRegistryConsistencyService {

    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;

    @Scheduled(initialDelay = 45_000, fixedDelay = 60_000)
    public void reconcile() {
        try {
            Map<Long, String> db = new HashMap<>();
            for (TagRepository.IdName r : tagRepository.findAllIdNames()) {
                db.put(r.getId(), r.getName());
            }
            Set<Long> registered = tagRegistry.getAllTagValues().keySet();

            Set<Long> missing = new HashSet<>(db.keySet());
            missing.removeAll(registered);
            Set<Long> stale = new HashSet<>(registered);
            stale.removeAll(db.keySet());
            Set<Long> renamed = new HashSet<>();
            for (Map.Entry<Long, String> e : db.entrySet()) {
                if (registered.contains(e.getKey())) {
                    var tv = tagRegistry.getTagValue(e.getKey()).orElse(null);
                    if (tv != null && !e.getValue().equals(tv.getName())) {
                        renamed.add(e.getKey());
                    }
                }
            }

            if (missing.isEmpty() && stale.isEmpty() && renamed.isEmpty()) {
                return;
            }
            if (!missing.isEmpty()) {
                log.warn("REGISTRY-SYNC: {} тег(ов) есть в БД, но нет в реестре — вероятно, "
                                + "внесены в БД мимо TagService (SQL/миграция). Перерегистрирую: {}",
                        missing.size(), missing);
                missing.forEach(id -> tagRepository.findById(id)
                        .ifPresent(this::registerLikeInit));
            }
            if (!stale.isEmpty()) {
                log.warn("REGISTRY-SYNC: {} тег(ов) удалены из БД, но остались в реестре: {}",
                        stale.size(), stale);
                stale.forEach(tagRegistry::unregisterTag);
            }
            for (Long id : renamed) {
                tagRepository.findById(id).ifPresent(t -> {
                    log.warn("REGISTRY-SYNC: тег {} переименован в БД мимо TagService ('{}') — "
                            + "перерегистрирую", id, t.getName());
                    registerLikeInit(t);
                });
            }
        } catch (Exception e) {
            log.debug("REGISTRY-SYNC failed: {}", e.getMessage());
        }
    }

    /** Той же семантикой, что TagRegistry.init(): disabled → Bad_Disabled. */
    private void registerLikeInit(Tag t) {
        tagRegistry.registerTag(t);
        if (!Boolean.TRUE.equals(t.getEnabled())) {
            tagRegistry.updateTagValue(t.getId(), null, "Bad_Disabled", Instant.now());
        }
    }
}