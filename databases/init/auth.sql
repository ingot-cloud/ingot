-- Auth 空库初装。在已经选定的目标库中执行，不删除、不创建、不切换数据库。
-- 客户端 ID、回调和 scope 由执行器写入 @ingot_platform_* 与 @ingot_tenant_*。
-- 账本表在初装后执行 databases/auth/migrations，不包含在本文件。
-- 直接维护本文件。

SET time_zone = '+00:00';
CREATE TABLE `oauth2_registered_client` (
  `id` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'ID',
  `client_id` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '客户端ID',
  `client_id_issued_at` datetime NOT NULL COMMENT 'client id 发布时间',
  `client_secret` varchar(200) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci DEFAULT NULL COMMENT '客户端秘钥',
  `client_secret_expires_at` datetime DEFAULT NULL COMMENT '秘钥过期时间',
  `client_name` varchar(200) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL COMMENT '客户端名称',
  `client_authentication_methods` varchar(1000) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL DEFAULT ',' COMMENT '客户端认证方法',
  `authorization_grant_types` varchar(1000) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL COMMENT '客户端可以使用的授权类型',
  `redirect_uris` varchar(1000) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci DEFAULT NULL COMMENT '重定向URL',
  `post_logout_redirect_uris` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT 'logout重定向url',
  `scopes` varchar(1000) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL COMMENT '客户端的访问范围',
  `client_settings` varchar(2000) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL COMMENT '客户端设置',
  `token_settings` varchar(2000) CHARACTER SET utf8mb3 COLLATE utf8mb3_general_ci NOT NULL COMMENT 'token设置',
  `updated_at` datetime DEFAULT NULL COMMENT '更新日期',
  `deleted_at` datetime DEFAULT NULL COMMENT '删除日期',
  PRIMARY KEY (`id`),
  KEY `idx_client_id` (`client_id`) USING BTREE COMMENT '客户端ID',
  KEY `idx_client_name` (`client_name`) USING BTREE COMMENT '客户端名称',
  KEY `idx_client_id_issued_at` (`client_id_issued_at`) USING BTREE COMMENT '发布时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 业务时间点统一 UTC；初始化连接也必须明确会话时区。
SET time_zone = '+00:00';

-- ============================================================
-- BFF 双入口 OAuth 公开客户端
-- 库：ingot_auth
-- 日期：2026-09-17
--
-- 与 Nacos in-bff-apps.yml 的 oauth-client-id 对齐：
--   in-bff-platform / in-bff-tenant
-- PKCE 公开客户端，无 client_secret。
-- 可重复执行：已存在同 client_id 且未删除的行则跳过。
-- 内网自定义 BFF 回调时，把对应 https origin 追加进 redirect_uris。
-- ============================================================



SET NAMES utf8mb4;

INSERT INTO `oauth2_registered_client` (
    `id`,
    `client_id`,
    `client_id_issued_at`,
    `client_secret`,
    `client_secret_expires_at`,
    `client_name`,
    `client_authentication_methods`,
    `authorization_grant_types`,
    `redirect_uris`,
    `post_logout_redirect_uris`,
    `scopes`,
    `client_settings`,
    `token_settings`,
    `updated_at`,
    `deleted_at`
)
SELECT
    @ingot_platform_client,
    @ingot_platform_client,
    NOW(),
    NULL,
    NULL,
    'BFF平台入口',
    'none,pre_auth_none',
    'pre_authorization_code,authorization_code',
    @ingot_platform_redirect,
    NULL,
    @ingot_platform_scope,
    '{"@class":"java.util.Collections$UnmodifiableMap","ingot.settings.client.status":"0","settings.client.require-proof-key":true,"settings.client.require-authorization-consent":false}',
    '{"@class":"java.util.Collections$UnmodifiableMap","settings.token.reuse-refresh-tokens":false,"settings.token.id-token-signature-algorithm":["org.springframework.security.oauth2.jose.jws.SignatureAlgorithm","RS256"],"settings.token.access-token-time-to-live":["java.time.Duration",7200.000000000],"ingot.settings.token.auth-type":"1","settings.token.access-token-format":{"@class":"org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat","value":"self-contained"},"settings.token.refresh-token-time-to-live":["java.time.Duration",604800.000000000],"settings.token.authorization-code-time-to-live":["java.time.Duration",300.000000000]}',
    NOW(),
    NULL
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1
    FROM `oauth2_registered_client`
    WHERE `client_id` = @ingot_platform_client
      AND `deleted_at` IS NULL
);

INSERT INTO `oauth2_registered_client` (
    `id`,
    `client_id`,
    `client_id_issued_at`,
    `client_secret`,
    `client_secret_expires_at`,
    `client_name`,
    `client_authentication_methods`,
    `authorization_grant_types`,
    `redirect_uris`,
    `post_logout_redirect_uris`,
    `scopes`,
    `client_settings`,
    `token_settings`,
    `updated_at`,
    `deleted_at`
)
SELECT
    @ingot_tenant_client,
    @ingot_tenant_client,
    NOW(),
    NULL,
    NULL,
    'BFF租户入口',
    'none,pre_auth_none',
    'pre_authorization_code,authorization_code',
    @ingot_tenant_redirect,
    NULL,
    @ingot_tenant_scope,
    '{"@class":"java.util.Collections$UnmodifiableMap","ingot.settings.client.status":"0","settings.client.require-proof-key":true,"settings.client.require-authorization-consent":false}',
    '{"@class":"java.util.Collections$UnmodifiableMap","settings.token.reuse-refresh-tokens":false,"settings.token.id-token-signature-algorithm":["org.springframework.security.oauth2.jose.jws.SignatureAlgorithm","RS256"],"settings.token.access-token-time-to-live":["java.time.Duration",7200.000000000],"ingot.settings.token.auth-type":"1","settings.token.access-token-format":{"@class":"org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat","value":"self-contained"},"settings.token.refresh-token-time-to-live":["java.time.Duration",604800.000000000],"settings.token.authorization-code-time-to-live":["java.time.Duration",300.000000000]}',
    NOW(),
    NULL
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1
    FROM `oauth2_registered_client`
    WHERE `client_id` = @ingot_tenant_client
      AND `deleted_at` IS NULL
);
