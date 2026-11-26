-- Этап 9: бэкап legacy-кредов перед очисткой opc_da_connection.
-- Позволяет откатить перенос без восстановления всей БД.
CREATE TABLE IF NOT EXISTS legacy_credential_backup
(
    connection_id      bigint PRIMARY KEY,
    connection_name    varchar(255) NOT NULL,
    username           varchar(255),
    password_encrypted varchar(255),
    domain             varchar(255),
    user_opc_id        bigint,
    binding_id         bigint,
    migrated_at        timestamp with time zone NOT NULL DEFAULT now(),
    migrated_by        varchar(128)
);

COMMENT ON TABLE legacy_credential_backup IS
    'Этап 9: исходные legacy-креды подключений; хранить до подтверждения стабильности, затем удалить таблицу';