package com.xiongx9527.askdata.system.oauth;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import com.xiongx9527.askdata.common.i18n.MessageResolver;
import com.xiongx9527.askdata.embedded.AssistantRepository;
import com.xiongx9527.askdata.system.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * OAuth 2.0 授权服务器端点单测。
 *
 * <p>覆盖：参数校验、授权码一次性、client_secret 校验、Basic 凭证、helper 方法。</p>
 */
class OAuthServerControllerTest {

    private OAuthClientProperties properties;
    private OAuthAuthorizationCodeStore codeStore;
    private OAuthRefreshTokenStore refreshTokenStore;
    private OAuthServerController controller;
    private UserRepository userRepository;
    private AssistantRepository assistantRepository;

    private static final String CLIENT_ID = "app-id-workbuddy";
    private static final String SECRET = "a-very-strong-app-secret-123456";
    private static final String REDIRECT = "https://workbuddy.example.com/oauth/callback";

    @BeforeEach
    void setUp() {
        properties = new OAuthClientProperties();
        properties.setEnabled(true);
        properties.setCodeTtlSeconds(300);
        CacheManager cacheManager = new ConcurrentMapCacheManager(
                OAuthAuthorizationCodeStore.CACHE_NAME, OAuthRefreshTokenStore.CACHE_NAME);
        codeStore = new OAuthAuthorizationCodeStore(cacheManager);
        refreshTokenStore = new OAuthRefreshTokenStore(cacheManager);
        userRepository = mock(UserRepository.class);
        assistantRepository = mock(AssistantRepository.class);
        Map<String, Object> app = new java.util.HashMap<>();
        app.put("app_id", CLIENT_ID);
        app.put("app_secret", SECRET);
        app.put("oauth_redirect_uri", REDIRECT);
        when(assistantRepository.findByAppId(CLIENT_ID)).thenReturn(Optional.of(app));
        MessageResolver messageResolver = mock(MessageResolver.class);
        when(messageResolver.get(anyString())).thenAnswer(inv -> inv.getArgument(0));
        controller = new OAuthServerController(properties, codeStore, refreshTokenStore, assistantRepository,
                userRepository, messageResolver);

        MockHttpServletRequest req = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        // userinfo/confirm 从 StpUtil.getTokenValue 读身份，需 Sa-Token 上下文
        SaTokenContextMockUtil.setMockContext();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        SaTokenContextMockUtil.clearContext();
    }

    @Test
    void authorizeValidatesClientRedirectAndResponseType() {
        assertEquals(400, controller.authorize(CLIENT_ID, REDIRECT, "token", "", "").getStatusCodeValue());
        assertEquals(400, controller.authorize("unknown", REDIRECT, "code", "", "").getStatusCodeValue());
        assertEquals(400, controller.authorize(CLIENT_ID, "https://evil.com/cb", "code", "", "").getStatusCodeValue());
        ResponseEntity<String> ok = controller.authorize(CLIENT_ID, REDIRECT, "code", "st", "read");
        assertEquals(200, ok.getStatusCodeValue());
        assertTrue(ok.getBody().contains("loginFrame"));
    }

    @Test
    void authorizeAcceptsMultipleRedirectUris() {
        // 用 ; 和换行配置多个回调地址，任一逐字匹配应通过；不在列表中的仍拒绝
        Map<String, Object> app = new java.util.HashMap<>();
        app.put("app_id", CLIENT_ID);
        app.put("app_secret", SECRET);
        app.put("oauth_redirect_uri", "https://a.example.com/cb;\nhttps://b.example.com/cb; https://c.example.com/cb");
        when(assistantRepository.findByAppId(CLIENT_ID)).thenReturn(Optional.of(app));

        assertEquals(200, controller.authorize(CLIENT_ID, "https://a.example.com/cb", "code", "", "").getStatusCodeValue());
        assertEquals(200, controller.authorize(CLIENT_ID, "https://b.example.com/cb", "code", "", "").getStatusCodeValue());
        assertEquals(200, controller.authorize(CLIENT_ID, "https://c.example.com/cb", "code", "", "").getStatusCodeValue());
        assertEquals(400, controller.authorize(CLIENT_ID, "https://evil.example.com/cb", "code", "", "").getStatusCodeValue());
    }

    @Test
    void disabledServerRejectsAllEndpoints() {
        properties.setEnabled(false);
        assertEquals(503, controller.authorize(CLIENT_ID, REDIRECT, "code", "", "").getStatusCodeValue());
        assertEquals(503, controller.confirm(CLIENT_ID, REDIRECT, "", "").getStatusCodeValue());
        assertEquals(503, controller.token("authorization_code", "code", REDIRECT, null, CLIENT_ID, SECRET, null).getStatusCodeValue());
        assertEquals(503, controller.userinfo().getStatusCodeValue());
    }

    @Test
    void confirmRejectsInvalidToken() {
        // 身份统一从 Sa-Token 上下文读取；设置无效令牌验证拒绝
        StpUtil.setTokenValue("invalid-token");
        ResponseEntity<Map<String, Object>> resp = controller.confirm(
                CLIENT_ID, REDIRECT, "", "");
        assertEquals(401, resp.getStatusCodeValue());
        assertEquals("access_denied", resp.getBody().get("error"));
    }

    @Test
    void codeIsSingleUseAndClientSecretRequired() {
        String code = codeStore.issue("sa-token-value", 1L, CLIENT_ID, REDIRECT, "read", 300);

        // 错误 secret → 401，且 code 不被消耗
        ResponseEntity<Map<String, Object>> bad = controller.token(
                "authorization_code", code, REDIRECT, null, CLIENT_ID, "wrong-secret", null);
        assertEquals(401, bad.getStatusCodeValue());
        assertEquals("invalid_client", bad.getBody().get("error"));

        // 正确 secret → 换到 token（access_token 即 Sa-Token）
        ResponseEntity<Map<String, Object>> ok = controller.token(
                "authorization_code", code, REDIRECT, null, CLIENT_ID, SECRET, null);
        assertEquals(200, ok.getStatusCodeValue());
        assertEquals("sa-token-value", ok.getBody().get("access_token"));
        assertEquals("Bearer", ok.getBody().get("token_type"));

        // 同一 code 第二次兑换 → 400（一次性）
        ResponseEntity<Map<String, Object>> replay = controller.token(
                "authorization_code", code, REDIRECT, null, CLIENT_ID, SECRET, null);
        assertEquals(400, replay.getStatusCodeValue());
        assertEquals("invalid_grant", replay.getBody().get("error"));
    }

    @Test
    void authorizationCodeExchangeReturnsRefreshToken() {
        String code = codeStore.issue("sa-token-value", 1L, CLIENT_ID, REDIRECT, "read", 300);
        ResponseEntity<Map<String, Object>> resp = controller.token(
                "authorization_code", code, REDIRECT, null, CLIENT_ID, SECRET, null);
        assertEquals(200, resp.getStatusCodeValue());
        String refreshToken = (String) resp.getBody().get("refresh_token");
        assertNotNull(refreshToken);
        assertFalse(refreshToken.isEmpty());
        assertNotNull(resp.getBody().get("refresh_token_expires_in"));
    }

    @Test
    void refreshTokenRotatesAndOldOneBecomesInvalid() {
        // 先换到 refresh_token
        String code = codeStore.issue("sa-token-value", 1L, CLIENT_ID, REDIRECT, "read", 300);
        ResponseEntity<Map<String, Object>> first = controller.token(
                "authorization_code", code, REDIRECT, null, CLIENT_ID, SECRET, null);
        String oldRefresh = (String) first.getBody().get("refresh_token");

        // 用 refresh_token 换新 token（sa-token mock 上下文可 login）
        ResponseEntity<Map<String, Object>> refreshed = controller.token(
                "refresh_token", null, null, oldRefresh, CLIENT_ID, SECRET, null);
        assertEquals(200, refreshed.getStatusCodeValue());
        assertNotNull(refreshed.getBody().get("access_token"));
        String newRefresh = (String) refreshed.getBody().get("refresh_token");
        assertNotNull(newRefresh);
        assertNotEquals(oldRefresh, newRefresh);

        // 旧 refresh_token 已轮换作废 → 400
        ResponseEntity<Map<String, Object>> replay = controller.token(
                "refresh_token", null, null, oldRefresh, CLIENT_ID, SECRET, null);
        assertEquals(400, replay.getStatusCodeValue());
        assertEquals("invalid_grant", replay.getBody().get("error"));
    }

    @Test
    void tokenRejectsWrongRedirectAndGrantType() {
        String code = codeStore.issue("sa-token-value", 1L, CLIENT_ID, REDIRECT, "read", 300);
        assertEquals(400, controller.token("client_credentials", code, REDIRECT, null, CLIENT_ID, SECRET, null)
                .getStatusCodeValue());
        assertEquals(400, controller.token("authorization_code", code, "https://evil.com/cb", null, CLIENT_ID, SECRET, null)
                .getStatusCodeValue());
    }

    @Test
    void basicAuthClientAndHelpers() {
        String basic = "Basic " + java.util.Base64.getEncoder().encodeToString(
                (CLIENT_ID + ":" + SECRET).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String code = codeStore.issue("sa-token-value", 1L, CLIENT_ID, REDIRECT, "read", 300);
        ResponseEntity<Map<String, Object>> resp = controller.token(
                "authorization_code", code, REDIRECT, null, null, null, basic);
        assertEquals(200, resp.getStatusCodeValue());

        assertArrayEquals(new String[]{CLIENT_ID, SECRET}, OAuthServerController.parseBasic(basic));
        assertNull(OAuthServerController.parseBasic("Bearer x"));
        assertEquals("abc", OAuthServerController.stripBearer("Bearer abc"));
        assertEquals("abc", OAuthServerController.stripBearer("abc"));
        assertTrue(OAuthServerController.secretEquals(SECRET, SECRET));
        assertFalse(OAuthServerController.secretEquals(SECRET, "wrong"));
        assertFalse(OAuthServerController.secretEquals("", ""));
    }

    @Test
    void userinfoRejectsInvalidToken() {
        StpUtil.setTokenValue("invalid-token");
        ResponseEntity<Map<String, Object>> resp = controller.userinfo();
        assertEquals(401, resp.getStatusCodeValue());
        assertEquals("invalid_token", resp.getBody().get("error"));
    }
}
