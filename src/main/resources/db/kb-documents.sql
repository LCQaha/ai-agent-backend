-- The initializer runs this migration once, under a transaction and an advisory lock.
CREATE TABLE public.kb_document (
    document_id uuid PRIMARY KEY,
    kb_id text NOT NULL,
    relative_path text NOT NULL,
    current_task_id uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (kb_id, relative_path)
);

ALTER TABLE public.kb_import_task
    ALTER COLUMN created_at SET DEFAULT clock_timestamp(),
    ADD COLUMN document_id uuid REFERENCES public.kb_document(document_id),
    ADD COLUMN base_task_id uuid,
    ADD COLUMN disposition text,
    ADD COLUMN expected_sha256 text CHECK (expected_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN verified_sha256 text CHECK (verified_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN verified_at timestamptz;

-- Old uploads did not record paths. Keep every ambiguous name as a separate document.
WITH old_files AS (
    SELECT t.*, normalize(original_name, NFC) AS name,
           count(*) OVER (PARTITION BY normalize(original_name, NFC)) AS copies
    FROM public.kb_import_task t
)
INSERT INTO public.kb_document (document_id, kb_id, relative_path, current_task_id, created_at, updated_at)
SELECT task_id, 'cosmetics',
       CASE WHEN copies = 1 AND name NOT IN ('待归档', '.', '..') AND name !~ '^[A-Za-z]:' THEN name
            ELSE '待归档/' || task_id::text || '/' ||
                 CASE WHEN name IN ('.', '..') THEN 'source' ELSE name END END,
       CASE WHEN state = 'READY' THEN task_id END, created_at, coalesce(ready_at, created_at)
FROM old_files;

UPDATE public.kb_import_task SET document_id = task_id;
ALTER TABLE public.kb_import_task ALTER COLUMN document_id SET NOT NULL;
ALTER TABLE public.kb_import_task ADD UNIQUE (document_id, task_id);
ALTER TABLE public.kb_document ADD FOREIGN KEY (document_id, current_task_id)
    REFERENCES public.kb_import_task (document_id, task_id);
ALTER TABLE public.kb_import_task ADD FOREIGN KEY (document_id, base_task_id)
    REFERENCES public.kb_import_task (document_id, task_id);
CREATE INDEX kb_import_document_history_idx ON public.kb_import_task (document_id, created_at DESC, task_id DESC);
DROP INDEX public.kb_import_task_reconcile_idx;
CREATE INDEX kb_import_task_reconcile_idx ON public.kb_import_task (next_check_at)
    WHERE state IN ('PENDING_UPLOAD', 'VERIFYING', 'EXPIRED');
