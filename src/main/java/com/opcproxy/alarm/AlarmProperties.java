package com.opcproxy.alarm;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** H-6: настройки журнала алармов. */
@Data
@Component
@ConfigurationProperties(prefix = "app.alarm")
public class AlarmProperties {

    /** Включить регистрацию событий. */
    private boolean enabled = true;

    /** Период опроса атрибутов аларма в реестре, мс. */
    private long sampleMs = 500;

    /** Период обновления списка тегов с уставками, мс. */
    private long tagRefreshMs = 10_000;

    /** Глубина журнала, суток. */
    private int retentionDays = 90;

    /** Максимум строк в выборке журнала. */
    private int maxRows = 5000;
}