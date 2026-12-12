-- RBAC: допустимые роли приведены к фактическому enum UserRole
-- (ADMIN / OPERATOR / VIEWER). Ранняя миграция разрешала только легаси-набор,
-- из-за чего сидинг operator/viewer падал на chk_user_account_role
-- и приложение не стартовало на пустой БД.

-- 1. Легаси-значения приводим к минимальной привилегии.
--    Если в вашей истории 'USER' означал оператора — замените 'VIEWER' на 'OPERATOR'.
UPDATE user_account
SET role = 'VIEWER',
    updated_at = now()
WHERE role IS NULL
   OR role NOT IN ('ADMIN', 'OPERATOR', 'VIEWER');

-- 2. Пересоздаём ограничение под текущий набор ролей.
ALTER TABLE user_account DROP CONSTRAINT IF EXISTS chk_user_account_role;

ALTER TABLE user_account
    ADD CONSTRAINT chk_user_account_role
        CHECK (role IN ('ADMIN', 'OPERATOR', 'VIEWER'));