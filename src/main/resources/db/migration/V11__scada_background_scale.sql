-- V11: масштаб подложки.
-- Отдельной версией, потому что V10 уже применена в редакции без
-- background_scale, а применённые миграции не редактируются (Flyway checksum).
ALTER TABLE scada_screen
    ADD COLUMN IF NOT EXISTS background_scale DOUBLE PRECISION NOT NULL DEFAULT 1;

COMMENT ON COLUMN scada_screen.background_scale IS
    'Масштаб подложки (растягивание пропорциональное); 1 = исходный размер';