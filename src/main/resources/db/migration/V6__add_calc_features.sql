-- src/main/resources/db/migration/V3__add_calc_features.sql

-- Поля для значения по умолчанию (уже есть в entity, но проверим)
-- ALTER TABLE tag ADD COLUMN IF NOT EXISTS use_default_value BOOLEAN NOT NULL DEFAULT false;
-- ALTER TABLE tag ADD COLUMN IF NOT EXISTS default_value TEXT;
-- ALTER TABLE tag ADD COLUMN IF NOT EXISTS default_quality_mode VARCHAR(32) NOT NULL DEFAULT 'KEEP_ORIGINAL';

-- Поле для переменных CALC A..Z
ALTER TABLE tag ADD COLUMN IF NOT EXISTS calc_variables TEXT;

COMMENT ON COLUMN tag.calc_variables IS 'JSON: {"A":"#TagName","B":"100"} для CALC-тегов';
COMMENT ON COLUMN tag.use_default_value IS 'Использовать значение по умолчанию при Bad/Uncertain';
COMMENT ON COLUMN tag.default_value IS 'Значение по умолчанию (парсится под DataType)';
COMMENT ON COLUMN tag.default_quality_mode IS 'Режим качества: KEEP_ORIGINAL | FORCE_GOOD | UNCERTAIN_SUBSTITUTED';