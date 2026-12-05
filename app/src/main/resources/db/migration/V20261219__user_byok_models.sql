-- 用户自配模型 Key（BYOK）：每个用户每个模态（文字 / 识图）最多一行
CREATE TABLE IF NOT EXISTS user_ai_model_config (
  id                  BIGSERIAL PRIMARY KEY,
  user_id             BIGINT        NOT NULL,
  modality            VARCHAR(16)   NOT NULL,
  vendor_code         VARCHAR(32)   NOT NULL,
  model_name          VARCHAR(128)  NOT NULL,
  api_key_ciphertext  VARCHAR(4096) NOT NULL,
  api_key_nonce       VARCHAR(64)   NOT NULL,
  enabled             BOOLEAN       NOT NULL DEFAULT TRUE,
  created_at          TIMESTAMP(6)  NOT NULL DEFAULT now(),
  updated_at          TIMESTAMP(6)  NOT NULL DEFAULT now(),
  CONSTRAINT chk_user_ai_model_config_modality
    CHECK (modality IN ('TEXT', 'VISION')),
  CONSTRAINT uq_user_ai_model_config_user_modality
    UNIQUE (user_id, modality)
);

CREATE INDEX IF NOT EXISTS idx_user_ai_model_config_user
  ON user_ai_model_config (user_id);

-- 平台兜底总开关：关闭后用户未自配模型的请求直接失败，不再回落到管理员配置的平台 Key
ALTER TABLE llm_global_setting
  ADD COLUMN IF NOT EXISTS allow_platform_fallback BOOLEAN NOT NULL DEFAULT TRUE;
