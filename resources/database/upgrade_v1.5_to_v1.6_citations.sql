-- Upgrade SQL: v1.5 -> v1.6 Structured Citations Persistence
-- Idempotent PostgreSQL migration script

ALTER TABLE t_message
    ADD COLUMN IF NOT EXISTS citations_json TEXT;

COMMENT ON COLUMN t_message.citations_json IS '结构化知识引用溯源列表（JSON 数组）';
