-- Root Compose previously applied 0001 directly with psql. Record that baseline
-- only for databases with the complete initial schema and no migration history.
DO $baseline$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtext('ecommerce.auth-legacy-baseline'));
    IF to_regclass('public.schema_migrations') IS NOT NULL THEN
        LOCK TABLE public.schema_migrations IN EXCLUSIVE MODE;
        IF EXISTS (SELECT 1 FROM public.schema_migrations) THEN
            RETURN;
        END IF;
    END IF;

    IF to_regnamespace('auth') IS NULL THEN
        RETURN;
    END IF;

    IF to_regclass('auth.accounts') IS NULL
        OR to_regclass('auth.account_roles') IS NULL
        OR to_regclass('auth.refresh_tokens') IS NULL
        OR to_regclass('auth.jwt_keys') IS NULL
        OR to_regclass('auth.idx_accounts_hard_delete') IS NULL THEN
        RAISE EXCEPTION 'Auth schema is incomplete. Restore or complete the initial migration before starting Auth.';
    END IF;

    CREATE TABLE IF NOT EXISTS public.schema_migrations (
        version bigint PRIMARY KEY,
        dirty boolean NOT NULL
    );
    INSERT INTO public.schema_migrations (version, dirty)
    VALUES (1, false)
    ON CONFLICT (version) DO NOTHING;
END;
$baseline$;
