-- MINI-ТЗ §4.4 / AU-02, AU-03: контекст операции в журнале аудита.
--   correlation_id — объединяет строки одной массовой операции (импорт CSV,
--                    массовая привязка) в один логический акт;
--   source         — origin действия: UI / REST / IMPORT / SYSTEM;
--   entity_name    — имя объекта на момент операции (журнал переживает
--                    переименование и удаление сущности).
-- Additive + идемпотентно: ADD COLUMN IF NOT EXISTS / CREATE INDEX IF NOT EXISTS.
-- Исторические строки получают NULL — это корректно, контекст тогда не фиксировался.

ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(64);
ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS source         VARCHAR(16);
ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS entity_name    VARCHAR(255);

-- Группировка строк одной операции (AU-03) и фильтр по источнику.
CREATE INDEX IF NOT EXISTS idx_audit_correlation
    ON audit_log (correlation_id) WHERE correlation_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_audit_source_ts
    ON audit_log (source, timestamp DESC);

COMMENT ON COLUMN audit_log.correlation_id IS 'ID массовой операции: строки одного импорта/привязки shareят его';
COMMENT ON COLUMN audit_log.source         IS 'Origin: UI / REST / IMPORT / SYSTEM';
COMMENT ON COLUMN audit_log.entity_name    IS 'Имя объекта на момент операции (не зависит от текущего имени сущности)';