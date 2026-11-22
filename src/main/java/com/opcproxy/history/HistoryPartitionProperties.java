package com.opcproxy.history;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** H-3: управление месячными партициями tag_history. */
@Data
@Component
@ConfigurationProperties(prefix = "app.history.partition")
public class HistoryPartitionProperties {

    /** Создавать/удалять партиции (только если таблица реально партиционирована). */
    private boolean enabled = true;

    /** Сколько месяцев вперёд создавать заранее. */
    private int precreateMonths = 3;

    /**
     * Удалять старые строки, попавшие в DEFAULT-партицию
     * (в норме там пусто — месячные создаются заранее).
     */
    private boolean cleanupDefaultPartition = true;

    /** Расписание обслуживания партиций. */
    private String cron = "0 15 3 * * *";
}