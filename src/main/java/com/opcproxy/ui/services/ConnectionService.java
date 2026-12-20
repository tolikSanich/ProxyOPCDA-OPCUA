package com.opcproxy.ui.services;

import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.ConnectionConfigChangedEvent;
import com.opcproxy.opcda.async.ConnectionConfigChangedEvent.ChangeType;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.OpcDaConnectionUserOpc;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionUserOpcRepository;
import com.opcproxy.security.PasswordCipher;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Сервис конфигурации подключений (ТЗ §11.3).
 * <p>
 * КЛЮЧЕВОЕ ИЗМЕНЕНИЕ Этапа 0: методы save/setEnabled/delete/reconnect выполняют
 * ТОЛЬКО транзакцию БД (<50 мс) и публикуют событие. Никаких DCOM-вызовов —
 * UI-поток не блокируется. Подключением управляет ConnectionLifecycleService.
 * Синхронный testConnection() удалён → ConnectionTestService.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConnectionService {

    private final OpcDaConnectionRepository connectionRepository;
    private final OpcDaConnectionManager connectionManager;
    private final PasswordCipher passwordCipher;
    private final ApplicationEventPublisher eventPublisher;
    private final TagService tagService;
    private final OpcDaConnectionUserOpcRepository bindingRepository;

    public List<OpcDaConnection> findAll() {
        return connectionRepository.findAll();
    }

    public Optional<OpcDaConnection> findById(Long id) {
        return connectionRepository.findById(id);
    }

    public boolean existsByName(String name) {
        return connectionRepository.existsByName(name);
    }

/**
 * ТЗ §11.3.1: сохранение + событие. Подключение — асинхронно (AFTER_COMMIT).
 *
 * Пароль:
 *  - маска из UI (••••••••) → сбрасываем в null, не меняем;
 *  - plaintext → шифруем в ENC(...);
 *  - ENC(...) → оставляем как есть;
 *  - null при редактировании → не меняем (поле @Transient, старого в БД нет).
 */
    @Transactional
    public OpcDaConnection save(OpcDaConnection connection) {
        String pwd = connection.getPasswordEncrypted();

        // 1) Маска из UI попала в entity — сбрасываем, чтобы не затереть реальный пароль
        if (pwd != null && (pwd.contains("•") || pwd.contains("(установлен)"))) {
            connection.setPasswordEncrypted(null);
            pwd = null;
        }

        // 2) Plaintext → ENC(...)
        if (pwd != null && !pwd.isBlank() && !passwordCipher.isEncrypted(pwd)) {
            connection.setPasswordEncrypted(passwordCipher.encrypt(pwd));
        }

        boolean isNew = connection.getId() == null;
        OpcDaConnection saved = connectionRepository.save(connection);
        eventPublisher.publishEvent(new ConnectionConfigChangedEvent(
                saved.getId(),
                isNew ? ChangeType.CREATED : ChangeType.UPDATED,
                Boolean.TRUE.equals(saved.getEnabled())));
        return saved;
    }
    /**
     * В2: раздельная публикация подключения в OPC UA и MQTT.
     * Опрос DA не затрагивается — поллер продолжает работать, значения в реестре живые.
     *
     * <p>Сохранение через {@link #save(OpcDaConnection)} — пароль/маска и
     * ConnectionConfigChangedEvent обрабатываются штатно. Дополнительно
     * публикуем агрегированный TagConfigChangedEvent(null, null): его слушает
     * AddressSpaceBuilder.syncAll(), который создаст/снимет узлы тегов сервера.
     * MQTT подхватит флаг сам на ближайшем refreshTagConfigs (5 с).
     *
     * @param publishUa   null — не менять
     * @param publishMqtt null — не менять
     */
    @Transactional
    public OpcDaConnection setPublishFlags(Long id, Boolean publishUa, Boolean publishMqtt) {
        OpcDaConnection c = connectionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Подключение не найдено: " + id));
        boolean changed = false;
        if (publishUa != null && !publishUa.equals(c.getPublishUa())) {
            c.setPublishUa(publishUa);
            changed = true;
        }
        if (publishMqtt != null && !publishMqtt.equals(c.getPublishMqtt())) {
            c.setPublishMqtt(publishMqtt);
            changed = true;
        }
        if (!changed) {
            return c;
        }
        // Пароль в entity отсутствует (@Transient) — save() его не затрёт.
        OpcDaConnection saved = save(c);
        eventPublisher.publishEvent(
                new com.opcproxy.opcda.async.TagConfigChangedEvent(null, null));
        log.info("Публикация '{}': UA={}, MQTT={}", saved.getName(),
                saved.getPublishUa(), saved.getPublishMqtt());
        return saved;
    }
    /**
     * Этап 2 (ТЗ 4.2 §4.8): сохранение подключения с учёткой из справочника.
     * 1) Легаси-поля СИНХРОНИЗИРУЮТСЯ копией кредов UserOpc (username/domain/ENC-пароль
     *    переносятся как есть) — до финальной миграции rollback на legacy-путь безболезнен.
     * 2) Привязка upsert'ится (UNIQUE по connection_id => ровно одна).
     * @param userOpc выбранная учётка; null => чистый legacy-режим (старые подключения)
     */
    @Transactional
    public OpcDaConnection saveWithBinding(OpcDaConnection connection, UserOpc userOpc) {
        if (userOpc != null) {
            connection.setUsername(userOpc.getUsername());
            connection.setDomain(userOpc.getDomain() != null ? userOpc.getDomain() : "");
            // ENC-строка справочника переносится без расшифровки: тот же PasswordCipher
            connection.setPasswordEncrypted(userOpc.getPasswordEncrypted());
        }
        OpcDaConnection saved = save(connection);   // существующая логика + событие CREATED/UPDATED

        if (userOpc != null) {
            OpcDaConnectionUserOpc b = bindingRepository.findByConnectionId(saved.getId())
                    .orElseGet(OpcDaConnectionUserOpc::new);
            b.setConnection(saved);
            b.setUserOpc(userOpc);
            b.setLastVerifyStatus(OpcDaConnectionUserOpc.VerifyStatus.UNKNOWN);
            bindingRepository.save(b);
        }
        return saved;
    }
    /**
    /** ТЗ §11.3.2: каскад тегов в БД — синхронно (JPA), connect/disconnect — событием. */
    @Transactional
    public void setEnabled(Long id, boolean enabled) {
        connectionRepository.findById(id).ifPresent(conn -> {
            conn.setEnabled(enabled);
            connectionRepository.save(conn);
            tagService.setEnabledByConnection(id, enabled);   // Bad_Disabled каскадом
            eventPublisher.publishEvent(new ConnectionConfigChangedEvent(
                    id, enabled ? ChangeType.ENABLED : ChangeType.DISABLED, enabled));
        });
    }

    /**
     * ТЗ 4.2 §2.5/§6.6: FK без ON DELETE CASCADE — привязку и теги удаляем ЯВНО,
     * ДО удаления подключения. D1-фикс: раньше теги не удалялись => FK violation
     * молча откатывал транзакцию при «успешном» уведомлении в UI, либо оставлял
     * сирот. Теги — через tagService.deleteByConnection (одна транзакция,
     * реестр + UA-узлы чистятся агрегированным событием, без шторма Q-18).
     */
    @Transactional
    public void delete(Long id) {
        bindingRepository.findByConnectionId(id).ifPresent(bindingRepository::delete);
        int tagsRemoved = tagService.deleteByConnection(id);
        connectionRepository.deleteById(id);
        eventPublisher.publishEvent(new ConnectionConfigChangedEvent(
                id, ChangeType.DELETED, false));
        if (tagsRemoved > 0) {
            log.info("Connection {} deleted with {} tag(s)", id, tagsRemoved);
        }
    }

    /**
     * ТЗ §11.3.4: RECONNECT (не UPDATED!) — принудительный disconnect+connect.
     */
    public void reconnect(Long id) {
        eventPublisher.publishEvent(new ConnectionConfigChangedEvent(
                id, ChangeType.RECONNECT, true));
    }

    public ConnectionState getStatus(Long id) {
        // Этап 3-фикс B: раньше смотрели только client.getState() -> во время
        // backoff-реконнекта показывали DISCONNECTED вместо RECONNECTING (T-03/T-17)
        return connectionManager.getReportedState(id);
    }

    public int getErrorCount(Long id) {
        return connectionManager.getClient(id)
                .map(OpcDaClient::getErrorCount)
                .orElse(0);
    }

    /** Этап 2: привязка подключения (для предвыбора userOpcBox в диалоге). */
    public java.util.Optional<OpcDaConnectionUserOpc> findUserBinding(Long connectionId) {
        if (connectionId == null) return java.util.Optional.empty();
        return bindingRepository.findByConnectionId(connectionId);
    }
    // НОВЫЙ импорт: java.util.Objects (если ещё нет)

    /** Этап 3: уникальное имя подключения — base, base_1… (ТЗ 4.2 §4.5, T-04). */
    public String uniqueConnectionName(String base) {
        String name = base;
        int i = 1;
        while (connectionRepository.existsByName(name)) {
            name = base + "_" + i++;
        }
        return name;
    }

    /**
     * Копирование сервера (ТЗ 4.2 §4.5). Всё — в ОДНОЙ транзакции:
     * подключение (enabled=false) + привязка UserOpc + при withTags — теги
     * через tagService.saveAll (один батч, одно агрегированное событие — И-11).
     *
     * ConnectionConfigChangedEvent НЕ публикуем: копия выключена, подключать
     * нечего; ENABLED-событие породит будущий include пользователя (T-32).
     *
     * Решение по MQTT: копии НЕ публикуются — publishMqtt=false,
     * mqttTopicOverride не переносится (копия не публикует — топик не нужен).
     */
    @Transactional
    public OpcDaConnection copyServer(Long sourceId, boolean withTags) {
        OpcDaConnection source = connectionRepository.findById(sourceId)
                .orElseThrow(() -> new IllegalArgumentException("Подключение не найдено: " + sourceId));

        OpcDaConnection copy = new OpcDaConnection();
        copy.setName(uniqueConnectionName("Copy of " + source.getName()));
        copy.setHost(source.getHost());
        copy.setProgIdOrClsid(source.getProgIdOrClsid());
        copy.setDomain(source.getDomain());
        copy.setUsername(source.getUsername());                 // legacy fallback
        copy.setPasswordEncrypted(source.getPasswordEncrypted()); // ENC как есть
        copy.setDefaultReadMode(source.getDefaultReadMode());
        copy.setDefaultRefreshPeriodMs(source.getDefaultRefreshPeriodMs());
        copy.setReconnectIntervalMs(source.getReconnectIntervalMs());
        copy.setEnabled(false);                                 // копия выключена (T-04)
        copy.setDescription("Копия " + source.getName());
        OpcDaConnection saved = connectionRepository.save(copy);

        // Привязка к UserOpc — вместе с override-полями
        bindingRepository.findByConnectionId(sourceId).ifPresent(b -> {
            OpcDaConnectionUserOpc nb = new OpcDaConnectionUserOpc();
            nb.setConnection(saved);
            nb.setUserOpc(b.getUserOpc());
            nb.setDomainOverride(b.getDomainOverride());
            nb.setUsernameOverride(b.getUsernameOverride());
            nb.setPasswordOverrideEncrypted(b.getPasswordOverrideEncrypted());
            nb.setNotes("Копия привязки от " + source.getName());
            bindingRepository.save(nb);
        });

        if (withTags) {
            List<Tag> sourceTags = tagService.findAll().stream()
                    .filter(t -> t.getConnection() != null && sourceId.equals(t.getConnection().getId()))
                    .toList();
            List<Tag> copies = new java.util.ArrayList<>(sourceTags.size());
            for (Tag t : sourceTags) {
                Tag tc = new Tag();
                tc.setName(tagService.uniqueTagName(t.getName() + "_copy"));
                tc.setSourceType(t.getSourceType());
                tc.setConnection(saved);
                tc.setSourceItemId(t.getSourceItemId());
                tc.setExpression(t.getExpression());
                tc.setDataType(t.getDataType());
                tc.setReadMode(t.getReadMode());
                tc.setRefreshPeriodMs(t.getRefreshPeriodMs());
                tc.setUaSamplingIntervalMs(t.getUaSamplingIntervalMs());
                tc.setIntervalProfile(t.getIntervalProfile());
                tc.setPublishMqtt(false);
                tc.setMqttDeadband(t.getMqttDeadband());
                tc.setMqttTopicOverride(null);
                // === ФИКС ===
                tc.setUseDefaultValue(t.getUseDefaultValue());
                tc.setDefaultValue(t.getDefaultValue());
                tc.setDefaultQualityMode(t.getDefaultQualityMode());
                tc.setCalcVariables(t.getCalcVariables());       // ← для CALC-копий
                tc.setEnabled(false);
                tc.setDescription("Копия " + t.getName());
                copies.add(tc);
            }
            tagService.saveAll(copies);
        }

        log.info("Server copied: '{}' -> '{}' (withTags={})",
                source.getName(), saved.getName(), withTags);
        return saved;
    }
}