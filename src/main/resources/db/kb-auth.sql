CREATE TABLE IF NOT EXISTS public.kb_upload_challenge (
    slot smallint PRIMARY KEY CHECK (slot = 1),
    challenge_id uuid NOT NULL UNIQUE,
    code_hash bytea NOT NULL,
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    attempts integer NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS public.kb_upload_grant (
    token_hash bytea PRIMARY KEY,
    expires_at timestamptz NOT NULL
);
