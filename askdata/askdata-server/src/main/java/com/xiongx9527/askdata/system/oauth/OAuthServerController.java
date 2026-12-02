package com.xiongx9527.askdata.system.oauth;

import cn.dev33.satoken.stp.StpUtil;
import com.yomahub.akali.annotation.AkaliFallback;
import com.yomahub.akali.enums.FlowGradeEnum;
import com.yomahub.akali.strategy.AkaliFallbackContext;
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
 *   <li>redirect_uri 取自应用的 {@code oauth_redirect_uri} 字段，逐字匹配防开放重定向；</li>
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
    private final AssistantRepository assistantRepository;
    private final UserRepository userRepository;

    public OAuthServerController(OAuthClientProperties properties,
                                 OAuthAuthorizationCodeStore codeStore,
                                 AssistantRepository assistantRepository,
                                 UserRepository userRepository) {
        this.properties = properties;
        this.codeStore = codeStore;
        this.assistantRepository = assistantRepository;
        this.userRepository = userRepository;
    }

    /** GET /oauth/authorize：授权入口，返回内嵌登录页的授权 HTML。 */
    @GetMapping(value = "/authorize", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> authorize(@RequestParam(value = "client_id", required = false) String clientId,
                                            @RequestParam(value = "redirect_uri", required = false) String redirectUri,
                                            @RequestParam(value = "response_type", required = false) String responseType,
                                            @RequestParam(value = "state", required = false) String state,
                                            @RequestParam(value = "scope", required = false) String scope) {
        if (!properties.isEnabled()) {
            return htmlError("OAuth 授权服务未启用", HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!"code".equals(responseType)) {
            return htmlError("不支持的 response_type，仅支持 code");
        }
        Map<String, Object> app = findClient(clientId);
        if (app == null) {
            return htmlError("未注册的 client_id");
        }
        if (!acceptsRedirect(app, redirectUri)) {
            return htmlError("redirect_uri 与注册值不匹配");
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("client_id", clientId);
        params.put("redirect_uri", redirectUri);
        params.put("state", state == null ? "" : state);
        params.put("scope", scope == null ? "" : scope);
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(authorizePage(params));
    }

    /** POST /oauth/authorize/confirm：浏览器已登录时换取授权码。 */
    @PostMapping(value = "/authorize/confirm", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> confirm(
            @RequestParam(value = "client_id", required = false) String clientId,
            @RequestParam(value = "redirect_uri", required = false) String redirectUri,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "token", required = false) String token,
            @RequestHeader(value = "X-SQLBOT-TOKEN", required = false) String headerToken) {
        if (!properties.isEnabled()) {
            return oauthError("service_unavailable", "OAuth 授权服务未启用", HttpStatus.SERVICE_UNAVAILABLE);
        }
        Map<String, Object> app = findClient(clientId);
        if (app == null) {
            return oauthError("invalid_client", "未注册的 client_id", HttpStatus.BAD_REQUEST);
        }
        if (!acceptsRedirect(app, redirectUri)) {
            return oauthError("invalid_request", "redirect_uri 与注册值不匹配", HttpStatus.BAD_REQUEST);
        }
        String resolved = token != null && !token.trim().isEmpty()
                ? token.trim() : stripBearer(headerToken);
        long userId;
        try {
            Object loginId = resolved == null ? null : StpUtil.getLoginIdByToken(resolved);
            if (loginId == null) {
                return oauthError("access_denied", "登录态无效或已过期，请重新扫码登录", HttpStatus.UNAUTHORIZED);
            }
            userId = Long.parseLong(String.valueOf(loginId));
        } catch (NumberFormatException e) {
            return oauthError("access_denied", "无法解析登录用户", HttpStatus.UNAUTHORIZED);
        }
        if (userId <= 0L) {
            return oauthError("access_denied", "无法解析登录用户", HttpStatus.UNAUTHORIZED);
        }
        String code = codeStore.issue(resolved, userId, clientId, redirectUri, scope,
                properties.getCodeTtlSeconds());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("redirect_uri", redirectUri);
        body.put("state", state == null ? "" : state);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** POST /oauth/token：授权码换 access_token（client_secret 校验 + 限流防爆破）。 */
    @AkaliFallback(grade = FlowGradeEnum.FLOW_GRADE_QPS, count = 10)
    @PostMapping(value = "/token", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> token(
            @RequestParam(value = "grant_type", required = false) String grantType,
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "redirect_uri", required = false) String redirectUri,
            @RequestParam(value = "client_id", required = false) String clientId,
            @RequestParam(value = "client_secret", required = false) String clientSecret,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!properties.isEnabled()) {
            return oauthError("service_unavailable", "OAuth 授权服务未启用", HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!"authorization_code".equals(grantType)) {
            return oauthError("unsupported_grant_type", "仅支持 authorization_code", HttpStatus.BAD_REQUEST);
        }
        String[] basic = parseBasic(authorization);
        if (basic != null) {
            clientId = basic[0];
            clientSecret = basic[1];
        }
        Map<String, Object> app = findClient(clientId);
        if (app == null || !secretEquals(Rows.str(app, "app_secret"), clientSecret)) {
            return oauthError("invalid_client", "客户端凭证无效", HttpStatus.UNAUTHORIZED);
        }
        OAuthAuthorizationCodeStore.Entry entry = codeStore.consume(code, clientId, redirectUri);
        if (entry == null) {
            return oauthError("invalid_grant", "授权码无效、已过期或已被使用", HttpStatus.BAD_REQUEST);
        }
        int expiresIn = properties.getAccessTokenTtlSeconds() > 0
                ? properties.getAccessTokenTtlSeconds() : saTokenTimeout();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", entry.getToken());
        body.put("token_type", "Bearer");
        body.put("expires_in", expiresIn);
        body.put("scope", entry.getScope() == null ? "" : entry.getScope());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /**
     * token 端点的限流降级（akali @AkaliFallback 约定：原方法名 + Fallback）。
     * QPS 超限时返回 429 + Retry-After，防 client_secret 爆破。
     */
    public ResponseEntity<Map<String, Object>> tokenFallback(
            String grantType, String code, String redirectUri, String clientId,
            String clientSecret, String authorization, AkaliFallbackContext context) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "slow_down");
        body.put("error_description", "请求过于频繁，请稍后重试");
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** GET /oauth/userinfo：Bearer token 换用户信息。 */
    @GetMapping(value = "/userinfo", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> userinfo(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-SQLBOT-TOKEN", required = false) String askToken) {
        if (!properties.isEnabled()) {
            return oauthError("service_unavailable", "OAuth 授权服务未启用", HttpStatus.SERVICE_UNAVAILABLE);
        }
        String token = stripBearer(authorization);
        if (token == null || token.isEmpty()) {
            token = stripBearer(askToken);
        }
        long uid;
        try {
            Object loginId = (token == null || token.isEmpty()) ? null : StpUtil.getLoginIdByToken(token);
            if (loginId == null) {
                return oauthError("invalid_token", "access_token 无效或已过期", HttpStatus.UNAUTHORIZED);
            }
            uid = Long.parseLong(String.valueOf(loginId));
        } catch (NumberFormatException e) {
            return oauthError("invalid_token", "无法解析 token 对应的用户", HttpStatus.UNAUTHORIZED);
        }
        Optional<Map<String, Object>> row = userRepository.findById(uid);
        if (!row.isPresent()) {
            return oauthError("invalid_token", "token 对应的用户不存在", HttpStatus.UNAUTHORIZED);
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

    /** redirect_uri 逐字匹配应用配置的 oauth_redirect_uri（防开放重定向）。 */
    private static boolean acceptsRedirect(Map<String, Object> app, String redirectUri) {
        if (redirectUri == null || redirectUri.trim().isEmpty()) {
            return false;
        }
        String registered = Rows.str(app, "oauth_redirect_uri");
        return registered != null && !registered.isEmpty() && registered.equals(redirectUri.trim());
    }

    private int saTokenTimeout() {
        try {
            long timeout = cn.dev33.satoken.SaManager.getConfig().getTimeout();
            return timeout > 0 && timeout <= Integer.MAX_VALUE ? (int) timeout : 691200;
        } catch (Throwable ignored) {
            return 691200;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    static String stripBearer(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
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

    private static ResponseEntity<String> htmlError(String message) {
        return htmlError(message, HttpStatus.BAD_REQUEST);
    }

    private static ResponseEntity<String> htmlError(String message, HttpStatus status) {
        String html = "<!DOCTYPE html><html lang=\"zh\"><head><meta charset=\"utf-8\">"
                + "<title>授权失败</title></head><body><h3>授权失败</h3><p>" + esc(message) + "</p></body></html>";
        return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML).body(html);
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
        return "<!DOCTYPE html><html lang=\"zh\"><head><meta charset=\"utf-8\">"
                + "<title>授权 - askdata</title>"
                + "<style>body{font-family:sans-serif;margin:24px;color:#222}"
                + "#box{max-width:520px;margin:auto;border:1px solid #ddd;border-radius:8px;padding:20px}"
                + "iframe{width:100%;height:480px;border:0;margin-top:12px}"
                + "#msg{color:#666;font-size:14px}</style></head><body><div id=\"box\">"
                + "<h3>授权外部应用访问 askdata</h3>"
                + "<p id=\"msg\">请在下方窗口扫码或输入账号登录，登录后将自动完成授权…</p>"
                + "<iframe id=\"loginFrame\" src=\"/#/login\"></iframe></div>"
                + "<script>(function(){"
                + "var confirmUrl=" + quote(confirmUrl) + ";"
                + "var done=false;"
                + "function unwrap(v){if(!v)return null;var x=v;try{var o=JSON.parse(x);"
                + "if(o&&typeof o==='object'&&'value' in o){x=o.value;}}catch(e){}"
                + "if(typeof x==='string'&&x.charAt(0)==='\"'){try{x=JSON.parse(x);}catch(e){}}"
                + "return typeof x==='string'&&x?x:null;}"
                + "function findToken(){for(var i=0;i<localStorage.length;i++){"
                + "var k=localStorage.key(i);if(k&&/user\\.token$/.test(k)){"
                + "var t=unwrap(localStorage.getItem(k));if(t)return t;}}return null;}"
                + "function finish(code,redirect,state){if(done)return;done=true;"
                + "var sep=redirect.indexOf('?')>=0?'&':'?';"
                + "window.location.href=redirect+sep+'code='+encodeURIComponent(code)"
                + "+(state?'&state='+encodeURIComponent(state):'');}"
                + "setInterval(function(){if(done)return;var t=findToken();if(!t)return;"
                + "fetch(confirmUrl,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},"
                + "body:'token='+encodeURIComponent(t)}).then(function(r){return r.json();})"
                + ".then(function(d){var p=(d&&d.data&&typeof d.data==='object')?d.data:d;"
                + "if(p&&p.code&&typeof p.code==='string')finish(p.code,p.redirect_uri,p.state);"
                + "else if(p&&p.error){document.getElementById('msg').textContent='授权失败：'+(p.error_description||p.error);}})"
                + ".catch(function(){});},800);})();</script></body></html>";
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
