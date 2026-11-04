-- Новые поля для default-value (только DA / внешние записи)
ALTER TABLE tag ADD COLUMN use_default_value BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE tag ADD COLUMN default_value TEXT;  -- строковое представление, парсится под DataType
ALTER TABLE tag ADD COLUMN default_quality_mode VARCHAR(32) NOT NULL DEFAULT 'KEEP_ORIGINAL';

-- Переменные CALC (JSON)
ALTER TABLE tag ADD COLUMN calc_variables TEXT;  -- {"A":"#Tank1","B":"3.14"}

-- Проверка: defaultQualityMode только из enum
ALTER TABLE tag ADD CONSTRAINT chk_tag_default_quality_mode
    CHECK (default_quality_mode IN ('KEEP_ORIGINAL', 'FORCE_GOOD', 'UNCERTAIN_SUBSTITUTED'));

-- Проверка: calcVariables только для CALC-тегов (опционально, но рекомендуется)
-- CREATE OR REPLACE FUNCTION check_calc_variables() ... ; -- если нужно на уровне БД