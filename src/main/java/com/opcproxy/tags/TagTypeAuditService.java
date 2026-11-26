package com.opcproxy.tags;

import com.opcproxy.opcda.DaTypeMapper;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Блок 3: аудит типов DA-тегов.
 *
 * <p>Сравнивает объявленный DataType с классом живого значения из реестра.
 * Ловит ровно те дефекты автоимпорта, что видны на стенде:
 * Boolean/Time/числа, объявленные как STRING.
 *
 * <p>Ничего не меняет: печатает готовые UPDATE- statements, чтобы правку
 * можно было проверить глазами перед применением.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TagTypeAuditService {

    private final TagRepository tags;
    private final TagRegistry registry;

    private String lastFingerprint = "";

    private record Mismatch(long id, String name, String itemId,
                            DataType declared, DataType suggested, String liveClass) {}

    @Scheduled(initialDelay = 30_000, fixedDelay = 120_000)
    public void audit() {
        try {
            List<Mismatch> bad = new ArrayList<>();
            int checked = 0, skipped = 0;

            for (Tag t : tags.findAll()) {
                if (t.getSourceType() != SourceType.DA || t.getId() == null) continue;
                var tv = registry.getTagValue(t.getId()).orElse(null);
                Object live = tv == null ? null : tv.getValue();
                if (live == null) { skipped++; continue; }   // нет данных — судить нечем

                checked++;
                if (DaTypeMapper.compatible(t.getDataType(), live)) continue;

                DataType suggested = DaTypeMapper.fromLiveValue(live);
                if (suggested == null || suggested == t.getDataType()) continue;
                bad.add(new Mismatch(t.getId(), t.getName(), t.getSourceItemId(),
                        t.getDataType(), suggested, live.getClass().getSimpleName()));
            }

            StringBuilder fp = new StringBuilder();
            for (Mismatch m : bad) fp.append(m.id()).append(':').append(m.declared()).append(',');
            String fingerprint = fp.toString();
            boolean changed = !fingerprint.equals(lastFingerprint);
            lastFingerprint = fingerprint;

            log.info("TYPE-AUDIT: проверено={} | без данных={} | несоответствий={}",
                    checked, skipped, bad.size());

            if (bad.isEmpty()) return;

            for (Mismatch m : bad) {
                log.warn("TYPE-AUDIT: тег {} '{}' (ItemID '{}') объявлен {} , живое значение {} → ожидается {}",
                        m.id(), m.name(), m.itemId(), m.declared(), m.liveClass(), m.suggested());
            }
            if (changed) {
                StringBuilder sql = new StringBuilder("-- TYPE-AUDIT: исправление типов (проверьте перед применением)\n");
                for (Mismatch m : bad) {
                    sql.append("UPDATE tag SET data_type = '").append(m.suggested())
                            .append("' WHERE id = ").append(m.id())
                            .append(";  -- ").append(m.name()).append('\n');
                }
                log.warn("TYPE-AUDIT: готовые правки:\n{}", sql);
                log.warn("TYPE-AUDIT: после применения UPDATE перезапустите шлюз либо сохраните "
                        + "любой тег — TagConfigChangedEvent перерегистрирует цепочку и узлы UA");
            }
        } catch (Exception e) {
            log.warn("TYPE-AUDIT failed: {}", e.getMessage());
        }
    }
}