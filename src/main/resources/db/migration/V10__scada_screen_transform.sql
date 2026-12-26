-- V10: смещение подложки и её фиксация.
-- Фигуры живут в shapes_json (TEXT) — поле locked добавляется в DTO без миграции.
ALTER TABLE scada_screen ADD COLUMN IF NOT EXISTS background_x       DOUBLE PRECISION NOT NULL DEFAULT 0;
ALTER TABLE scada_screen ADD COLUMN IF NOT EXISTS background_y       DOUBLE PRECISION NOT NULL DEFAULT 0;
ALTER TABLE scada_screen ADD COLUMN IF NOT EXISTS background_locked  BOOLEAN          NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN scada_screen.background_x      IS 'Смещение подложки по X; фигуры сдвигаются вместе с ней';
COMMENT ON COLUMN scada_screen.background_y      IS 'Смещение подложки по Y';
COMMENT ON COLUMN scada_screen.background_locked IS 'true = подложка зафиксирована (перенос запрещён)';