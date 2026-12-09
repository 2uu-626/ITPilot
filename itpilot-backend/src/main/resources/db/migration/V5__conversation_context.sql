ALTER TABLE conversation_message ADD CONSTRAINT uq_context_message_scope UNIQUE (conversation_id, id);

CREATE TABLE conversation_context_summary (
    conversation_id bigint NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
    first_message_id bigint NOT NULL,
    last_message_id bigint NOT NULL,
    summary text NOT NULL,
    message_count integer NOT NULL CHECK (message_count > 0),
    embedding vector,
    embedding_revision bigint,
    embedding_space text,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (conversation_id, last_message_id),
    FOREIGN KEY (conversation_id, first_message_id) REFERENCES conversation_message(conversation_id, id) ON DELETE CASCADE,
    FOREIGN KEY (conversation_id, last_message_id) REFERENCES conversation_message(conversation_id, id) ON DELETE CASCADE,
    CHECK (first_message_id <= last_message_id),
    CHECK ((embedding IS NULL AND embedding_revision IS NULL AND embedding_space IS NULL)
        OR (embedding IS NOT NULL AND embedding_revision IS NOT NULL AND embedding_space IS NOT NULL))
);

CREATE TABLE conversation_context_trace (
    conversation_id bigint NOT NULL,
    message_id bigint PRIMARY KEY,
    trace jsonb NOT NULL,
    FOREIGN KEY (conversation_id, message_id) REFERENCES conversation_message(conversation_id, id) ON DELETE CASCADE
);
