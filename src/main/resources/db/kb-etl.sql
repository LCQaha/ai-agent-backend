-- A task is an immutable RustFS version. Retiring it cascades to staged and published chunks alike.
CREATE TABLE IF NOT EXISTS public.kb_etl_job (
    task_id uuid PRIMARY KEY,
    document_id uuid NOT NULL,
    state text NOT NULL CHECK (state IN ('QUEUED', 'PROCESSING', 'INDEXED', 'FAILED')),
    model text NOT NULL,
    run_id uuid,
    lease_until timestamptz,
    queued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    chunk_count integer NOT NULL DEFAULT 0,
    last_error text,
    FOREIGN KEY (document_id, task_id) REFERENCES public.kb_import_task(document_id, task_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS kb_etl_pending ON public.kb_etl_job(model, queued_at)
    WHERE state IN ('QUEUED', 'PROCESSING');

CREATE TABLE IF NOT EXISTS public.kb_etl_chunk (
    task_id uuid NOT NULL REFERENCES public.kb_etl_job(task_id) ON DELETE CASCADE,
    ordinal integer NOT NULL,
    text_content text NOT NULL,
    section text NOT NULL,
    line_start integer NOT NULL,
    line_end integer NOT NULL,
    embedding vector NOT NULL,
    PRIMARY KEY (task_id, ordinal)
);

-- The upload profile can remain enabled after workers are switched off. A change of current version
-- must still retire its entire old index, even when no ETL listener is installed in that JVM.
CREATE OR REPLACE FUNCTION public.kb_retire_replaced_index()
RETURNS trigger LANGUAGE plpgsql AS '
BEGIN
    DELETE FROM public.kb_etl_job WHERE task_id = OLD.current_task_id;
    RETURN NEW;
END';
CREATE OR REPLACE TRIGGER kb_retire_replaced_index
    AFTER UPDATE OF current_task_id ON public.kb_document
    FOR EACH ROW WHEN (OLD.current_task_id IS NOT NULL AND OLD.current_task_id IS DISTINCT FROM NEW.current_task_id)
    EXECUTE FUNCTION public.kb_retire_replaced_index();
