-- В2: раздельные флаги публикации. Опрос DA не затрагивается.
-- publish_ua=false   → AddressSpaceBuilder не создаёт узлы тегов сервера
-- publish_mqtt=false → MqttPublisherService не публикует теги сервера
-- Аддитивно, идемпотентно; применённые миграции не редактируются.

DO $$
    BEGIN
        IF to_regclass('public.opc_da_connection') IS NULL THEN
            RAISE EXCEPTION 'Таблица opc_da_connection отсутствует — миграция неприменима';
        END IF;
    END $$;

ALTER TABLE opc_da_connection
    ADD COLUMN IF NOT EXISTS publish_ua BOOLEAN NOT NULL DEFAULT TRUE;

ALTER TABLE opc_da_connection
    ADD COLUMN IF NOT EXISTS publish_mqtt BOOLEAN NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN opc_da_connection.publish_ua IS
    'Публиковать теги подключения в OPC UA. На опрос DA не влияет.';
COMMENT ON COLUMN opc_da_connection.publish_mqtt IS
    'Публиковать теги подключения в MQTT. На опрос DA не влияет.';