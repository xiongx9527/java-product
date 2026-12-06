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

    /** refresh_token 有效期倍数：相对 sa-token.timeout，缺省 4 倍（32 天）。<=0 时按 1 倍。 */
    private int refreshTokenTtlMultiplier = 4;

    /** 授权页预设样式：standard / compact / minimal / card，缺省 standard。 */
    private String authorizeStyle = "standard";

    /** 以下细调项：null 表示跟随预设样式；非空则覆盖。 */
    private String authorizeShowTitle;
    private String authorizeShowDesc;
    private String authorizePadding;
    private String authorizeTitleSize;
    private String authorizeDescSize;
    private String authorizeBgColor;
    /** 登录 iframe 主框细调：居中（隐藏左侧图片区）、宽度、内边距。 */
    private String authorizeLoginCenter;
    private String authorizeLoginBoxWidth;
    private String authorizeLoginBoxPadding;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getCodeTtlSeconds() { return codeTtlSeconds; }
    public void setCodeTtlSeconds(int codeTtlSeconds) { this.codeTtlSeconds = codeTtlSeconds; }
    public int getAccessTokenTtlSeconds() { return accessTokenTtlSeconds; }
    public void setAccessTokenTtlSeconds(int accessTokenTtlSeconds) { this.accessTokenTtlSeconds = accessTokenTtlSeconds; }
    public int getRefreshTokenTtlMultiplier() { return refreshTokenTtlMultiplier; }
    public void setRefreshTokenTtlMultiplier(int refreshTokenTtlMultiplier) { this.refreshTokenTtlMultiplier = refreshTokenTtlMultiplier; }
    public String getAuthorizeStyle() { return authorizeStyle; }
    public void setAuthorizeStyle(String authorizeStyle) { this.authorizeStyle = authorizeStyle; }
    public String getAuthorizeShowTitle() { return authorizeShowTitle; }
    public void setAuthorizeShowTitle(String authorizeShowTitle) { this.authorizeShowTitle = authorizeShowTitle; }
    public String getAuthorizeShowDesc() { return authorizeShowDesc; }
    public void setAuthorizeShowDesc(String authorizeShowDesc) { this.authorizeShowDesc = authorizeShowDesc; }
    public String getAuthorizePadding() { return authorizePadding; }
    public void setAuthorizePadding(String authorizePadding) { this.authorizePadding = authorizePadding; }
    public String getAuthorizeTitleSize() { return authorizeTitleSize; }
    public void setAuthorizeTitleSize(String authorizeTitleSize) { this.authorizeTitleSize = authorizeTitleSize; }
    public String getAuthorizeDescSize() { return authorizeDescSize; }
    public void setAuthorizeDescSize(String authorizeDescSize) { this.authorizeDescSize = authorizeDescSize; }
    public String getAuthorizeBgColor() { return authorizeBgColor; }
    public void setAuthorizeBgColor(String authorizeBgColor) { this.authorizeBgColor = authorizeBgColor; }
    public String getAuthorizeLoginCenter() { return authorizeLoginCenter; }
    public void setAuthorizeLoginCenter(String authorizeLoginCenter) { this.authorizeLoginCenter = authorizeLoginCenter; }
    public String getAuthorizeLoginBoxWidth() { return authorizeLoginBoxWidth; }
    public void setAuthorizeLoginBoxWidth(String authorizeLoginBoxWidth) { this.authorizeLoginBoxWidth = authorizeLoginBoxWidth; }
    public String getAuthorizeLoginBoxPadding() { return authorizeLoginBoxPadding; }
    public void setAuthorizeLoginBoxPadding(String authorizeLoginBoxPadding) { this.authorizeLoginBoxPadding = authorizeLoginBoxPadding; }
}
