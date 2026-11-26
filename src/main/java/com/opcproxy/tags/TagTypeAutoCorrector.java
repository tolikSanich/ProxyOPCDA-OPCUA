package com.opcproxy.tags;

import com.opcproxy.opcda.DaTypeMapper;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.Set;

/**
 * Блок 3: самокоррекция типов DA-тегов.
 *
 * <p>Автоимпорт на серверах без CanonicalDataType (opcserversim, часть
 * Matrikon) ставит STRING там, где фактически Boolean / число / дата.
 * Значение в реестре при этом приходит правильного класса — по нему и
 * восстанавливаем тип.
 *
 * <p>Узкие правила, чтобы не перебивать намеренный выбор оператора:
 * <ul>
 *   <li>только DA-теги, только объявленный STRING;</li>
 *   <li>только несимулированные (у симулятора значение приводится к
 *       объявленному типу — сравнение было бы циклическим);</li>
 *   <li>живое значение — Boolean, Number или дата (не String);</li>
 *   <li>одна правка на тег за сессию: если оператор вернул STRING обратно,
 *       второй раз не переписываем;</li>
 *   <li>не более {@code maxPerRun} правок за проход.</li>
 * </ul>
 *
 * <p>После правок публикуется TagConfigChangedEvent(null, null): реестр
 * перерегистрирует цепочку, AddressSpaceBuilder пересоздаст узлы с новым
 * DataType, AssetStatsService пересчитает статистику.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TagTypeAutoCorrector {

    private final TagRepository tags;
    private final TagRegistry registry;
    private final ApplicationEventPublisher events;

    @Value("${app.tags.auto-type-correct.enabled:true}")
    private boolean enabled;

    @Value("${app.tags.auto-type-correct.max-per-run:50}")
    private int maxPerRun;

    /** Уже исправленные теги — защита от «войны» с оператором. */
    private final Set<Long> corrected = new HashSet<>();

    @Scheduled(initialDelay = 40_000, fixedDelay = 60_000)
    @Transactional
    public void correct() {
        if (!enabled) return;
        try {
            int fixed = 0;
            for (Tag probe : tags.findAll()) {
                if (fixed >= maxPerRun) break;
                if (probe.getSourceType() != SourceType.DA) continue;
                if (probe.getDataType() != DataType.STRING) continue;
                if (Boolean.TRUE.equals(probe.getSimulated())) continue;
                if (probe.getId() == null || corrected.contains(probe.getId())) continue;

                var tv = registry.getTagValue(probe.getId()).orElse(null);
                Object live = tv == null ? null : tv.getValue();
                if (live == null || live instanceof String) continue;

                DataType actual = DaTypeMapper.fromLiveValue(live);
                if (actual == null || actual == DataType.STRING) continue;

                // перечитываем под транзакцией: версия @Version могла измениться
                Tag t = tags.findById(probe.getId()).orElse(null);
                if (t == null || t.getDataType() != DataType.STRING) continue;

                DataType was = t.getDataType();
                t.setDataType(actual);
                tags.save(t);
                corrected.add(t.getId());
                fixed++;

                log.warn("TYPE-FIX: тег {} '{}' (ItemID '{}'): {} → {} "
                                + "(живое значение {}, {})",
                        t.getId(), t.getName(), t.getSourceItemId(), was, actual,
                        live.getClass().getSimpleName(), live);
            }

            if (fixed > 0) {
                log.warn("TYPE-FIX: исправлено типов: {} — публикую пересборку "
                        + "цепочки/узлов UA/статистики", fixed);
                events.publishEvent(new TagConfigChangedEvent(null, null));
                log.warn("TYPE-FIX: архив до момента правки хранит значения в txt "
                        + "(как STRING); новые точки пойдут в num. Старые строки "
                        + "tag_history не переписываются.");
            }
        } catch (Exception e) {
            log.warn("TYPE-FIX failed: {}", e.getMessage());
        }
    }
}