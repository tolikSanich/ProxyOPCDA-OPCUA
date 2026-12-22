package com.opcproxy.tags;

import com.opcproxy.core.*;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.chain.ChainItem;
import com.opcproxy.tags.chain.ChainProcessEntry;
import com.opcproxy.tags.chain.item.LevelAlarmChainItem;
import com.opcproxy.tags.chain.item.ScaleInputItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

@Component
public class TagRegistry {
    private static final Logger log = LoggerFactory.getLogger(TagRegistry.class);
    public static final String STATUS_SUFFIX = "_status";

    private final ApplicationEventPublisher eventPublisher;
    private final TagRepository tagRepository;

    @Value("${app.opcda.ignore-timestamp-only-change:true}")
    private boolean ignoreTimestampOnlyChange;

    private final Map<Long, TagValue> tagValues = new ConcurrentHashMap<>();
    private final Map<String, TagValue> tagValuesByName = new ConcurrentHashMap<>();
    private final Map<Long, Tag> tagConfigCache = new ConcurrentHashMap<>();

    public TagRegistry(ApplicationEventPublisher eventPublisher, TagRepository tagRepository) {
        this.eventPublisher = eventPublisher;
        this.tagRepository = tagRepository;
    }

    private volatile boolean initialized = false;

    public TagValueSnapshot getSnapshot(Long tagId) {
        TagValue tv = tagValues.get(tagId);
        return tv != null ? tv.snapshot() : null;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        if (initialized) return;
        initialized = true;
        log.info("Initializing Tag Registry");
        Instant now = Instant.now();
        int disabled = 0;
        for (Tag t : tagRepository.findAll()) {
            registerTag(t);
            if (!Boolean.TRUE.equals(t.getEnabled())) {
                updateTagValue(t.getId(), null, "Bad_Disabled", now);
                disabled++;
            }
        }
        // Виртуальные _status создаются ТОЛЬКО при useDefaultValue=true.
        // Прежний лог подставлял tagValues.size() в оба placeholder и обещал
        // «+260 _status» при фактическом одном — диагностика вводила в заблуждение.
        long statusCount = tagValuesByName.keySet().stream()
                .filter(TagRegistry::isStatusTag)
                .count();
        log.info("Tag Registry initialized: {} tags (+{} _status virtual, {} disabled)",
                tagValues.size(), statusCount, disabled);
    }

    private boolean shouldApplyDefaultValue(String quality) {
        Quality q = Quality.of(quality);
        if (q == Quality.BAD_DISABLED) return false;
        // TG-02: обрыв сервера НЕ маскируется подменой — FORCE_GOOD не должен
        // делать кружок зелёным, когда OPC DA недоступен.
        if (q == Quality.BAD_NOT_CONNECTED) return false;
        if ("Bad_DisconnectedByUser".equals(quality)) return false;
        return q.isBad() || q.isUncertain();
    }

    // ====================================================================
    // Обновление значения тега (реального + виртуального _status)
    // ====================================================================
    /** Совместимость: трактуем как DA. */
    public void updateTagValue(Long tagId, Object value, String quality, Instant timestamp) {
        updateTagValue(tagId, value, quality, timestamp, TagUpdateSource.DA);
    }
    /**
     * P0-22: обновление значения с указанием источника.
     * При {@code simulated=true} и source=DA/CALC — пишется только underlying,
     * видимое значение остаётся за TagSimulationService.
     */
    public void updateTagValue(Long tagId, Object value, String quality, Instant timestamp,
                               TagUpdateSource source) {
        TagValue tagValue = tagValues.get(tagId);
        if (tagValue == null) return;
        Object effectiveValue = value;
        String effectiveQuality = quality;

        Tag tagConfig = tagConfigCache.get(tagId);
        if (tagConfig == null) {
            tagConfig = tagRepository.findById(tagId).orElse(null);
            if (tagConfig != null) tagConfigCache.put(tagId, tagConfig);
        }
        boolean isSimulated = tagConfig != null && Boolean.TRUE.equals(tagConfig.getSimulated());

        // 6.1: cancel(false) не прерывает уже выполняющийся tick симулятора.
        // Если имитацию выключили, запоздавшая запись не должна возвращать
        // Uncertain_Substituted поверх восстановленного реального значения.
        if (source == TagUpdateSource.SIMULATION && !isSimulated) {
            log.debug("Simulation tick({}) отброшен: имитация выключена в конфигурации", tagId);
            return;
        }

        if (isSimulated && (source == TagUpdateSource.DA || source == TagUpdateSource.CALC)) {
            Object variantInput = (effectiveValue instanceof
                    org.eclipse.milo.opcua.stack.core.types.builtin.DateTime dt)
                    ? dt.getJavaDate().toInstant() : effectiveValue;
            tagValue.updateUnderlying(Variant.valueOf(variantInput),
                    effectiveQuality != null ? effectiveQuality : "Bad", timestamp);
            return;
        }

        // P0-Default: применяем default value только при Bad/Uncertain (не при обрыве)
        if (!isSimulated && shouldApplyDefaultValue(quality)
                && tagConfig != null
                && tagConfig.getSourceType() == SourceType.DA
                && Boolean.TRUE.equals(tagConfig.getUseDefaultValue())) {
            effectiveValue = parseDefaultValue(tagConfig.getDefaultValue(), tagConfig.getDataType());
            effectiveQuality = applyQualityMode(tagConfig.getDefaultQualityMode(), quality);
        }

        TagValueSnapshot old = tagValue.snapshot();
        Object variantInput = (effectiveValue instanceof
                org.eclipse.milo.opcua.stack.core.types.builtin.DateTime dt)
                ? dt.getJavaDate().toInstant() : effectiveValue;
        Variant newValue = Variant.valueOf(variantInput);

        // subscriptionState считаем из ИСХОДНОГО качества (до маскировки FORCE_GOOD).
        SubscriptionState newSub = SubscriptionState.fromQuality(quality);

        tagValue.updatePrimary(newValue, effectiveQuality, timestamp, newSub);

        TagValueSnapshot updated = tagValue.snapshot();
        boolean valueChanged = !old.value().equals(updated.value());
        boolean qualityChanged = !old.quality().equals(updated.quality());
        boolean subChanged = old.subscriptionState() != updated.subscriptionState();
        boolean attrsChanged = !old.attributes().equals(updated.attributes());
        boolean timestampChanged = !old.timestamp().equals(updated.timestamp());
        boolean publish = valueChanged || qualityChanged || subChanged || attrsChanged
                || (!ignoreTimestampOnlyChange && timestampChanged);
        if (publish) {
            Object eventValue = updated.value().isNull() ? null : updated.value().getValue();
            eventPublisher.publishEvent(new TagValueUpdatedEvent(
                    this, tagId, eventValue, updated.quality(), timestamp, null,
                    updated.subscriptionState(), updated.attributes()));
            updateStatusTag(tagId, tagValue, timestamp);
        }
    }

    private String applyQualityMode(com.opcproxy.persistence.enums.DefaultQualityMode mode, String original) {
        return switch (mode) {
            case FORCE_GOOD -> "Good";
            case UNCERTAIN_SUBSTITUTED -> "Uncertain_Substituted";
            case KEEP_ORIGINAL -> original;
        };
    }

    private Object parseDefaultValue(String raw, DataType type) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return switch (type) {
                case BOOLEAN -> Boolean.parseBoolean(raw);
                case INT16, UINT16, INT32, UINT32 -> Integer.parseInt(raw);
                case FLOAT -> Float.parseFloat(raw);
                case DOUBLE -> Double.parseDouble(raw);
                case STRING -> raw;
                case DATETIME -> {
                    String v = raw.trim();
                    try { yield java.time.Instant.parse(v); }
                    catch (Exception ignore) {}
                    try { yield java.time.LocalDateTime.parse(v).toInstant(java.time.ZoneOffset.UTC); }
                    catch (Exception ignore) { yield v; }
                }
                default -> raw;
            };
        } catch (Exception e) {
            log.warn("Failed to parse default value '{}' for type {}: {}", raw, type, e.getMessage());
            return null;
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(com.opcproxy.opcda.async.TagConfigChangedEvent e) {
        if (e.tagId() != null) {
            // P0-19: mutation реестра ТОЛЬКО после коммита — иначе при откате
            // транзакции runtime расходится с БД (особенно CSV replace).
            tagConfigCache.remove(e.tagId());
            tagRepository.findById(e.tagId()).ifPresentOrElse(
                    this::registerTag,
                    () -> unregisterTag(e.tagId()));   // тег удалён — снять из реестра
        } else {
            tagConfigCache.clear();
            // Полная перерегистрация: удалить то, чего нет в БД, и зарегистрировать новое
            Set<Long> dbIds = tagRepository.findAll().stream().map(Tag::getId).collect(Collectors.toSet());
            new HashSet<>(tagValues.keySet()).stream()
                    .filter(id -> !dbIds.contains(id))
                    .forEach(this::unregisterTag);
            tagRepository.findAll().forEach(this::registerTag);
        }
    }


    private String tagQualityOf(Long tagId) {
        TagValue tv = tagValues.get(tagId);
        return tv != null ? tv.getQuality() : "Bad";
    }

    private void updateStatusTag(Long parentId, TagValue parent, Instant timestamp) {
        Tag tagConfig = tagConfigCache.get(parentId);
        if (tagConfig == null) {
            tagConfig = tagRepository.findById(parentId).orElse(null);
            if (tagConfig != null) tagConfigCache.put(parentId, tagConfig);
        }
        if (tagConfig == null || !Boolean.TRUE.equals(tagConfig.getUseDefaultValue())) return;

        String statusName = parent.getName() + STATUS_SUFFIX;
        TagValue statusValue = tagValuesByName.get(statusName);
        if (statusValue == null) {
            statusValue = new TagValue(statusName);
            tagValuesByName.put(statusName, statusValue);
        }

        boolean isGood = Quality.of(parent.getQuality()).isGood();
        Variant newValue = Variant.valueOf(isGood);
        TagValueSnapshot old = statusValue.snapshot();
        boolean changed = !old.value().equals(newValue);

        statusValue.updatePrimary(newValue, "Good", timestamp, SubscriptionState.CONNECTED);

        if (changed) {
            eventPublisher.publishEvent(new TagValueUpdatedEvent(
                    this, parentId, isGood, "Good", timestamp, statusName,
                    SubscriptionState.CONNECTED, Map.of()));
        }
    }

    // ====================================================================
    // Регистрация тега (реальный + виртуальный _status + chain из attributes)
    // ====================================================================
    public void registerTag(Tag tag) {
        TagValue old = tagValues.get(tag.getId());
        TagValue fresh = new TagValue(tag.getName());
        TagValue oldStatus = null;
        if (old != null) {
            fresh.copyPrimaryFrom(old);
            tagValuesByName.remove(old.getName(), old);
            oldStatus = tagValuesByName.remove(old.getName() + STATUS_SUFFIX);
        }
        tagValues.put(tag.getId(), fresh);
        tagValuesByName.put(fresh.getName(), fresh);
        configureChain(tag, fresh);
        fresh.setSimulatedFlag(Boolean.TRUE.equals(tag.getSimulated()));

        // 6.1: имитацию ВЫКЛЮЧИЛИ. copyPrimaryFrom перенёс последнее значение
        // симулятора (Uncertain_Substituted) — его нужно вернуть к реальному DA,
        // иначе тег навсегда останется Uncertain: симулятор остановлен, а
        // отфильтрованный/неподписанный item новых данных не пришлёт.
        boolean wasSimulated = old != null && old.snapshot().simulated();
        boolean nowSimulated = Boolean.TRUE.equals(tag.getSimulated());
        boolean restored = false;
        if (wasSimulated && !nowSimulated) {
            restored = restoreRealValue(tag, fresh, old);
        }

        // P0-Default: применить default value при регистрации тега для DA-тегов.
        // TG-02: блокировка Bad_NotConnected сохранена в shouldApplyDefaultValue.
        if (!Boolean.TRUE.equals(tag.getSimulated())
                && tag.getSourceType() == SourceType.DA
                && Boolean.TRUE.equals(tag.getUseDefaultValue())) {
            Object defaultVal = parseDefaultValue(tag.getDefaultValue(), tag.getDataType());
            String defaultQuality = applyQualityMode(
                    tag.getDefaultQualityMode() != null ? tag.getDefaultQualityMode()
                            : com.opcproxy.persistence.enums.DefaultQualityMode.KEEP_ORIGINAL,
                    "Bad");
            SubscriptionState defaultSub = SubscriptionState.fromQuality(defaultQuality);
            fresh.updatePrimary(
                    Variant.valueOf(defaultVal), defaultQuality, Instant.now(), defaultSub);
        }

        if (Boolean.TRUE.equals(tag.getUseDefaultValue())) {
            String statusName = fresh.getName() + STATUS_SUFFIX;
            TagValue statusValue = new TagValue(statusName);
            if (oldStatus != null) {
                statusValue.copyPrimaryFrom(oldStatus);
            } else {
                boolean parentGood = Quality.of(fresh.getQuality()).isGood();
                statusValue.updatePrimary(Variant.valueOf(parentGood), "Good",
                        Instant.now(), SubscriptionState.CONNECTED);
            }
            tagValuesByName.put(statusName, statusValue);
        }

        // Публикуем ПОСЛЕ default-блока: подписчики (UA/MQTT/UI) должны увидеть
        // итоговое значение, а не промежуточное до подстановки.
        if (restored) {
            publishRestored(tag, fresh);
        }
    }
    /**
     * 6.1: возврат к реальному значению после снятия имитации.
     * Реальный DA хранится в underlying — поднимаем его в primary.
     * Если реальных данных не было вовсе, тег честно гаснет в Bad_NoData,
     * а не остаётся Uncertain с числом из симулятора.
     *
     * @return true — значение изменено, нужна публикация события
     */
    private boolean restoreRealValue(Tag tag, TagValue fresh, TagValue old) {
        Variant realValue = old.underlyingValue;
        boolean hasReal = realValue != null && !realValue.isNull();
        Object value = hasReal ? realValue.getValue() : null;
        String quality = hasReal ? old.underlyingQuality : "Bad_NoData";
        Instant ts = hasReal && old.underlyingTimestamp != null
                ? old.underlyingTimestamp : Instant.now();
        fresh.updatePrimary(Variant.valueOf(value), quality, ts,
                SubscriptionState.fromQuality(quality));
        log.info("Имитация снята с тега '{}': восстановлено реальное значение, качество={}",
                tag.getName(), quality);
        return true;
    }

    /** Событие после восстановления — по тому же контракту, что updateTagValue. */
    private void publishRestored(Tag tag, TagValue fresh) {
        TagValueSnapshot s = fresh.snapshot();
        Object eventValue = s.value().isNull() ? null : s.value().getValue();
        eventPublisher.publishEvent(new TagValueUpdatedEvent(
                this, tag.getId(), eventValue, s.quality(), s.timestamp(), null,
                s.subscriptionState(), s.attributes()));
        updateStatusTag(tag.getId(), fresh, s.timestamp());
    }
    private void configureChain(Tag tag, TagValue tagValue) {
        TagAttributesConfig cfg = TagAttributesConfig.parse(tag.getAttributes());

        // Промышленный дефолт: Scale → LevelAlarm (уставки в EU).
        // alarmOnScaledValue=false → LevelAlarm → Scale (алармы на «сыром» сигнале).
        if (cfg.effectiveAlarmOnScaledValue()) {
            addScaleIfPresent(cfg, tagValue);
            addAlarmIfPresent(cfg, tagValue);
        } else {
            addAlarmIfPresent(cfg, tagValue);
            addScaleIfPresent(cfg, tagValue);
        }
    }
    private void addScaleIfPresent(TagAttributesConfig cfg, TagValue tagValue) {
        if (!cfg.hasScale()) return;
        ScaleInputItem item = new ScaleInputItem(null);
        item.setAttributes(Map.of(
                "org.openscada.da.scale.input.factor", Variant.valueOf(cfg.scaleFactor())));
        tagValue.addChainElement(IODirection.INPUT, item);
    }

    private void addAlarmIfPresent(TagAttributesConfig cfg, TagValue tagValue) {
        // Мастер-галочка выключена → chain-item не добавляется,
        // аларм-атрибуты не вычисляются (уставки сохранены в JSON).
        if (!cfg.effectiveAlarmEnabled() || !cfg.hasLevelAlarm()) return;
        LevelAlarmChainItem item = new LevelAlarmChainItem(null, cfg);
        tagValue.addChainElement(IODirection.INPUT, item);
    }

    public void unregisterTag(Long tagId) {
        TagValue removed = tagValues.remove(tagId);
        if (removed != null) {
            tagValuesByName.remove(removed.getName(), removed);
            tagValuesByName.remove(removed.getName() + STATUS_SUFFIX);
            log.debug("Unregistered tag: {} (+ {})", tagId, removed.getName() + STATUS_SUFFIX);
        }
    }

    public Optional<TagValue> getTagValue(Long tagId) {
        return Optional.ofNullable(tagValues.get(tagId));
    }

    public Optional<TagValue> getTagValueByName(String tagName) {
        return Optional.ofNullable(tagValuesByName.get(tagName));
    }

    public Map<Long, TagValue> getAllTagValues() {
        return Map.copyOf(tagValues);
    }

    public java.util.Set<String> getAllTagNames() {
        return java.util.Set.copyOf(tagValuesByName.keySet());
    }

    public static boolean isStatusTag(String name) {
        return name != null && name.endsWith(STATUS_SUFFIX);
    }

    public static String parentNameOf(String statusName) {
        if (!isStatusTag(statusName)) return statusName;
        return statusName.substring(0, statusName.length() - STATUS_SUFFIX.length());
    }

    // ====================================================================
    // TagValue — immutable snapshot + chain + DataItem
    // ====================================================================
    public static class TagValue implements DataItem {

        private final String name;
        private final DataItemInformation info;

        // chain
        private final List<ChainProcessEntry> chain = new CopyOnWriteArrayList<>();
        private final Map<String, Variant> primaryAttributes = new HashMap<>();

        // P0-22: underlying (реальный DA), отображается в UA-property при simulated=true
        private volatile Variant underlyingValue = Variant.NULL;
        private volatile String underlyingQuality = "Bad";
        private volatile Instant underlyingTimestamp = Instant.now();

        // primary (входные) — от источника
        private volatile Variant primaryValue = Variant.NULL;
        private volatile String quality = "Bad";
        private volatile Instant timestamp = Instant.now();
        private volatile SubscriptionState subscriptionState = SubscriptionState.NOT_REGISTERED;
        private volatile boolean simulatedFlag = false;
        // secondary snapshot (после chain)
        private volatile TagValueSnapshot snapshot;

        public TagValue(String name) {
            this.name = name;
            this.info = new DataItemInformationBase(name);
            this.snapshot = TagValueSnapshot.initial(name);
        }

        public String getName() { return name; }

        /** Атомарный снимок. */
        public TagValueSnapshot snapshot() { return snapshot; }

        public Object getValue() {
            Variant v = snapshot.value();
            return v.isNull() ? null : v.getValue();
        }
        public String getQuality() { return snapshot.quality(); }
        public Instant getTimestamp() { return snapshot.timestamp(); }

        // -------- chain --------

        public void addChainElement(IODirection when, ChainItem item) {
            ChainProcessEntry entry = new ChainProcessEntry(EnumSet.of(when), item);
            if (chain.add(entry)) {
                item.dataItemChanged(this);
                process();
            }
        }

        public void removeChainElement(IODirection when, ChainItem item) {
            chain.removeIf(e -> e.getWhen().contains(when) && e.getWhat() == item);
            process();
        }

        // -------- mutation --------

        /** Основная точка входа: primary → chain → snapshot. */
        synchronized void updatePrimary(Variant value, String newQuality, Instant ts,
                                        SubscriptionState sub) {
            this.primaryValue = value;
            this.quality = newQuality;
            this.timestamp = ts;
            this.subscriptionState = sub;
            process();
        }
        /** P0-22: записать underlying (реальный DA) без изменения видимого значения. */
        synchronized void updateUnderlying(Variant value, String quality, Instant ts) {
            this.underlyingValue = value;
            this.underlyingQuality = quality;
            this.underlyingTimestamp = ts;
            // Если simulated=false — просто обновить snapshot-поля и уведомить
            // (для UI-панели underlying, но невидимый путь — не эмитим TagValueUpdatedEvent)
            // Если simulated=true — тоже: видимое значение изменит только TagSimulationService
            refreshSnapshotOnly();
        }

        private synchronized void refreshSnapshotOnly() {
            this.snapshot = new TagValueSnapshot(
                    name, snapshot.value(), snapshot.quality(), snapshot.timestamp(),
                    snapshot.subscriptionState(), snapshot.attributes(),
                    snapshot.simulated(), underlyingValue, underlyingQuality);
        }

        synchronized void copyPrimaryFrom(TagValue other) {
            this.primaryValue = other.primaryValue;
            this.quality = other.quality;
            this.timestamp = other.timestamp;
            this.subscriptionState = other.subscriptionState;
            this.snapshot = other.snapshot;
            this.underlyingValue = other.underlyingValue;
            this.underlyingQuality = other.underlyingQuality;
            this.underlyingTimestamp = other.underlyingTimestamp;
            this.simulatedFlag = other.simulatedFlag;
        }

        /** P-E: прогон chain + пересборка snapshot. */
        private synchronized void process() {
            Variant currentValue = primaryValue;
            Map<String, Variant> currentAttrs = new HashMap<>(primaryAttributes);
            for (ChainProcessEntry entry : chain) {
                if (entry.getWhen().contains(IODirection.INPUT)) {
                    Variant nv = entry.getWhat().process(currentValue, currentAttrs);
                    if (nv != null) currentValue = nv;
                }
            }
            boolean sim = this.simulatedFlag;
            this.snapshot = new TagValueSnapshot(
                    name, currentValue, quality, timestamp, subscriptionState, currentAttrs,
                    sim, underlyingValue, underlyingQuality);
        }

        // новое поле:


        synchronized void setSimulatedFlag(boolean sim) {
            this.simulatedFlag = sim;
            process();
        }

        // -------- DataItem (формально) --------

        @Override public DataItemInformation getInformation() { return info; }
        @Override public Map<String, Variant> getAttributes() { return snapshot.attributes(); }

        @Override
        public void notifyData(Variant value, Map<String, Variant> diff) {
            // no-op: нотификация идёт через TagValueUpdatedEvent в updateTagValue.
        }

        @Override
        public String toString() {
            return "TagValue{name='" + name + "', value=" + snapshot.value()
                    + ", quality='" + snapshot.quality() + "', attrs=" + snapshot.attributes() + "}";
        }
    }
}