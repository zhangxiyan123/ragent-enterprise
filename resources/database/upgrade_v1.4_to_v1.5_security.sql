-- Upgrade SQL: v1.4 -> v1.5 Enterprise Security Clearance & Department ACL
-- Idempotent PostgreSQL migration script

-- 1. User security clearance & department
ALTER TABLE t_user
    ADD COLUMN IF NOT EXISTS security_level SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE t_user
    ADD COLUMN IF NOT EXISTS department VARCHAR(64);

COMMENT ON COLUMN t_user.security_level IS '用户访问密级：1=公开, 2=内部, 3=机密, 4=绝密';
COMMENT ON COLUMN t_user.department IS '所属部门编码（如 HR / FINANCE / RD / ALL）';

-- Ensure existing admin accounts have highest security clearance (L4 SECRET)
UPDATE t_user
SET security_level = 4
WHERE LOWER(role) = 'admin'
  AND (security_level IS NULL OR security_level < 4);

-- 2. Knowledge Base minimum security level & allowed departments
ALTER TABLE t_knowledge_base
    ADD COLUMN IF NOT EXISTS min_security_level SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE t_knowledge_base
    ADD COLUMN IF NOT EXISTS allowed_departments VARCHAR(512);

COMMENT ON COLUMN t_knowledge_base.min_security_level IS '知识库最低访问密级：1=公开, 2=内部, 3=机密, 4=绝密';
COMMENT ON COLUMN t_knowledge_base.allowed_departments IS '允许访问的部门列表（逗号分隔，空表示不限部门）';

-- 3. Knowledge Document security level (nullable = inherit KB) & allowed departments
ALTER TABLE t_knowledge_document
    ADD COLUMN IF NOT EXISTS security_level SMALLINT;
ALTER TABLE t_knowledge_document
    ADD COLUMN IF NOT EXISTS allowed_departments VARCHAR(512);

COMMENT ON COLUMN t_knowledge_document.security_level IS '文档访问密级（为空时继承知识库密级，生效密级取 max(kb, doc)）';
COMMENT ON COLUMN t_knowledge_document.allowed_departments IS '文档级允许访问的部门列表（逗号分隔，与知识库部门取交集）';

-- 4. Intent Node (KB & MCP Tool) minimum security level & allowed departments
ALTER TABLE t_intent_node
    ADD COLUMN IF NOT EXISTS min_security_level SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE t_intent_node
    ADD COLUMN IF NOT EXISTS allowed_departments VARCHAR(512);

COMMENT ON COLUMN t_intent_node.min_security_level IS '意图/工具最低访问密级：1=公开, 2=内部, 3=机密, 4=绝密';
COMMENT ON COLUMN t_intent_node.allowed_departments IS '允许触发该意图/工具的部门列表（逗号分隔，空表示不限部门）';
