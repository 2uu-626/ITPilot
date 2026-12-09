ALTER TABLE ai_agent_run
    ADD COLUMN execution_mode varchar(24) NOT NULL DEFAULT 'SINGLE_AGENT'
        CHECK (execution_mode IN ('MULTI_AGENT', 'SINGLE_AGENT', 'FIXED_WORKFLOW')),
    ADD COLUMN current_agent varchar(48),
    ADD COLUMN dispatches integer NOT NULL DEFAULT 0,
    ADD COLUMN failure_kind varchar(40),
    ADD COLUMN state_snapshot jsonb;

DO $$
DECLARE
    constraint_name text;
BEGIN
    SELECT c.conname INTO constraint_name
    FROM pg_constraint c
    JOIN pg_class t ON t.oid = c.conrelid
    WHERE t.relname = 'ai_agent_event'
      AND c.contype = 'c'
      AND pg_get_constraintdef(c.oid) LIKE '%kind%';
    IF constraint_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE ai_agent_event DROP CONSTRAINT %I', constraint_name);
    END IF;
END $$;

ALTER TABLE ai_agent_event
    ALTER COLUMN kind TYPE varchar(24),
    ALTER COLUMN state TYPE varchar(40),
    ALTER COLUMN summary TYPE varchar(1000),
    ADD CONSTRAINT ai_agent_event_kind_check
        CHECK (kind IN ('STATE', 'TOOL', 'SUPERVISOR', 'AGENT', 'HANDOFF')),
    ADD COLUMN agent_name varchar(48),
    ADD COLUMN target_agent varchar(48),
    ADD COLUMN detail jsonb;
