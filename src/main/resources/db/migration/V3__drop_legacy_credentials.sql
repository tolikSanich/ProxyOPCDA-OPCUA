-- =============================================================================
-- Этап 9 (финал): физическое удаление legacy-кредов из opc_da_connection.
--
-- ПРЕДУСЛОВИЯ (проверяются ниже):
--   1. все подключения с legacy-кредами перенесены (/credentials-migration);
--   2. у каждого включённого подключения есть привязка к user_opc;
--   3. поля в OpcDaConnection помечены @Transient (иначе validate упадёт).
-- =============================================================================

DO $$
    DECLARE
        has_cols boolean;
        n_legacy integer;
        n_unbound integer;
    BEGIN
        SELECT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_name = 'opc_da_connection' AND column_name = 'username')
        INTO has_cols;

        IF NOT has_cols THEN
            RAISE NOTICE 'Этап 9: колонки уже удалены — миграция пропущена';
            RETURN;
        END IF;

        EXECUTE 'SELECT count(*) FROM opc_da_connection
             WHERE username IS NOT NULL AND username <> ''''' INTO n_legacy;
        IF n_legacy > 0 THEN
            RAISE EXCEPTION
                'Этап 9 не завершён: % подключений с legacy-кредами. Выполните /credentials-migration',
                n_legacy;
        END IF;

        SELECT count(*) INTO n_unbound
        FROM opc_da_connection c
        WHERE c.enabled = true
          AND NOT EXISTS (SELECT 1 FROM opc_da_connection_user_opc b
                          WHERE b.opc_da_connection_id = c.id);
        IF n_unbound > 0 THEN
            RAISE EXCEPTION
                'Этап 9 не завершён: % включённых подключений без привязки к user_opc',
                n_unbound;
        END IF;

        EXECUTE 'ALTER TABLE opc_da_connection DROP COLUMN IF EXISTS username';
        EXECUTE 'ALTER TABLE opc_da_connection DROP COLUMN IF EXISTS password_encrypted';
        RAISE NOTICE 'Этап 9: колонки username/password_encrypted удалены';
    END $$;

COMMENT ON TABLE opc_da_connection IS
    'OPC DA подключение. Креды — только через opc_da_connection_user_opc → user_opc (Этап 9)';