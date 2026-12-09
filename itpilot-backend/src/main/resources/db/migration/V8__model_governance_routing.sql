CREATE TABLE ai_chat_model (
    id varchar(64) PRIMARY KEY,
    name varchar(120) NOT NULL,
    provider varchar(80) NOT NULL DEFAULT 'OpenAI-Compatible',
    base_url varchar(512) NOT NULL,
    model_name varchar(160) NOT NULL,
    encrypted_key text,
    temperature double precision NOT NULL DEFAULT 0.3 CHECK (temperature BETWEEN 0 AND 2),
    max_tokens integer NOT NULL DEFAULT 4096 CHECK (max_tokens BETWEEN 16 AND 32768),
    context_window integer NOT NULL DEFAULT 16384 CHECK (context_window BETWEEN 4096 AND 262144),
    stream_usage boolean NOT NULL DEFAULT true,
    supports_function_calling boolean NOT NULL DEFAULT true,
    supports_sse boolean NOT NULL DEFAULT true,
    supports_structured_output boolean NOT NULL DEFAULT true,
    priority integer NOT NULL DEFAULT 100 CHECK (priority BETWEEN 1 AND 1000),
    enabled boolean NOT NULL DEFAULT true,
    is_default boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO ai_chat_model (
    id, name, provider, base_url, model_name, encrypted_key,
    temperature, max_tokens, context_window, stream_usage,
    supports_function_calling, supports_sse, supports_structured_output,
    priority, enabled, is_default
)
SELECT
    'default-chat',
    '默认对话模型',
    CASE
        WHEN lower(base_url) LIKE '%siliconflow%' THEN 'SiliconFlow'
        WHEN lower(base_url) LIKE '%openai%' THEN 'OpenAI'
        WHEN lower(base_url) LIKE '%127.0.0.1%' OR lower(base_url) LIKE '%localhost%' THEN 'Local-Fixture'
        ELSE 'OpenAI-Compatible'
    END,
    base_url,
    model_name,
    encrypted_key,
    temperature,
    max_tokens,
    16384,
    stream_usage,
    true,
    true,
    true,
    1,
    true,
    true
FROM ai_model_settings
WHERE id = 1
ON CONFLICT (id) DO NOTHING;

CREATE TABLE ai_model_routing_rule (
    role varchar(40) PRIMARY KEY,
    primary_model_id varchar(64) REFERENCES ai_chat_model(id) ON DELETE SET NULL,
    fallback_model_id varchar(64) REFERENCES ai_chat_model(id) ON DELETE SET NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO ai_model_routing_rule (role, primary_model_id, fallback_model_id)
SELECT role_name, (SELECT id FROM ai_chat_model WHERE id = 'default-chat' LIMIT 1), NULL
FROM (VALUES
    ('DIRECT_CHAT'),
    ('INTENT_ROUTING'),
    ('SUPERVISOR'),
    ('KNOWLEDGE_AGENT'),
    ('DIAGNOSTIC_AGENT'),
    ('TICKET_AGENT'),
    ('HISTORY_SUMMARY'),
    ('FINAL_SYNTHESIS')
) AS roles(role_name)
ON CONFLICT (role) DO NOTHING;

CREATE TABLE ai_model_call_log (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    trace_id varchar(64) NOT NULL,
    conversation_id bigint,
    message_id bigint,
    agent_run_id uuid,
    execution_mode varchar(24),
    agent_name varchar(48),
    task_role varchar(40) NOT NULL,
    model_id varchar(64) NOT NULL,
    model_name varchar(160) NOT NULL,
    provider varchar(80) NOT NULL,
    status varchar(24) NOT NULL CHECK (status IN ('SUCCESS', 'FAILED', 'CIRCUIT_OPEN', 'CANCELLED')),
    failure_kind varchar(40),
    error_message varchar(500),
    http_status integer,
    latency_ms bigint NOT NULL DEFAULT 0,
    first_token_ms bigint,
    actual_prompt_tokens integer,
    actual_completion_tokens integer,
    actual_total_tokens integer,
    estimated_input_tokens integer,
    retry_attempt integer NOT NULL DEFAULT 0,
    is_fallback boolean NOT NULL DEFAULT false,
    fallback_from_model_id varchar(64),
    circuit_state varchar(24) NOT NULL DEFAULT 'CLOSED',
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX idx_model_call_log_created ON ai_model_call_log(created_at DESC);
CREATE INDEX idx_model_call_log_model ON ai_model_call_log(model_id, created_at DESC);
CREATE INDEX idx_model_call_log_trace ON ai_model_call_log(trace_id);

DO $$
DECLARE
    constraint_name text;
BEGIN
    SELECT c.conname INTO constraint_name
    FROM pg_constraint c
    JOIN pg_class t ON t.oid = c.conrelid
    WHERE t.relname = 'ai_agent_run'
      AND c.contype = 'c'
      AND pg_get_constraintdef(c.oid) LIKE '%execution_mode%';
    IF constraint_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE ai_agent_run DROP CONSTRAINT %I', constraint_name);
    END IF;
END $$;

ALTER TABLE ai_agent_run
    ADD CONSTRAINT ai_agent_run_execution_mode_check
        CHECK (execution_mode IN ('AUTO', 'DIRECT_CHAT', 'KNOWLEDGE_RAG', 'SINGLE_AGENT', 'MULTI_AGENT', 'FIXED_WORKFLOW')),
    ADD COLUMN trace_id varchar(64),
    ADD COLUMN requested_mode varchar(24),
    ADD COLUMN route_reason varchar(400),
    ADD COLUMN route_elapsed_ms bigint,
    ADD COLUMN used_model_id varchar(64),
    ADD COLUMN used_model_name varchar(160),
    ADD COLUMN used_provider varchar(80),
    ADD COLUMN first_token_ms bigint,
    ADD COLUMN retry_count integer NOT NULL DEFAULT 0,
    ADD COLUMN circuit_breaks integer NOT NULL DEFAULT 0,
    ADD COLUMN fallback_count integer NOT NULL DEFAULT 0;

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
    ADD CONSTRAINT ai_agent_event_kind_check
        CHECK (kind IN ('STATE', 'TOOL', 'SUPERVISOR', 'AGENT', 'HANDOFF', 'ROUTER', 'MODEL'));
