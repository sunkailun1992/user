package com.kellen.auth.tts;

import com.jayway.jsonpath.JsonPath;
import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.security.SecurityUser;
import com.kellen.security.http.servlet.HttpCallerIdentity;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.oauth2.FleetOAuth2Properties;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.kellen.security.txn.TxnTokenVerifier;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.VerifiedTxnToken;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 令牌端点（draft-ietf-oauth-transaction-tokens-11 第 11 节、RFC 8693、RFC 8705 第 2.1 节）。对端身份照第二期过滤器的做法写进请求属性；
 * 主体令牌由 {@link FakeIssuer} 签发，事务令牌经 {@link FakeTransit} 签名，业务上下文规则由占位的 {@code resolve} 给出。
 *
 * @author 孙凯伦
 */
class TokenExchangeControllerTest {

    /** 记录用的来源地址（RFC 3849 文档用地址）。 */
    private static final String CLIENT_IP = "2001:db8::7";

    private static FakeIssuer keycloak;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-08T00:00:00Z"));

    private final FakeTransit transit = new FakeTransit(clock);

    private final TtsProperties properties = TtsTestRegistry.properties();

    private final TxnSigningKeys signingKeys = new TxnSigningKeys(transit, properties, clock, new SimpleMeterRegistry());

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    /** 调过的 {@code resolve}：用户 ID 与请求的租户。 */
    private final List<String> resolved = new ArrayList<>();

    private MockMvc mvc;

    @BeforeAll
    static void startIssuer() {
        keycloak = FakeIssuer.start();
    }

    @AfterAll
    static void stopIssuer() {
        keycloak.close();
    }

    @BeforeEach
    void setUp() {
        mvc = mvc(new SubjectTokenValidator(properties, null, keycloak.issuer(), new FleetOAuth2Properties.JwkSet()));
    }

    @Test
    void issuesATxnTokenForAValidRequest() throws Exception {
        String accessToken = accessToken("u1", "kc-1");
        Map<String, String> form = form("ai", accessToken, "fleet.rpc");
        form.put("request_details", "{\"tenant_id\":\"t2\"}");

        MvcResult result = send(form, "ai")
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.token_type").value("N_A"))
                .andExpect(jsonPath("$.issued_token_type").value(TxnTokens.TOKEN_TYPE))
                .andExpect(jsonPath("$.expires_in").value(300))
                .andExpect(jsonPath("$.refresh_token").doesNotExist())
                .andExpect(jsonPath("$.scope").doesNotExist())
                .andReturn();

        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.access_token");
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.getHeader().getType()).isEqualTo(new JOSEObjectType("txntoken+jwt"));
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
        assertThat(jwt.getHeader().getKeyID()).isEqualTo("fleet-txn-token.v1");
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        assertThat(claims.getClaims()).as("不放权限码、角色、数据范围，也不放访问令牌")
                .containsOnlyKeys("iss", "aud", "iat", "exp", "txn", "sub", "scope", "req_wl", "tctx", "rctx");
        assertThat(claims.getIssuer()).isEqualTo("spiffe://github-dev/user");
        assertThat(claims.getAudience()).containsExactly("github-dev");
        assertThat(claims.getIssueTime().toInstant()).isEqualTo(clock.instant());
        assertThat(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime()).isEqualTo(300_000);
        assertThat(claims.getStringClaim("txn")).isNotBlank();
        assertThat(claims.getSubject()).isEqualTo("u1");
        assertThat(claims.getStringClaim("scope")).isEqualTo("fleet.rpc");
        assertThat(claims.getStringClaim("req_wl")).isEqualTo("spiffe://github-dev/ai");
        assertThat(claims.getJSONObjectClaim("tctx")).containsExactlyInAnyOrderEntriesOf(Map.of("tenant_id", "t2", "idp_sub", "kc-1"));
        assertThat(claims.getJSONObjectClaim("rctx"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("req_ip", CLIENT_IP, "authn", "keycloak", "transport", "https"));
        for (String segment : accessToken.split("\\.")) {
            assertThat(token).as("令牌里不含访问令牌的任何一段").doesNotContain(segment);
        }

        VerifiedTxnToken verified = new TxnTokenVerifier((selector, context) -> selector.select(signingKeys.published()),
                TtsTestRegistry.TRUST_DOMAIN, clock).verify(token);
        assertThat(verified.userId()).isEqualTo("u1");
        assertThat(verified.tenantId()).isEqualTo("t2");
        assertThat(verified.idpSubject()).isEqualTo("kc-1");
        assertThat(verified.scopes()).containsExactly("fleet.rpc");
        assertThat(verified.requestingWorkload()).isEqualTo(SpiffeId.forService("github-dev", "ai"));
        assertThat(resolved).containsExactly("u1@t2");
        assertThat(count("ai", "issued", "-")).isEqualTo(1);
    }

    @Test
    void defaultTenantIsUsedWhenRequestDetailsHasNone() throws Exception {
        for (String details : new String[]{null, "{}", "{\"tenant_id\":null}"}) {
            Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
            form.remove("request_details");
            if (details != null) {
                form.put("request_details", details);
            }

            JWTClaimsSet claims = issued(send(form, "ai"));

            assertThat(claims.getJSONObjectClaim("tctx")).as(String.valueOf(details)).containsEntry("tenant_id", "t1");
        }
        assertThat(resolved).containsOnly("u1@-");
    }

    @Test
    void requestContextIsOptional() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.remove("request_context");

        JWTClaimsSet claims = issued(send(form, "ai"));

        assertThat(claims.getJSONObjectClaim("rctx")).containsExactlyEntriesOf(Map.of("authn", "keycloak"));
    }

    @Test
    void theRequesterCannotChooseTheAuthenticationMethod() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.put("request_context", "{\"authn\":\"password\",\"transport\":\"http\"}");

        JWTClaimsSet claims = issued(send(form, "ai"));

        assertThat(claims.getJSONObjectClaim("rctx")).containsExactlyInAnyOrderEntriesOf(Map.of("authn", "keycloak", "transport", "http"));
    }

    @Test
    void invalidOrExpiredSubjectTokenIsInvalidRequest() throws Exception {
        Instant now = Instant.now();
        String expired = keycloak.token(claims -> claims.subject("kc-1").claim("user_id", "u1")
                .issueTime(java.util.Date.from(now.minusSeconds(900))).expirationTime(java.util.Date.from(now.minusSeconds(600))));

        for (String subjectToken : new String[]{expired, "not-a-jwt"}) {
            assertError(send(form("ai", subjectToken, "fleet.rpc"), "ai"), 400, "invalid_request", "bad_subject_token");
        }
        assertThat(resolved).isEmpty();
    }

    @Test
    void missingSubjectTokenIsInvalidRequest() throws Exception {
        for (String value : new String[]{null, ""}) {
            Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
            putOrRemove(form, "subject_token", value);

            assertError(send(form, "ai"), 400, "invalid_request", "missing_subject_token");
        }
    }

    @Test
    void audienceNotRegisteredForTheRequesterIsRejected() throws Exception {
        assertError(send(form("mcp", accessToken("u1", "kc-1"), "fleet.context"), "mcp"), 400, "invalid_request", "wrong_audience");
    }

    @Test
    void subjectWithoutUserIdIsRejected() throws Exception {
        assertError(send(form("ai", keycloak.machineToken("github-gateway"), "fleet.rpc"), "ai"), 400, "invalid_request", "no_user");
    }

    @Test
    void subMismatchIsRejected() throws Exception {
        assertError(send(form("ai", accessToken("u1", "kc-other"), "fleet.rpc"), "ai"), 400, "invalid_request", "subject_mismatch");

        assertThat(count("ai", "denied", "subject_mismatch")).isEqualTo(1);
    }

    @Test
    void disabledUserIsRejected() throws Exception {
        assertError(send(form("ai", accessToken("u-disabled", "kc-2"), "fleet.rpc"), "ai"), 400, "invalid_request", "user_disabled")
                .andExpect(content().string(not(containsString("u-disabled"))));
    }

    @Test
    void unknownUserIsRejected() throws Exception {
        assertError(send(form("ai", accessToken("u-missing", "kc-3"), "fleet.rpc"), "ai"), 400, "invalid_request", "user_not_found");
    }

    @Test
    void inaccessibleTenantIsRejected() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.put("request_details", "{\"tenant_id\":\"t9\"}");

        assertError(send(form, "ai"), 400, "invalid_request", "tenant_denied").andExpect(content().string(not(containsString("t9"))));
    }

    @Test
    void scopeBeyondTheRegistrationIsInvalidScope() throws Exception {
        for (String scope : new String[]{"fleet.rpc", "fleet.context fleet.rpc"}) {
            assertError(send(form("mcp", mcpToken(), scope), "mcp"), 400, "invalid_scope", "scope_not_registered");
        }
    }

    @Test
    void aRegisteredRpcScopeCoversTheContextScope() throws Exception {
        JWTClaimsSet claims = issued(send(form("ai", accessToken("u1", "kc-1"), "fleet.context"), "ai"));

        assertThat(claims.getStringClaim("scope")).isEqualTo("fleet.context");
        assertThat(issued(send(form("mcp", mcpToken(), "fleet.context"), "mcp")).getStringClaim("scope")).isEqualTo("fleet.context");
    }

    @Test
    void missingScopeIsInvalidScope() throws Exception {
        for (String value : new String[]{null, "", "   "}) {
            Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
            putOrRemove(form, "scope", value);

            assertError(send(form, "ai"), 400, "invalid_scope", "missing_scope");
        }
    }

    @Test
    void unknownScopeIsInvalidScope() throws Exception {
        for (String scope : new String[]{"fleet.admin", "fleet.rpc,fleet.context", "fleet.rpc openid"}) {
            assertError(send(form("ai", accessToken("u1", "kc-1"), scope), "ai"), 400, "invalid_scope", "unknown_scope");
        }
    }

    @Test
    void scopeIsReturnedOnlyWhenItDiffersFromTheRequest() throws Exception {
        MvcResult result = send(form("ai", accessToken("u1", "kc-1"), " fleet.rpc  fleet.rpc "), "ai")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("fleet.rpc"))
                .andReturn();

        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.access_token");
        assertThat(SignedJWT.parse(token).getJWTClaimsSet().getStringClaim("scope")).isEqualTo("fleet.rpc");
    }

    @Test
    void audienceOtherThanTheTrustDomainIsInvalidTarget() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.put("audience", "other-domain");

        assertError(send(form, "ai"), 400, "invalid_target", "audience_not_trust_domain");

        form.remove("audience");
        assertError(send(form, "ai"), 400, "invalid_request", "missing_audience");
    }

    @Test
    void missingClientIdIsInvalidClient() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.remove("client_id");

        assertError(send(form, "ai"), 401, "invalid_client", "missing_client_id");
        assertThat(count("unknown", "denied", "missing_client_id")).isEqualTo(1);
    }

    @Test
    void clientIdNotMatchingTheCertificateIsInvalidClient() throws Exception {
        assertError(send(form("ai", accessToken("u1", "kc-1"), "fleet.rpc"), "rag"), 401, "invalid_client", "client_mismatch");
    }

    @Test
    void noCertificateIsInvalidClient() throws Exception {
        assertError(send(form("ai", accessToken("u1", "kc-1"), "fleet.rpc"), null), 401, "invalid_client", "no_client_certificate");
    }

    @Test
    void unregisteredClientIsInvalidClient() throws Exception {
        assertError(send(form("dev-tools", accessToken("u1", "kc-1"), "fleet.rpc"), "dev-tools"), 401, "invalid_client",
                "unregistered_client");

        assertThat(count("unknown", "denied", "unregistered_client")).as("没登记的不当标签值").isEqualTo(1);
    }

    @Test
    void internallyInitiatedSubjectTypesAreRejectedByDefault() throws Exception {
        for (String type : new String[]{TxnTokens.SELF_SIGNED_TYPE, TxnTokens.UNSIGNED_JSON_TYPE,
                "urn:ietf:params:oauth:token-type:id_token"}) {
            Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
            form.put("subject_token_type", type);

            assertError(send(form, "ai"), 400, "invalid_request", "subject_type_not_allowed");
        }
    }

    @Test
    void wrongGrantTypeIsUnsupportedGrantType() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.put("grant_type", "client_credentials");

        assertError(send(form, "ai"), 400, "unsupported_grant_type", "grant_type_not_supported");

        form.remove("grant_type");
        assertError(send(form, "ai"), 400, "invalid_request", "missing_grant_type");
    }

    @Test
    void wrongRequestedTokenTypeIsInvalidRequest() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.put("requested_token_type", TxnTokens.ACCESS_TOKEN_TYPE);

        assertError(send(form, "ai"), 400, "invalid_request", "bad_requested_token_type");

        form.remove("requested_token_type");
        assertError(send(form, "ai"), 400, "invalid_request", "missing_requested_token_type");
    }

    @Test
    void malformedRequestDetailsOrContextIsInvalidRequest() throws Exception {
        for (String details : new String[]{"not-json", "[]", "{\"tenant_id\":5}", "{\"tenant_id\":\" \"}"}) {
            Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
            form.put("request_details", details);

            assertError(send(form, "ai"), 400, "invalid_request", "bad_request_details");
        }
        for (String context : new String[]{"not-json", "[]", "{\"req_ip\":5}", "{\"transport\":[\"https\"]}",
                "{\"req_ip\":\"" + "a".repeat(65) + "\"}", "{\"transport\":\"ht tp\"}"}) {
            Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
            form.put("request_context", context);

            assertError(send(form, "ai"), 400, "invalid_request", "bad_request_context");
        }
        assertThat(resolved).isEmpty();
    }

    @Test
    void repeatedParametersAreInvalidRequest() throws Exception {
        MockHttpServletRequestBuilder request = request(TxnTokens.TOKEN_PATH, form("ai", accessToken("u1", "kc-1"), "fleet.context"), "ai")
                .param("scope", "fleet.rpc");

        assertError(mvc.perform(request), 400, "invalid_request", "duplicate_parameter");
    }

    @Test
    void parametersInTheQueryStringAreInvalidRequest() throws Exception {
        Map<String, String> form = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        form.remove("audience");

        assertError(mvc.perform(request(TxnTokens.TOKEN_PATH + "?audience=github-dev", form, "ai")), 400, "invalid_request",
                "parameters_in_query");
    }

    @Test
    void checksRunInTheDesignedOrder() throws Exception {
        Map<String, String> everythingWrong = form("mcp", "not-a-jwt", "fleet.rpc");
        everythingWrong.put("grant_type", "client_credentials");
        assertError(send(everythingWrong, null), 401, "invalid_client", "no_client_certificate");
        assertError(send(everythingWrong, "mcp"), 400, "unsupported_grant_type", "grant_type_not_supported");

        Map<String, String> badTokenAndScope = form("mcp", "not-a-jwt", "fleet.rpc");
        assertError(send(badTokenAndScope, "mcp"), 400, "invalid_request", "bad_subject_token");

        Map<String, String> disabledAndScope = form("mcp",
                keycloak.token(claims -> claims.subject("kc-2").claim("user_id", "u-disabled").audience("github-mcp")), "fleet.rpc");
        assertError(send(disabledAndScope, "mcp"), 400, "invalid_request", "user_disabled");
    }

    @Test
    void transitFailureIs503AndCounted() throws Exception {
        transit.failNextSign();

        send(form("ai", accessToken("u1", "kc-1"), "fleet.rpc"), "ai")
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"));

        assertThat(count("ai", "unavailable", "transit_unavailable")).isEqualTo(1);
        send(form("ai", accessToken("u1", "kc-1"), "fleet.rpc"), "ai").andExpect(status().isOk());
    }

    @Test
    void anUnreachableIssuerIs503AndCounted() throws Exception {
        String issuer;
        String token;
        try (FakeIssuer stopped = FakeIssuer.start()) {
            issuer = stopped.issuer();
            token = stopped.token(claims -> claims.subject("kc-1").claim("user_id", "u1"));
        }
        MockMvc unreachable = mvc(new SubjectTokenValidator(properties, null, issuer, new FleetOAuth2Properties.JwkSet()));

        unreachable.perform(request(TxnTokens.TOKEN_PATH, form("ai", token, "fleet.rpc"), "ai"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        assertThat(count("ai", "unavailable", "issuer_unavailable")).isEqualTo(1);
        assertThat(resolved).isEmpty();
    }

    @Test
    void errorBodiesFollowRfc6749() throws Exception {
        Map<String, String> noClient = form("ai", accessToken("u1", "kc-1"), "fleet.rpc");
        noClient.remove("client_id");
        Map<String, String> badScope = form("ai", accessToken("u1", "kc-1"), "fleet.admin");

        for (ResultActions actions : List.of(send(noClient, "ai"), send(badScope, "ai"))) {
            MvcResult result = actions
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                    .andReturn();
            Map<String, Object> body = JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$");
            assertThat(body).containsOnlyKeys("error", "error_description");
            assertThat((String) body.get("error_description")).as("RFC 6749 第 5.2 节的字符集")
                    .matches("[\\x20-\\x21\\x23-\\x5B\\x5D-\\x7E]+");
        }
    }

    private MockMvc mvc(SubjectTokenValidator subjectTokens) {
        TxnTokenIssuer issuer = new TxnTokenIssuer(signingKeys, new TransitJwsSigner(transit, "fleet-txn-token"), properties,
                TtsTestRegistry.TRUST_DOMAIN, clock);
        AuthSecurityContextResolver securityContext = mock(AuthSecurityContextResolver.class);
        when(securityContext.resolve(any(), any())).thenAnswer(invocation -> resolve(invocation.getArgument(0), invocation.getArgument(1)));
        TokenExchangeController controller = new TokenExchangeController(properties, subjectTokens, securityContext, issuer,
                TtsTestRegistry.TRUST_DOMAIN, registry);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    /** 业务上下文规则的占位：u1 的租户是 t1、t2（缺省 t1），Keycloak 用户 ID 是 kc-1；u-disabled 已停用；其余不存在。 */
    private SecurityContextResult resolve(String userId, String requestedTenantId) {
        resolved.add(userId + "@" + (requestedTenantId == null ? "-" : requestedTenantId));
        return switch (userId) {
            case "u1" -> {
                String tenantId = requestedTenantId == null || requestedTenantId.isBlank() ? "t1" : requestedTenantId;
                yield List.of("t1", "t2").contains(tenantId)
                        ? SecurityContextResult.ok(SecurityUser.builder().userId("u1").username("alice").tenantId(tenantId)
                        .deptId("d1").dataScope("ALL").authorities(List.of("user:read", "ROLE_admin")).enabled(true)
                        .tenantIds(List.of("t1", "t2")).idpSubject("kc-1").build())
                        : SecurityContextResult.of(SecurityContextResult.Status.TENANT_DENIED);
            }
            case "u-disabled" -> SecurityContextResult.of(SecurityContextResult.Status.DISABLED);
            default -> SecurityContextResult.of(SecurityContextResult.Status.USER_NOT_FOUND);
        };
    }

    private static String accessToken(String userId, String subject) {
        return keycloak.token(claims -> claims.subject(subject).claim("user_id", userId));
    }

    private static String mcpToken() {
        return keycloak.token(claims -> claims.subject("kc-1").claim("user_id", "u1").audience("github-mcp"));
    }

    /** 申请方照 utils 的 {@code HttpTxnTokenServiceClient} 发的表单。 */
    private static Map<String, String> form(String clientId, String subjectToken, String scope) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", TxnTokens.GRANT_TYPE);
        form.put("requested_token_type", TxnTokens.TOKEN_TYPE);
        form.put("audience", TtsTestRegistry.TRUST_DOMAIN);
        form.put("scope", scope);
        form.put("subject_token", subjectToken);
        form.put("subject_token_type", TxnTokens.ACCESS_TOKEN_TYPE);
        form.put("client_id", clientId);
        form.put("request_details", "{\"tenant_id\":\"t1\"}");
        form.put("request_context", "{\"req_ip\":\"" + CLIENT_IP + "\",\"authn\":\"keycloak\",\"transport\":\"https\"}");
        return form;
    }

    private static void putOrRemove(Map<String, String> form, String name, String value) {
        if (value == null) {
            form.remove(name);
        } else {
            form.put(name, value);
        }
    }

    private ResultActions send(Map<String, String> form, String peerService) throws Exception {
        return mvc.perform(request(TxnTokens.TOKEN_PATH, form, peerService));
    }

    /** 对端身份照第二期 {@code HttpPeerIdentityFilter} 的做法写进请求属性；{@code null} 表示没有客户端证书。 */
    private static MockHttpServletRequestBuilder request(String uri, Map<String, String> form, String peerService) {
        MockHttpServletRequestBuilder request = post(uri).contentType(MediaType.APPLICATION_FORM_URLENCODED);
        form.forEach(request::param);
        if (peerService != null) {
            request.requestAttr(HttpCallerIdentity.class.getName(), SpiffeId.forService(TtsTestRegistry.TRUST_DOMAIN, peerService));
        }
        return request;
    }

    private static ResultActions assertError(ResultActions actions, int status, String error, String reason) throws Exception {
        return actions.andExpect(status().is(status))
                .andExpect(jsonPath("$.error").value(error))
                .andExpect(jsonPath("$.error_description").value(reason))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"));
    }

    private static JWTClaimsSet issued(ResultActions actions) throws Exception {
        MvcResult result = actions.andExpect(status().isOk()).andReturn();
        return SignedJWT.parse((String) JsonPath.read(result.getResponse().getContentAsString(), "$.access_token")).getJWTClaimsSet();
    }

    private double count(String requester, String result, String reason) {
        Counter counter = registry.find("fleet.tts.tokens").tags("requester", requester, "result", result, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
