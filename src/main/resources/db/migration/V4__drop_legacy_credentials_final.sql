-- src/main/resources/db/migration/V4__drop_legacy_credentials_final.sql
DO
$$
    DECLARE
        has_cols  boolean;
        n_legacy  integer;
        n_unbound integer;
    BEGIN
        SELECT EXISTS (SELECT 1
                       FROM information_schema.columns
                       WHERE table_name = 'opc_da_connection'
                         AND column_name = 'username')
        INTO has_cols;
        IF NOT has_cols THEN
            RAISE NOTICE 'Колонки legacy-кредов уже удалены — пропуск';
            RETURN;
        END IF;

        EXECUTE 'SELECT count(*) FROM opc_da_connection
             WHERE username IS NOT NULL AND username <> ''''' INTO n_legacy;
        IF n_legacy > 0 THEN
            RAISE EXCEPTION 'Этап 9 не завершён: % подключений с legacy-кредами', n_legacy;
        END IF;

        SELECT count(*)
        INTO n_unbound
        FROM opc_da_connection c
        WHERE c.enabled = true
          AND NOT EXISTS (SELECT 1
                          FROM opc_da_connection_user_opc b
                          WHERE b.opc_da_connection_id = c.id);
        IF n_unbound > 0 THEN
            RAISE EXCEPTION 'Этап 9 не завершён: % включённых подключений без привязки', n_unbound;
        END IF;

        EXECUTE 'ALTER TABLE opc_da_connection DROP COLUMN IF EXISTS username';
        EXECUTE 'ALTER TABLE opc_da_connection DROP COLUMN IF EXISTS password_encrypted';
    END
$$;