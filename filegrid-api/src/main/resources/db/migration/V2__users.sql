-- -----------------------------------------------------------------------------
-- Application users (UI logins). The bootstrap admin from .env keeps working
-- and is NOT stored here; every other login lives in this table.
-- -----------------------------------------------------------------------------
CREATE TABLE app_users (
    id            BIGSERIAL PRIMARY KEY,
    username      TEXT        NOT NULL,
    password_hash TEXT        NOT NULL,          -- BCrypt, never the plain password
    role          TEXT        NOT NULL CHECK (role IN ('FIELD', 'DISPATCH', 'ADMIN', 'USER')),
    enabled       BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by    TEXT        NOT NULL
);
CREATE UNIQUE INDEX uq_app_users_username ON app_users (lower(username));
