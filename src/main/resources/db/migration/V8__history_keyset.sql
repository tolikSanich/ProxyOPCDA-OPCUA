-- H-1: keyset-пагинация (ts, id) вместо OFFSET.
CREATE INDEX IF NOT EXISTS idx_tag_history_keyset_asc
    ON tag_history (tag_id, ts ASC, id ASC);

CREATE INDEX IF NOT EXISTS idx_tag_history_keyset_desc
    ON tag_history (tag_id, ts DESC, id DESC);

-- Retention удаляет по ts без tag_id — нужен отдельный индекс.
CREATE INDEX IF NOT EXISTS idx_tag_history_ts
    ON tag_history (ts);

-- Префикс (tag_id, ts DESC) покрыт idx_tag_history_keyset_desc.
DROP INDEX IF EXISTS idx_tag_history_tag_ts;