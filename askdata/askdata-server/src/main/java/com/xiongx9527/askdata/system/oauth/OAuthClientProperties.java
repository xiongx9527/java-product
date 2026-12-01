package com.xiongx9527.askdata.system.oauth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * OAuth 2.0 授权服务器全局配置（{@code askdata.oauth.*}）。
 *
 * <p><b>客户端凭证不单独配置</b>——直接用应用（{@code sys_assistant}）的
 * {@code app_id} / {@code app_secret} 作为 client_id / client_secret。
 * 每个应用创建时都生成这两个值，集成方在「嵌入式管理」页拿到即可。</p>
 *
 * <p>redirect_uri 也不单独配置——校验其 origin 与应用的 {@code domain} 一致即可
 * （回调路径由集成方自定，域名白名单由应用 domain 提供）。</p>
 */
@Component
@ConfigurationProperties(prefix = "askdata.oauth")
public class OAuthClientProperties {

    /** 是否启用 OAuth 授权服务端点。缺省关闭，避免默认暴露 authorize/token/userinfo。 */
    private boolean enabled = false;

    /** 授权码有效期（秒），缺省 300（5 分钟）。 */
    private int codeTtlSeconds = 300;

    /** access_token 有效期（秒）。<=0 时跟随 sa-token.timeout（缺省 8 天）。 */
    private int accessTokenTtlSeconds = 0;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getCodeTtlSeconds() { return codeTtlSeconds; }
    public void setCodeTtlSeconds(int codeTtlSeconds) { this.codeTtlSeconds = codeTtlSeconds; }
    public int getAccessTokenTtlSeconds() { return accessTokenTtlSeconds; }
    public void setAccessTokenTtlSeconds(int accessTokenTtlSeconds) { this.accessTokenTtlSeconds = accessTokenTtlSeconds; }
}
