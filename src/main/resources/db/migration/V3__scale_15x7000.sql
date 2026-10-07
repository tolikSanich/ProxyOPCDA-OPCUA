-- =============================================================================
-- V3__scale_15x7000.sql — масштаб 15 серверов / 6000-7000 тегов
-- (ТЗ 5.0 §6 «Масштаб», НФТ-06; ревизия S-3/S-4/S-7).
-- Дублей с V2 НЕТ: connection_id/аудит-индексы уже там (ФТ-DB-03: V2 неизменяем).
-- =============================================================================

-- 1) S-7/автоимпорт: description = путь узла браузинга, sourceItemId до 512 симв.,
--    а колонка varchar(255) — длинные пути рвали INSERT, атомарный режим (Q-10)
--    откатывал весь импорт. Entity: @Column(name = "description", length = 1024)
--    (Hibernate validate сверяет ТИП, не длину — рассинхрона не будет).
ALTER TABLE tag ALTER COLUMN description TYPE varchar(1024);

-- 2) S-3: MQTT-снапшот каждые 5 c — только publish_mqtt=true.
--    Частичный индекс: при десятках публикуемых из 7000 — крошечный и точный.
CREATE INDEX IF NOT EXISTS idx_tag_publish_mqtt
    ON tag (id) WHERE publish_mqtt AND enabled;

-- 3) S-4: кеш CALC-тегов каждые 5 c (findActiveCalc) + валидатор формул.
CREATE INDEX IF NOT EXISTS idx_tag_calc_active
    ON tag (id) WHERE source_type = 'CALC' AND enabled;

-- 4) Решение (фиксация, без DDL): findActiveDaByConnection покрывается
--    idx_tag_connection_id из V2 — селективности ~1/15 достаточно.