CREATE TABLE ai_agent_run (
    id uuid PRIMARY KEY,
    conversation_id bigint NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
    message_id bigint NOT NULL REFERENCES conversation_message(id) ON DELETE CASCADE,
    request_id uuid NOT NULL,
    state varchar(24) NOT NULL CHECK (state IN ('RUNNING', 'WAITING_USER_INPUT', 'WAITING_APPROVAL', 'COMPLETED', 'FAILED', 'CANCELLED')),
    approval_id uuid REFERENCES ai_tool_call(id) ON DELETE SET NULL,
    rounds integer NOT NULL DEFAULT 0,
    calls integer NOT NULL DEFAULT 0,
    elapsed_ms bigint NOT NULL DEFAULT 0,
    segment_started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE UNIQUE INDEX idx_agent_run_open ON ai_agent_run(conversation_id)
    WHERE state IN ('RUNNING', 'WAITING_USER_INPUT', 'WAITING_APPROVAL');
CREATE INDEX idx_agent_run_conversation ON ai_agent_run(conversation_id, message_id);

CREATE TABLE ai_agent_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    agent_id uuid NOT NULL REFERENCES ai_agent_run(id) ON DELETE CASCADE,
    message_id bigint NOT NULL REFERENCES conversation_message(id) ON DELETE CASCADE,
    kind varchar(12) NOT NULL CHECK (kind IN ('STATE', 'TOOL')),
    state varchar(24) NOT NULL,
    round integer,
    name varchar(48),
    tool_call_id uuid REFERENCES ai_tool_call(id) ON DELETE SET NULL,
    attempt integer,
    elapsed_ms bigint,
    summary varchar(400),
    fingerprint varchar(64),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX idx_agent_event_run ON ai_agent_event(agent_id, id);
CREATE INDEX idx_agent_event_message ON ai_agent_event(message_id);
