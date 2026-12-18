-- V4: Async ingestion jobs and multi-turn conversation history with FORCE RLS.
-- Follows V3 RLS checklist:
--   1. tenant_id NOT NULL
--   2. ENABLE ROW LEVEL SECURITY
--   3. FORCE ROW LEVEL SECURITY
--   4. CREATE POLICY ... FOR ALL TO PUBLIC
--   5. GRANT DML to app_rw

CREATE TABLE ingestion_job (
    job_id UUID PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    owner_user_id VARCHAR(128) NOT NULL,
    acl_groups TEXT[] NOT NULL DEFAULT '{}',
    document_id UUID,
    file_name VARCHAR(255),
    content_type VARCHAR(100),
    file_size BIGINT,
    source VARCHAR(255),
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED')),
    pages_processed INT NOT NULL DEFAULT 0,
    chunks_processed INT NOT NULL DEFAULT 0,
    processing_time_ms BIGINT,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_ingestion_job_tenant_owner
    ON ingestion_job(tenant_id, owner_user_id, created_at DESC);

CREATE TABLE conversation (
    tenant_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    owner_user_id VARCHAR(128) NOT NULL,
    title VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, conversation_id)
);

CREATE INDEX idx_conversation_tenant_owner
    ON conversation(tenant_id, owner_user_id, updated_at DESC);

CREATE TABLE conversation_message (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    owner_user_id VARCHAR(128) NOT NULL,
    role VARCHAR(20) NOT NULL CHECK (role IN ('USER', 'ASSISTANT')),
    content TEXT NOT NULL,
    sources_json JSONB,
    steps_json JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_conv_msg_conversation FOREIGN KEY (tenant_id, conversation_id)
        REFERENCES conversation(tenant_id, conversation_id) ON DELETE CASCADE
);

CREATE INDEX idx_conv_msg_conv_created
    ON conversation_message(tenant_id, conversation_id, created_at ASC);

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE ingestion_job, conversation, conversation_message TO app_rw;

ALTER TABLE ingestion_job ENABLE ROW LEVEL SECURITY;
ALTER TABLE ingestion_job FORCE ROW LEVEL SECURITY;

ALTER TABLE conversation ENABLE ROW LEVEL SECURITY;
ALTER TABLE conversation FORCE ROW LEVEL SECURITY;

ALTER TABLE conversation_message ENABLE ROW LEVEL SECURITY;
ALTER TABLE conversation_message FORCE ROW LEVEL SECURITY;

DO $body$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_policies
        WHERE schemaname = 'public' AND tablename = 'ingestion_job' AND policyname = 'ingestion_job_tenant_isolation'
    ) THEN
        EXECUTE $policy$
            CREATE POLICY ingestion_job_tenant_isolation ON ingestion_job
                FOR ALL TO PUBLIC
                USING (tenant_id = current_setting('app.tenant_id', true))
                WITH CHECK (tenant_id = current_setting('app.tenant_id', true))
        $policy$;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_policies
        WHERE schemaname = 'public' AND tablename = 'conversation' AND policyname = 'conversation_tenant_isolation'
    ) THEN
        EXECUTE $policy$
            CREATE POLICY conversation_tenant_isolation ON conversation
                FOR ALL TO PUBLIC
                USING (tenant_id = current_setting('app.tenant_id', true))
                WITH CHECK (tenant_id = current_setting('app.tenant_id', true))
        $policy$;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_policies
        WHERE schemaname = 'public' AND tablename = 'conversation_message' AND policyname = 'conversation_message_tenant_isolation'
    ) THEN
        EXECUTE $policy$
            CREATE POLICY conversation_message_tenant_isolation ON conversation_message
                FOR ALL TO PUBLIC
                USING (tenant_id = current_setting('app.tenant_id', true))
                WITH CHECK (tenant_id = current_setting('app.tenant_id', true))
        $policy$;
    END IF;
END
$body$;
