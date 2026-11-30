-- Each row owns one retired RustFS key. Retaining the task ID also prevents a late
-- registration retry from assigning that same key to a new document.
CREATE TABLE IF NOT EXISTS public.kb_deleted_object (
    task_id uuid PRIMARY KEY,
    document_id uuid NOT NULL,
    bucket text NOT NULL,
    object_key text NOT NULL,
    multipart_upload_id text,
    cleaned_at timestamptz,
    next_check_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS kb_deleted_object_document_idx ON public.kb_deleted_object (document_id);
CREATE INDEX IF NOT EXISTS kb_deleted_object_due_idx ON public.kb_deleted_object (bucket, next_check_at);
