-- src/main/resources/db/migration/V8__history.sql
CREATE TABLE tag_history (
                             id       BIGSERIAL PRIMARY KEY,
                             tag_id   BIGINT NOT NULL,
                             ts       TIMESTAMPTZ NOT NULL,
                             num      DOUBLE PRECISION,
                             txt      TEXT,
                             quality  VARCHAR(64) NOT NULL
);
CREATE INDEX idx_tag_history_tag_ts ON tag_history (tag_id, ts DESC);

ALTER TABLE tag ADD COLUMN historize BOOLEAN NOT NULL DEFAULT FALSE;

-- Опционально (TimescaleDB): раскомментируйте при наличии расширения
-- SELECT create_hypertable('tag_history', 'ts', if_not_exists => TRUE);