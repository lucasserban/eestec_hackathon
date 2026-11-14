-- Extra roles (field teams, dispatchers). Kept as a new migration because V2 was
-- already applied on existing databases and Flyway forbids editing applied migrations.
ALTER TABLE app_users DROP CONSTRAINT IF EXISTS app_users_role_check;
ALTER TABLE app_users ADD CONSTRAINT app_users_role_check
    CHECK (role IN ('FIELD', 'DISPATCH', 'ADMIN', 'USER'));
