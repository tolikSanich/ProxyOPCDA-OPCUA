-- H-4b: признак имитации на уровне строки архива.
ALTER TABLE tag_history ADD COLUMN IF NOT EXISTS sim BOOLEAN NOT NULL DEFAULT FALSE;
COMMENT ON COLUMN tag_history.sim IS 'Значение получено из симулятора (TagValueSnapshot.simulated)';