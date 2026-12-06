package com.xiongx9527.askdata.system.oauth;

import cn.dev33.satoken.stp.StpUtil;
import com.yomahub.akali.annotation.AkaliFallback;
import com.yomahub.akali.enums.FlowGradeEnum;
import com.yomahub.akali.strategy.AkaliFallbackContext;
import com.xiongx9527.askdata.common.i18n.MessageResolver;
import com.xiongx9527.askdata.common.util.Rows;
import com.xiongx9527.askdata.embedded.AssistantRepository;
import com.xiongx9527.askdata.system.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * OAuth 2.0 授权服务器端点（仅授权码模式，供外部连接器对接）。
 *
 * <p>askdata 作为授权服务器：
 * <ul>
 *   <li>client_id / client_secret 复用应用的 {@code app_id} / {@code app_secret}（不单独配置）；</li>
 *   <li>redirect_uri 取自应用的 {@code oauth_redirect_uri} 字段，支持用 ; 或换行配置多个，逐字匹配防开放重定向；</li>
 *   <li>access_token 复用 Sa-Token，MCP（sa-token-login provider）零改造识别。</li>
 * </ul>
 *
 * <p>端点（在 AuthWhitelist 放行，自身完成参数/令牌校验）：
 * GET /oauth/authorize（授权页）、POST /oauth/authorize/confirm（换 code）、
 * POST /oauth/token（code 换 token，限流）、GET /oauth/userinfo（查用户）。</p>
 */
@RestController
@RequestMapping({"api/v1/oauth"})
public class OAuthServerController {

    private final OAuthClientProperties properties;
    private final OAuthAuthorizationCodeStore codeStore;
    private final OAuthRefreshTokenStore refreshTokenStore;
    private final AssistantRepository assistantRepository;
    private final UserRepository userRepository;
    private final MessageResolver messageResolver;

    public OAuthServerController(OAuthClientProperties properties,
                                 OAuthAuthorizationCodeStore codeStore,
                                 OAuthRefreshTokenStore refreshTokenStore,
                                 AssistantRepository assistantRepository,
                                 UserRepository userRepository,
                                 MessageResolver messageResolver) {
        this.properties = properties;
        this.codeStore = codeStore;
        this.refreshTokenStore = refreshTokenStore;
        this.assistantRepository = assistantRepository;
        this.userRepository = userRepository;
        this.messageResolver = messageResolver;
    }

    /** 解析 OAuth 错误消息（i18n key → 当前 locale 文案），不硬编码中文。 */
    private String msg(String key) {
        return messageResolver.get(key);
    }

    /** GET /oauth/authorize：授权入口，返回内嵌登录页的授权 HTML（兼容原 5 参数签名，供测试/内部调用）。 */
    public ResponseEntity<String> authorize(String clientId, String redirectUri, String responseType,
                                            String state, String scope) {
        return authorize(clientId, redirectUri, responseType, state, scope, java.util.Collections.emptyMap());
    }

    /** GET /oauth/authorize：带样式参数的授权入口（queryParams 支持 style/padding/bg/... 单次覆盖）。 */
    @GetMapping(value = "/authorize", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> authorize(@RequestParam(value = "client_id", required = false) String clientId,
                                            @RequestParam(value = "redirect_uri", required = false) String redirectUri,
                                            @RequestParam(value = "response_type", required = false) String responseType,
                                            @RequestParam(value = "state", required = false) String state,
                                            @RequestParam(value = "scope", required = false) String scope,
                                            @RequestParam Map<String, String> queryParams) {
        if (!properties.isEnabled()) {
            return htmlError(msg("oauth.service_unavailable"), HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!"code".equals(responseType)) {
            return htmlError(msg("oauth.unsupported_response_type"));
        }
        Map<String, Object> app = findClient(clientId);
        if (app == null) {
            return htmlError(msg("oauth.invalid_client"));
        }
        if (!acceptsRedirect(app, redirectUri)) {
            return htmlError(msg("oauth.invalid_request"));
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("client_id", clientId);
        params.put("redirect_uri", redirectUri);
        params.put("state", state == null ? "" : state);
        params.put("scope", scope == null ? "" : scope);
        // 样式参数（URL 单次覆盖，用于 demo 控制嵌入样式）
        putIfPresent(params, "style", queryParams.get("style"));
        putIfPresent(params, "padding", queryParams.get("padding"));
        putIfPresent(params, "bg", queryParams.get("bg"));
        putIfPresent(params, "title-size", queryParams.get("title-size"));
        putIfPresent(params, "desc-size", queryParams.get("desc-size"));
        putIfPresent(params, "show-title", queryParams.get("show-title"));
        putIfPresent(params, "show-desc", queryParams.get("show-desc"));
        putIfPresent(params, "login-center", queryParams.get("login-center"));
        putIfPresent(params, "login-box-width", queryParams.get("login-box-width"));
        putIfPresent(params, "login-box-padding", queryParams.get("login-box-padding"));
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(authorizePage(params));
    }

    /** POST /oauth/authorize/confirm：浏览器已登录时换取授权码。 */
    @PostMapping(value = "/authorize/confirm", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> confirm(
            @RequestParam(value = "client_id", required = false) String clientId,
            @RequestParam(value = "redirect_uri", required = false) String redirectUri,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "scope", required = false) String scope) {
        if (!properties.isEnabled()) {
            return oauthError("service_unavailable", msg("oauth.service_unavailable"), HttpStatus.SERVICE_UNAVAILABLE);
        }
        Map<String, Object> app = findClient(clientId);
        if (app == null) {
            return oauthError("invalid_client", msg("oauth.invalid_client"), HttpStatus.BAD_REQUEST);
        }
        if (!acceptsRedirect(app, redirectUri)) {
            return oauthError("invalid_request", msg("oauth.invalid_request"), HttpStatus.BAD_REQUEST);
        }
        // 身份统一从 Sa-Token 上下文读取（按 sa-token.token-name 自动解析，不写死 header key）
        String resolved = stripBearer(StpUtil.getTokenValue());
        long userId;
        try {
            Object loginId = resolved == null ? null : StpUtil.getLoginIdByToken(resolved);
            if (loginId == null) {
                return oauthError("access_denied", msg("oauth.access_denied"), HttpStatus.UNAUTHORIZED);
            }
            userId = Long.parseLong(String.valueOf(loginId));
        } catch (NumberFormatException e) {
            return oauthError("access_denied", msg("oauth.user_parse_failed"), HttpStatus.UNAUTHORIZED);
        }
        if (userId <= 0L) {
            return oauthError("access_denied", msg("oauth.user_parse_failed"), HttpStatus.UNAUTHORIZED);
        }
        String code = codeStore.issue(resolved, userId, clientId, redirectUri, scope,
                properties.getCodeTtlSeconds());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("redirect_uri", redirectUri);
        body.put("state", state == null ? "" : state);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** POST /oauth/token：授权码 / refresh_token 换 access_token（client_secret 校验 + 限流防爆破）。 */
    @AkaliFallback(grade = FlowGradeEnum.FLOW_GRADE_QPS, count = 10)
    @PostMapping(value = "/token", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> token(
            @RequestParam(value = "grant_type", required = false) String grantType,
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "redirect_uri", required = false) String redirectUri,
            @RequestParam(value = "refresh_token", required = false) String refreshToken,
            @RequestParam(value = "client_id", required = false) String clientId,
            @RequestParam(value = "client_secret", required = false) String clientSecret,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!properties.isEnabled()) {
            return oauthError("service_unavailable", msg("oauth.service_unavailable"), HttpStatus.SERVICE_UNAVAILABLE);
        }
        boolean authorizationCode = "authorization_code".equals(grantType);
        boolean refresh = "refresh_token".equals(grantType);
        if (!authorizationCode && !refresh) {
            return oauthError("unsupported_grant_type", msg("oauth.unsupported_grant_type"), HttpStatus.BAD_REQUEST);
        }
        String[] basic = parseBasic(authorization);
        if (basic != null) {
            clientId = basic[0];
            clientSecret = basic[1];
        }
        Map<String, Object> app = findClient(clientId);
        if (app == null || !secretEquals(Rows.str(app, "app_secret"), clientSecret)) {
            return oauthError("invalid_client", msg("oauth.invalid_client_credentials"), HttpStatus.UNAUTHORIZED);
        }
        return authorizationCode
                ? exchangeCode(code, redirectUri, clientId)
                : exchangeRefreshToken(refreshToken, clientId);
    }

    /** 授权码兑换：签发 access_token + refresh_token。 */
    private ResponseEntity<Map<String, Object>> exchangeCode(String code, String redirectUri, String clientId) {
        OAuthAuthorizationCodeStore.Entry entry = codeStore.consume(code, clientId, redirectUri);
        if (entry == null) {
            return oauthError("invalid_grant", msg("oauth.invalid_grant"), HttpStatus.BAD_REQUEST);
        }
        int expiresIn = properties.getAccessTokenTtlSeconds() > 0
                ? properties.getAccessTokenTtlSeconds() : saTokenTimeout();
        String refreshToken = refreshTokenStore.issue(entry.getUserId(), clientId, entry.getScope(),
                refreshTokenTtlSeconds());
        Map<String, Object> body = tokenBody(entry.getToken(), refreshToken, expiresIn, entry.getScope());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** refresh_token 兑换：作废旧 refresh_token（轮换），签发新 access_token + 新 refresh_token。 */
    private ResponseEntity<Map<String, Object>> exchangeRefreshToken(String refreshToken, String clientId) {
        OAuthRefreshTokenStore.Entry entry = refreshTokenStore.consume(refreshToken, clientId);
        if (entry == null) {
            return oauthError("invalid_grant", msg("oauth.invalid_grant"), HttpStatus.BAD_REQUEST);
        }
        // 重新签发 Sa-Token（刷新请求本身无登录态，login 生成全新令牌）
        StpUtil.login(entry.getUserId());
        String accessToken = StpUtil.getTokenValue();
        if (accessToken == null || accessToken.isEmpty()) {
            return oauthError("server_error", msg("oauth.token_sign_failed"), HttpStatus.INTERNAL_SERVER_ERROR);
        }
        int expiresIn = properties.getAccessTokenTtlSeconds() > 0
                ? properties.getAccessTokenTtlSeconds() : saTokenTimeout();
        String newRefreshToken = refreshTokenStore.issue(entry.getUserId(), clientId, entry.getScope(),
                refreshTokenTtlSeconds());
        Map<String, Object> body = tokenBody(accessToken, newRefreshToken, expiresIn, entry.getScope());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** 构造 token 响应体（OAuth2 标准字段 + refresh_token）。 */
    private Map<String, Object> tokenBody(String accessToken, String refreshToken, int expiresIn, String scope) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", accessToken);
        body.put("refresh_token", refreshToken);
        // token_type 与 sa-token.token-prefix 保持一致
        body.put("token_type", resolveTokenPrefix());
        body.put("expires_in", expiresIn);
        body.put("refresh_token_expires_in", refreshTokenTtlSeconds());
        body.put("scope", scope == null ? "" : scope);
        return body;
    }

    /**
     * token 端点的限流降级（akali @AkaliFallback 约定：原方法名 + Fallback）。
     * QPS 超限时返回 429 + Retry-After，防 client_secret 爆破。
     */
    public ResponseEntity<Map<String, Object>> tokenFallback(
            String grantType, String code, String redirectUri, String refreshToken, String clientId,
            String clientSecret, String authorization, AkaliFallbackContext context) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "slow_down");
        body.put("error_description", msg("oauth.slow_down"));
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** GET /oauth/userinfo：Bearer token 换用户信息。 */
    @GetMapping(value = "/userinfo", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> userinfo() {
        if (!properties.isEnabled()) {
            return oauthError("service_unavailable", msg("oauth.service_unavailable"), HttpStatus.SERVICE_UNAVAILABLE);
        }
        String token = stripBearer(StpUtil.getTokenValue());
        long uid;
        try {
            Object loginId = (token == null || token.isEmpty()) ? null : StpUtil.getLoginIdByToken(token);
            if (loginId == null) {
                return oauthError("invalid_token", msg("oauth.invalid_token"), HttpStatus.UNAUTHORIZED);
            }
            uid = Long.parseLong(String.valueOf(loginId));
        } catch (NumberFormatException e) {
            return oauthError("invalid_token", msg("oauth.token_user_parse_failed"), HttpStatus.UNAUTHORIZED);
        }
        Optional<Map<String, Object>> row = userRepository.findById(uid);
        if (!row.isPresent()) {
            return oauthError("invalid_token", msg("oauth.token_user_not_found"), HttpStatus.UNAUTHORIZED);
        }
        Map<String, Object> user = row.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sub", String.valueOf(uid));
        body.put("account", str(user.get("account")));
        body.put("name", str(user.get("name")));
        body.put("oid", user.get("oid") == null ? 0 : user.get("oid"));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** client_id = 应用 app_id，按 app_id 查应用作为 OAuth 客户端。 */
    private Map<String, Object> findClient(String clientId) {
        if (clientId == null || clientId.trim().isEmpty()) {
            return null;
        }
        return assistantRepository.findByAppId(clientId.trim()).orElse(null);
    }

    /**
     * redirect_uri 逐字匹配应用配置的 oauth_redirect_uri（防开放重定向）。
     * 支持多个回调地址：用 ; 或换行分隔，任一逐字相等即通过；仍为精确匹配，不放宽为域名/前缀匹配。
     */
    private static boolean acceptsRedirect(Map<String, Object> app, String redirectUri) {
        if (redirectUri == null || redirectUri.trim().isEmpty()) {
            return false;
        }
        String registered = Rows.str(app, "oauth_redirect_uri");
        if (registered == null || registered.isEmpty()) {
            return false;
        }
        String target = redirectUri.trim();
        String[] candidates = registered.split("[;\\r\\n]+");
        for (String candidate : candidates) {
            if (candidate != null && target.equals(candidate.trim())) {
                return true;
            }
        }
        return false;
    }

    private int saTokenTimeout() {
        try {
            long timeout = cn.dev33.satoken.SaManager.getConfig().getTimeout();
            return timeout > 0 && timeout <= Integer.MAX_VALUE ? (int) timeout : 691200;
        } catch (Throwable ignored) {
            return 691200;
        }
    }

    /** refresh_token 有效期（秒）：sa-token.timeout × 配置倍数（缺省 4 倍），防止溢出。 */
    private int refreshTokenTtlSeconds() {
        int multiplier = properties.getRefreshTokenTtlMultiplier();
        if (multiplier <= 0) multiplier = 1;
        long ttl = (long) saTokenTimeout() * multiplier;
        return ttl > 0 && ttl <= Integer.MAX_VALUE ? (int) ttl : Integer.MAX_VALUE;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 读取 sa-token.token-prefix（缺省 Bearer），供 token_type 与前端授权请求头共用。 */
    static String resolveTokenPrefix() {
        String configured = cn.dev33.satoken.SaManager.getConfig().getTokenPrefix();
        return configured == null || configured.trim().isEmpty() ? "Bearer" : configured.trim();
    }

    /** 剥离 sa-token.token-prefix 前缀（缺省 Bearer），与框架 sa-token-login provider 口径一致。 */
    static String stripBearer(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        String prefix = resolveTokenPrefix();
        if (trimmed.regionMatches(true, 0, prefix + " ", 0, prefix.length() + 1)) {
            return trimmed.substring(prefix.length() + 1).trim();
        }
        return trimmed;
    }

    static String[] parseBasic(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()),
                    StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon < 0) {
                return null;
            }
            return new String[]{decoded.substring(0, colon), decoded.substring(colon + 1)};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 恒定时间比较 client_secret，避免时序侧信道；空配置恒不通过。 */
    static boolean secretEquals(String expected, String actual) {
        String a = expected == null ? "" : expected;
        String b = actual == null ? "" : actual;
        if (a.isEmpty()) {
            return false;
        }
        if (a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static ResponseEntity<Map<String, Object>> oauthError(String error, String description, HttpStatus status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("error_description", description);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private ResponseEntity<String> htmlError(String message) {
        return htmlError(message, HttpStatus.BAD_REQUEST);
    }

    private ResponseEntity<String> htmlError(String message, HttpStatus status) {
        String title = msg("oauth.error_title");
        String html = "<!DOCTYPE html><html lang=\"zh\"><head><meta charset=\"utf-8\">"
                + "<title>" + esc(title) + "</title></head><body><h3>" + esc(title) + "</h3><p>"
                + esc(message) + "</p></body></html>";
        return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML).body(html);
    }

    /** 授权页样式：预设 + 细调后的最终值。 */
    private static final class Style {
        String padding;
        String background;
        String titleSize;
        String descSize;
        boolean showTitle;
        boolean showDesc;
        // 登录 iframe 主框：是否居中（隐藏左侧图片区）、宽度、内边距
        boolean loginCenter;
        String loginBoxWidth;
        String loginBoxPadding;
    }

    /**
     * 解析授权页样式：先取预设，再用细调项覆盖。
     * 优先级：URL 参数（style/padding/bg/title-size/desc-size/show-title/show-desc） > 全局细调配置 > 预设。
     * 预设：standard 独立页 / compact 嵌入小面板 / minimal 极简 / card 卡片。
     */
    private Style resolveStyle(Map<String, String> params) {
        String preset = param(params, "style", properties.getAuthorizeStyle());
        if (preset == null || preset.isEmpty()) preset = "standard";

        Style s = new Style();
        switch (preset) {
            case "compact": // 嵌入小面板：隐藏标题说明、内边距归零，登录框占满
                s.padding = "0"; s.background = "#fff";
                s.titleSize = "16px"; s.descSize = "13px";
                s.showTitle = false; s.showDesc = false;
                s.loginCenter = true; s.loginBoxWidth = "400px"; s.loginBoxPadding = "28px";
                break;
            case "minimal": // 极简：留标题、去说明、内边距收紧
                s.padding = "8px 12px"; s.background = "#fff";
                s.titleSize = "14px"; s.descSize = "12px";
                s.showTitle = true; s.showDesc = false;
                s.loginCenter = true; s.loginBoxWidth = "420px"; s.loginBoxPadding = "28px";
                break;
            case "card": // 卡片：居中卡片、背景灰底
                s.padding = "20px"; s.background = "#f5f6f8";
                s.titleSize = "16px"; s.descSize = "13px";
                s.showTitle = true; s.showDesc = true;
                s.loginCenter = true; s.loginBoxWidth = "440px"; s.loginBoxPadding = "32px";
                break;
            case "standard": // 独立页：标题 + 说明（保留登录页原布局，含左侧图片区）
            default:
                s.padding = "16px 20px"; s.background = "#fff";
                s.titleSize = "16px"; s.descSize = "13px";
                s.showTitle = true; s.showDesc = true;
                s.loginCenter = false; s.loginBoxWidth = "480px"; s.loginBoxPadding = "40px";
                break;
        }

        // 全局细调配置覆盖预设
        s.padding = override(params, "padding", properties.getAuthorizePadding(), s.padding);
        s.background = override(params, "bg", properties.getAuthorizeBgColor(), s.background);
        s.titleSize = override(params, "title-size", properties.getAuthorizeTitleSize(), s.titleSize);
        s.descSize = override(params, "desc-size", properties.getAuthorizeDescSize(), s.descSize);
        s.showTitle = boolOverride(params, "show-title", properties.getAuthorizeShowTitle(), s.showTitle);
        s.showDesc = boolOverride(params, "show-desc", properties.getAuthorizeShowDesc(), s.showDesc);
        s.loginCenter = boolOverride(params, "login-center", properties.getAuthorizeLoginCenter(), s.loginCenter);
        s.loginBoxWidth = override(params, "login-box-width", properties.getAuthorizeLoginBoxWidth(), s.loginBoxWidth);
        s.loginBoxPadding = override(params, "login-box-padding", properties.getAuthorizeLoginBoxPadding(), s.loginBoxPadding);
        return s;
    }

    private void putIfPresent(Map<String, String> params, String key, String value) {
        if (value != null && !value.isEmpty()) params.put(key, value);
    }

    private String param(Map<String, String> params, String key, String fallback) {
        String v = params.get(key);
        return v != null && !v.isEmpty() ? v : fallback;
    }

    private String override(Map<String, String> params, String key, String config, String current) {
        String v = param(params, key, config);
        return v != null && !v.isEmpty() ? v : current;
    }

    private boolean boolOverride(Map<String, String> params, String key, String config, boolean current) {
        String v = param(params, key, config);
        return v == null || v.isEmpty() ? current : Boolean.parseBoolean(v);
    }

    private static String esc(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 授权页 HTML：iframe 内嵌 askdata 登录页（含企业 IM 扫码），轮询 localStorage 的 token。 */
    private String authorizePage(Map<String, String> params) {
        String confirmUrl = "/api/v1/oauth/authorize/confirm"
                + "?client_id=" + enc(params.get("client_id"))
                + "&redirect_uri=" + enc(params.get("redirect_uri"))
                + "&state=" + enc(params.get("state"))
                + "&scope=" + enc(params.get("scope"));
        // 样式：预设（standard/compact/minimal/card）+ 细调覆盖（配置或 URL 参数 style/padding/...）。
        // 满足独立页、嵌入小面板、极简、卡片等各种场景；改样式只需调配置，不用重新打包。
        Style style = resolveStyle(params);
        // 注入到登录 iframe 的样式：隐藏历史栏/菜单；按 loginCenter 决定主框是否居中（隐藏左侧图片区），
        // 并用 loginBoxWidth/loginBoxPadding 调整主框尺寸。
        StringBuilder injectCss = new StringBuilder(
                ".chat-container-left,.show-history_icon,.hidden-sidebar-btn,.left-side{display:none!important}");
        if (style.loginCenter) {
            injectCss.append(".login-image-content{display:none!important}")
                    .append(".login-container>.login-content{flex:1!important}")
                    .append(".login-form{width:").append(style.loginBoxWidth).append("!important;")
                    .append("max-width:calc(100% - 32px)!important;")
                    .append("padding:").append(style.loginBoxPadding).append("!important}")
                    .append(".login-content>.login-right{width:100%!important}");
        }
        String loginFrameCss = injectCss.toString();
        return "<!DOCTYPE html><html lang=\"zh\"><head><meta charset=\"utf-8\">"
                + "<title>" + esc(msg("oauth.page_title")) + "</title>"
                + "<style>html,body{margin:0;padding:0;height:100%;font-family:sans-serif;color:#222}"
                + "#box{height:100%;display:flex;flex-direction:column;box-sizing:border-box;"
                + "padding:" + style.padding + ";background:" + style.background + "}"
                + "h3{margin:0 0 8px;font-size:" + style.titleSize + (style.showTitle ? "" : ";display:none") + "}"
                + "#msg{color:#666;font-size:" + style.descSize + ";margin:0 0 8px" + (style.showDesc ? "" : ";display:none") + "}"
                + "iframe{flex:1;width:100%;border:0;min-height:0}"
                + "#oauth-loading{position:fixed;inset:0;z-index:9999;background:rgba(255,255,255,.96);"
                + "display:none;flex-direction:column;align-items:center;justify-content:center;gap:14px}"
                + "#oauth-loading .spin{width:36px;height:36px;border-radius:50%;border:3px solid #d9f2eb;"
                + "border-top-color:#1caba0;animation:spin .8s linear infinite}"
                + "#oauth-loading .txt{font-size:14px;color:#4b5565}"
                + "@keyframes spin{to{transform:rotate(360deg)}}"
                + "</style></head><body><div id=\"box\">"
                + "<h3>" + esc(msg("oauth.page_heading")) + "</h3>"
                + "<p id=\"msg\">" + esc(msg("oauth.page_hint")) + "</p>"
                + "<iframe id=\"loginFrame\" src=\"/#/login\"></iframe></div>"
                + "<div id=\"oauth-loading\"><div class=\"spin\"></div>"
                + "<div class=\"txt\">" + esc(msg("oauth.loading")) + "</div></div>"
                + "<script>(function(){"
                // 登录 iframe 登录后跳到 /chat（带左侧历史栏），这里注入样式：隐藏历史栏 + 登录主框居中/尺寸。
                // 授权页与登录 iframe 同域，可直接访问 contentDocument；SPA 路由切换不重载 document，注入一次即可。
                + "var lf=document.getElementById('loginFrame');"
                + "function injectLoginCss(){try{var d=lf.contentDocument;if(!d||!d.head)return;"
                + "if(d.getElementById('__askdata_login_style'))return;"
                + "var s=d.createElement('style');s.id='__askdata_login_style';"
                + "s.textContent=" + quote(loginFrameCss) + ";"
                + "d.head.appendChild(s);}catch(e){}}"
                + "lf.addEventListener('load',function(){injectLoginCss();var t=setInterval(injectLoginCss,400);"
                + "setTimeout(function(){clearInterval(t);},300000);});"
                + "setInterval(injectLoginCss,1000);"
                + "var confirmUrl=" + quote(confirmUrl) + ";"
                + "var done=false;"
                + "function unwrap(v){if(!v)return null;var x=v;try{var o=JSON.parse(x);"
                + "if(o&&typeof o==='object'){if('v' in o)x=o.v;else if('value' in o)x=o.value;}}catch(e){}"
                + "if(typeof x==='string'&&x.charAt(0)==='\"'){try{x=JSON.parse(x);}catch(e){}}"
                + "return typeof x==='string'&&x?x:null;}"
                + "function findToken(){for(var i=0;i<localStorage.length;i++){"
                + "var k=localStorage.key(i);if(k&&/user\\.token$/.test(k)){"
                + "var t=unwrap(localStorage.getItem(k));if(t)return t;}}return null;}"
                + "function finish(code,redirect,state){if(done)return;done=true;"
                + "var sep=redirect.indexOf('?')>=0?'&':'?';"
                + "window.location.href=redirect+sep+'code='+encodeURIComponent(code)"
                + "+(state?'&state='+encodeURIComponent(state):'');}"
                + "var tokenHeader=" + quote(cn.dev33.satoken.SaManager.getConfig().getTokenName()) + ";"
                + "var tokenPrefix=" + quote(resolveTokenPrefix()) + ";"
                + "var confirming=false;"
                + "function showLoading(){var l=document.getElementById('oauth-loading');if(l)l.style.display='flex';}"
                + "function hideLoading(){var l=document.getElementById('oauth-loading');if(l)l.style.display='none';}"
                + "setInterval(function(){if(done||confirming)return;var t=findToken();if(!t)return;"
                + "confirming=true;showLoading();" // 检测到登录成功 → 显示 loading，避免用户以为卡住
                + "var headers={'Content-Type':'application/x-www-form-urlencoded'};"
                + "headers[tokenHeader]=tokenPrefix+' '+t;"
                + "fetch(confirmUrl,{method:'POST',headers:headers}).then(function(r){return r.json();})"
                + ".then(function(d){var p=(d&&d.data&&typeof d.data==='object')?d.data:d;"
                + "if(p&&p.code&&typeof p.code==='string')finish(p.code,p.redirect_uri,p.state);"
                + "else if(p&&p.error){hideLoading();confirming=false;document.getElementById('msg').textContent="
                + quote(msg("oauth.error_prefix")) + "+(p.error_description||p.error);}})"
                + ".catch(function(){hideLoading();confirming=false;});},800);})();</script></body></html>";
    }

    private static String enc(String value) {
        try {
            return java.net.URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return value == null ? "" : value;
        }
    }

    private static String quote(String value) {
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\r", "").replace("\n", "") + "'";
    }
}
