ALTER TABLE conversation_message
    ADD COLUMN request_id uuid,
    ADD COLUMN state varchar(16) NOT NULL DEFAULT 'COMPLETE'
        CHECK (state IN ('GENERATING', 'COMPLETE', 'STOPPED', 'FAILED')),
    ADD COLUMN prompt_tokens integer,
    ADD COLUMN completion_tokens integer,
    ADD COLUMN total_tokens integer;

CREATE UNIQUE INDEX idx_chat_request
    ON conversation_message(conversation_id, request_id, role)
    WHERE request_id IS NOT NULL;

CREATE UNIQUE INDEX idx_chat_generation
    ON conversation_message(conversation_id)
    WHERE state = 'GENERATING';

CREATE TABLE ai_model_settings (
    id smallint PRIMARY KEY CHECK (id = 1),
    base_url varchar(512) NOT NULL,
    model_name varchar(160) NOT NULL,
    temperature double precision NOT NULL CHECK (temperature BETWEEN 0 AND 2),
    max_tokens integer NOT NULL CHECK (max_tokens BETWEEN 16 AND 32768),
    stream_usage boolean NOT NULL,
    encrypted_key text,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ai_tool_call (
    id uuid PRIMARY KEY,
    message_id bigint NOT NULL REFERENCES conversation_message(id) ON DELETE CASCADE,
    tool_name varchar(32) NOT NULL,
    arguments jsonb NOT NULL,
    fingerprint varchar(64) NOT NULL,
    state varchar(16) NOT NULL CHECK (state IN ('PENDING', 'EXECUTED', 'CANCELLED', 'FAILED')),
    result jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    decided_at timestamptz,
    UNIQUE (message_id, fingerprint)
);
