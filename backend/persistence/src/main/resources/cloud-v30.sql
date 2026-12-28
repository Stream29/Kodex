-- Shared by fresh initialization and the offline v29 -> v30 migration.
-- Run after users.username and users.email (TEXT COLLATE "C", no default/identity)
-- have been created and populated, PK/FK UUID values have been assigned, and
-- users.display_name values have been trimmed and validated.
-- Caller owns the transaction and sets search_path to <target_schema>, pg_catalog, pg_temp.

DO $v30_pre$
DECLARE
    ns oid := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    c_coll oid := (
        SELECT oid FROM pg_catalog.pg_collation
        WHERE collnamespace = 'pg_catalog'::regnamespace AND collname = 'C'
    );
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') <> 'on' THEN
        RAISE EXCEPTION 'cloud-v30.sql requires standard_conforming_strings = on';
    END IF;
    IF ns IS NULL OR c_coll IS NULL OR (
        SELECT count(*) FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname = 'users' AND c.relkind = 'r'
          AND a.attname IN ('username', 'email') AND NOT a.attisdropped
          AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
          AND a.attcollation = c_coll
          AND a.attidentity = '' AND a.attgenerated = '' AND NOT a.atthasdef
          AND NOT (a.attname = 'email' AND a.attnotnull)
    ) <> 2 THEN
        RAISE EXCEPTION 'Expected users.username and users.email (TEXT COLLATE "C", no default/identity, nullable email) before cloud-v30.sql';
    END IF;
END $v30_pre$;

ALTER TABLE tenants
    ALTER COLUMN tenant_id SET DEFAULT pg_catalog.gen_random_uuid()::text,
    ADD CONSTRAINT tenants_tenant_id_uuid_check CHECK (
        tenant_id COLLATE "C" ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    );

ALTER TABLE users
    ALTER COLUMN user_id SET DEFAULT pg_catalog.gen_random_uuid()::text,
    ALTER COLUMN username SET NOT NULL,
    ADD CONSTRAINT users_user_id_uuid_check CHECK (
        user_id COLLATE "C" ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ),
    ADD CONSTRAINT users_username_key UNIQUE (username),
    ADD CONSTRAINT users_username_check CHECK (
        username ~ '^[a-z0-9][a-z0-9._-]{0,63}$'
        AND username !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ),
    ADD CONSTRAINT users_email_key UNIQUE (email),
    ADD CONSTRAINT users_email_check CHECK (
        email IS NULL
        OR (
            pg_catalog.char_length(email) <= 254
            AND pg_catalog.char_length(pg_catalog.split_part(email, '@', 1)) <= 64
            AND email ~ '^[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*@[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$'
        )
    ),
    ADD CONSTRAINT users_display_name_check CHECK (
        display_name <> ''
        AND pg_catalog.btrim(
            display_name,
            U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000'
        ) = display_name
        AND display_name COLLATE "C" !~ '[\u0001-\u001f\u007f-\u009f]'
    );
