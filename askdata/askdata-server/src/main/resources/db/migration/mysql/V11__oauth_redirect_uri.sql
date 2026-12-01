-- OAuth 2.0 授权服务器：应用作为 OAuth 客户端时的回调地址。
-- client_id/client_secret 复用 app_id/app_secret；redirect_uri 逐字匹配防开放重定向。
ALTER TABLE sys_assistant ADD COLUMN oauth_redirect_uri VARCHAR(2000) NULL;
