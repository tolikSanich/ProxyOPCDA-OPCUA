package com.opcproxy.simulation;

/** P0-22: режим симуляции тега. */
public enum SimulationMode {
    /** Постоянное значение (поле value). */
    CONSTANT,
    /** Случайное значение в [min, max] на каждом тике. */
    RANDOM,
    /** Линейный ramp: min → max → min… с шагом (max-min)/20 за тик. */
    RAMP
}