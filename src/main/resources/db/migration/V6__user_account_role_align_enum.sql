-- Роли приведены к фактическому enum UserRole: ADMIN, OPERATOR, USER.
-- USER — каноническое имя роли «только просмотр» (в UI показывается как VIEWER,
-- логин учётки — viewer). Предыдущая миграция ошибочно разрешила 'VIEWER'
-- и запретила 'USER', из-за чего сидинг viewer падал на chk_user_account_role.

-- 1. Ремонт последствий предыдущей миграции: VIEWER -> USER.
--    Без этого Hibernate не сможет прочитать роль существующих строк.
UPDATE user_account
SET role = 'USER',
    updated_at = now()
WHERE role = 'VIEWER';

-- 2. Прочие/пустые значения — минимальная привилегия.
UPDATE user_account
SET role = 'USER',
    updated_at = now()
WHERE role IS NULL
   OR role NOT IN ('ADMIN', 'OPERATOR', 'USER');

-- 3. Ограничение строго под enum (никаких 'VIEWER' — такого константа нет).
ALTER TABLE user_account DROP CONSTRAINT IF EXISTS chk_user_account_role;

ALTER TABLE user_account
    ADD CONSTRAINT chk_user_account_role
        CHECK (role IN ('ADMIN', 'OPERATOR', 'USER'));