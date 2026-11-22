package com.opcproxy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "app.history")
public class HistoryProperties {

    private boolean enabled = true;
    private long sampleMs = 1000;
    private int retentionDays = 30;
    private int batchSize = 500;

    /** Жёсткий предел значений на узел за одну операцию HistoryRead (0 = без предела). */
    private int maxValuesPerNode = 10000;

    /** Страница по умолчанию, если клиент не задал numValuesPerNode. */
    private int defaultPageSize = 5000;

    /** Per-Session лимит continuation points (ServerCapabilities.MaxHistoryContinuationPoints). */
    private int maxContinuationPointsPerSession = 250;

    /** Глобальный предел continuation points (защита памяти процесса). */
    private int maxContinuationPointsGlobal = 10000;

    /** Максимум интервалов в ReadProcessed. */
    private int maxProcessedIntervals = 10000;

    /** Максимум сэмплов для TimeAverage (расчёт в Java). */
    private int processedMaxSamples = 200000;

    /** Минимальный интервал ReadProcessed, мс. */
    private double minProcessingIntervalMs = 1.0;
}