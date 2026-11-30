CREATE TABLE IF NOT EXISTS public.kb_import_task (
    task_id uuid PRIMARY KEY,
    task_token_hash char(64) NOT NULL,
    original_name text NOT NULL,
    bucket text NOT NULL,
    object_key text NOT NULL,
    content_type text NOT NULL,
    expected_size bigint NOT NULL CHECK (expected_size > 0),
    state text NOT NULL DEFAULT 'PENDING_UPLOAD',
    upload_mode text NOT NULL CHECK (upload_mode IN ('single', 'multipart')),
    part_size bigint NOT NULL,
    multipart_upload_id text,
    actual_size bigint,
    object_etag text,
    object_version_id text,
    last_error text,
    created_at timestamptz NOT NULL DEFAULT now(),
    ready_at timestamptz,
    expires_at timestamptz NOT NULL DEFAULT now() + interval '24 hours',
    next_check_at timestamptz NOT NULL DEFAULT now() + interval '1 minute',
    UNIQUE (bucket, object_key)
);

CREATE INDEX IF NOT EXISTS kb_import_task_reconcile_idx
    ON public.kb_import_task (next_check_at)
    WHERE state IN ('PENDING_UPLOAD', 'EXPIRED');
CREATE INDEX IF NOT EXISTS kb_import_task_ready_idx
    ON public.kb_import_task (ready_at, task_id)
    WHERE state = 'READY';
