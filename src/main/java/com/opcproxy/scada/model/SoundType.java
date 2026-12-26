package com.opcproxy.scada.model;

/**
 * Звуковой сигнал. Ранг разрешает ничью, когда два активных правила
 * имеют одинаковый приоритет: сирена пожара важнее зуммера неисправности.
 */
public enum SoundType {
    NONE(0), CUSTOM(1), BEEP_FAULT(2), BEEP_GAS(3), SIREN_FIRE(4);

    private final int rank;

    SoundType(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }
}