-- =============================================================================
-- V2__add_fk_indexes.sql — индексы FK-колонок + поддержка экрана Audit (ТЗ §5.9).
-- В дампе V1 индексов на FK нет (Hibernate их не создаёт): deleteByConnection(),
-- findAllByUserOpcId() и фильтры аудита росли бы в seq-scan.
-- Имена НЕ в стиле uk.../fk... (сгенерированных Hibernate): это наши объекты,
-- управляемые миграциями — читаемое имя = читаемая история.
-- =============================================================================

-- Теги по подключению (cascade-удаление сервера, выборка detail-грида)
create index idx_tag_connection_id on tag (connection_id);

-- Теги по профилю (проверка использования перед удалением профиля)
create index idx_tag_interval_profile_id on tag (interval_profile_id);

-- Привязки по учётке (RESTRICT-проверка при удалении UserOpc)
create index idx_binding_user_opc_id on opc_da_connection_user_opc (user_opc_id);

-- Экран Audit: фильтр «объект + id» и сортировка/диапазон по времени
create index idx_audit_entity on audit_log (entity_type, entity_id);
create index idx_audit_timestamp on audit_log ("timestamp");