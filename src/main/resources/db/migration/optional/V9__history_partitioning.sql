-- H-3: перевод tag_history в RANGE-партиционирование по ts (месяц, UTC).
-- ВНИМАНИЕ: полное копирование данных. Выполнять в окно обслуживания.

CREATE TABLE tag_history_p (
                               id      BIGSERIAL,
                               tag_id  BIGINT NOT NULL,
                               ts      TIMESTAMPTZ NOT NULL,
                               num     DOUBLE PRECISION,
                               txt     TEXT,
                               quality VARCHAR(64) NOT NULL,
                               PRIMARY KEY (id, ts)          -- ключ партиционирования обязан входить в PK
) PARTITION BY RANGE (ts);

-- Страховка: вставки не упадут, пока месячные партиции ещё не созданы.
CREATE TABLE tag_history_default PARTITION OF tag_history_p DEFAULT;

INSERT INTO tag_history_p (id, tag_id, ts, num, txt, quality)
SELECT id, tag_id, ts, num, txt, quality FROM tag_history;

SELECT setval(pg_get_serial_sequence('tag_history_p', 'id'),
              COALESCE((SELECT MAX(id) FROM tag_history_p), 1));

DROP TABLE tag_history;
ALTER TABLE tag_history_p RENAME TO tag_history;

-- Индексы на партиционированном родителе наследуются всеми партициями.
CREATE INDEX IF NOT EXISTS idx_tag_history_keyset_asc
    ON tag_history (tag_id, ts ASC, id ASC);
CREATE INDEX IF NOT EXISTS idx_tag_history_keyset_desc
    ON tag_history (tag_id, ts DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_tag_history_ts
    ON tag_history (ts);

ANALYZE tag_history;