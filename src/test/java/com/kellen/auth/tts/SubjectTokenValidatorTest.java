package com.kellen.auth.tts;

import com.kellen.security.oauth2.FleetOAuth2Properties;
import com.kellen.security.oauth2.test.FakeIssuer;
import com.nimbusds.jose.util.JSONObjectUtils;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * 主体令牌（用户的访问令牌）的校验：签发方与 user 的资源服务器相同，只收 RS256，签发时间照资源服务器的规则核，受众按申请方的
 * 登记逐个核对，必须带 {@code user_id}（计划取舍 22）。
 *
 * <p>取元数据与公钥的超时（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）：同资源服务器的
 * {@code fleet.security.oauth2.jwk-set.*}，缺省连接 2 秒、整次请求 5 秒。卡住的用例由 MockWebServer 扮 Keycloak（公钥集原样取自
 * {@link FakeIssuer}），读超时调成 300 毫秒；按测试规范不卡耗时上限：桩始终不回，调用能结束只能是客户端自己按读超时放弃，耗时只核对
 * 不短于读超时，另设总时限防止挂住。连接超时调成 30 秒（长过总时限），连接与读的超时接反了也会卡到总时限而失败。</p>
 *
 * @author 孙凯伦
 */
class SubjectTokenValidatorTest {

    private static final String METADATA_PATH = FakeIssuer.REALM_PATH + "/.well-known/openid-configuration";

    private static final String KEYS_PATH = FakeIssuer.REALM_PATH + "/protocol/openid-connect/certs";

    /** 总时限：远长于卡住用例的读超时 300 毫秒，短于用例的连接超时与库缺省的各 30 秒。 */
    private static final Duration HANG_GUARD = Duration.ofSeconds(10);

    private static FakeIssuer keycloak;

    /** {@link FakeIssuer} 的公钥集，扮 Keycloak 的桩原样返回。 */
    private static String keySet;

    private final SubjectTokenValidator validator = new SubjectTokenValidator(TtsTestRegistry.properties(), null, keycloak.issuer(),
            new FleetOAuth2Properties.JwkSet());

    /** 扮 Keycloak 的桩此刻的状态。 */
    private final AtomicReference<KeycloakState> state = new AtomicReference<>(KeycloakState.ANSWERS);

    /** 桩收到的请求路径。 */
    private final List<String> requested = new CopyOnWriteArrayList<>();

    /** 扮 Keycloak 的桩，只在卡住的用例里起。 */
    private MockWebServer stub;

    @BeforeAll
    static void startIssuer() throws IOException, InterruptedException {
        keycloak = FakeIssuer.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            keySet = client.send(HttpRequest.newBuilder(URI.create(keycloak.issuer() + "/protocol/openid-connect/certs")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    @AfterAll
    static void stopIssuer() {
        keycloak.close();
    }

    @AfterEach
    void stopStub() throws IOException {
        if (stub != null) {
            stub.shutdown();
        }
    }

    @Test
    void acceptsAnAccessTokenWhoseAudienceIsRegisteredForTheRequester() {
        Jwt jwt = validator.validate(keycloak.userToken("u1"), "ai");

        assertThat(jwt.getClaimAsString("user_id")).isEqualTo("u1");
    }

    @Test
    void eachRequesterAcceptsOnlyItsOwnAudiences() {
        assertThat(validator.validate(keycloak.exchangedToken("u1"), "ai-agent").getClaimAsString("user_id")).isEqualTo("u1");

        denied(() -> validator.validate(keycloak.exchangedToken("u1"), "ai"), "wrong_audience");
        denied(() -> validator.validate(keycloak.userToken("u1"), "mcp"), "wrong_audience");
        denied(() -> validator.validate(keycloak.userToken("u1"), "dev-tools"), "wrong_audience");
    }

    @Test
    void aTokenWithoutAUserIsNoUser() {
        denied(() -> validator.validate(keycloak.machineToken("github-ai"), "ai"), "no_user");
        denied(() -> validator.validate(keycloak.token(claims -> claims.claim("user_id", " ")), "ai"), "no_user");
        denied(() -> validator.validate(keycloak.token(claims -> claims.claim("user_id", 42)), "ai"), "no_user");
    }

    @Test
    void invalidTokensAreBadSubjectTokens() {
        Instant now = Instant.now();
        Map<String, String> tokens = Map.of(
                "不是 JWT", "not-a-jwt",
                "过期", keycloak.token(claims -> claims.claim("user_id", "u1")
                        .issueTime(Date.from(now.minusSeconds(900))).expirationTime(Date.from(now.minusSeconds(600)))),
                "别的签发方", keycloak.token(claims -> claims.claim("user_id", "u1").issuer("https://keycloak.invalid/realms/other")),
                "RS512", keycloak.rs512Token("u1"),
                "HS256", keycloak.hs256Token("u1"),
                "没有签发时间", keycloak.token(claims -> claims.claim("user_id", "u1").issueTime(null)),
                "签发时间在将来", keycloak.token(claims -> claims.claim("user_id", "u1").issueTime(Date.from(now.plusSeconds(600)))
                        .expirationTime(Date.from(now.plusSeconds(900)))),
                "签名被改", tampered(keycloak.userToken("u1")));

        tokens.forEach((name, token) -> denied(() -> validator.validate(token, "ai"), "bad_subject_token"));
    }

    @Test
    void aConfiguredJwkSetUriIsUsedAndTheIssuerIsStillChecked() {
        SubjectTokenValidator withJwkSetUri = new SubjectTokenValidator(TtsTestRegistry.properties(),
                keycloak.issuer() + "/protocol/openid-connect/certs", keycloak.issuer(), new FleetOAuth2Properties.JwkSet());

        assertThat(withJwkSetUri.validate(keycloak.userToken("u1"), "ai").getClaimAsString("user_id")).isEqualTo("u1");
        denied(() -> withJwkSetUri.validate(keycloak.token(claims -> claims.claim("user_id", "u1")
                .issuer("https://keycloak.invalid/realms/other")), "ai"), "bad_subject_token");
    }

    @Test
    void anUnreachableIssuerIsATechnicalFailureNotABadToken() {
        String issuer;
        String token;
        try (FakeIssuer stopped = FakeIssuer.start()) {
            issuer = stopped.issuer();
            token = stopped.userToken("u1");
        }

        SubjectTokenValidator unreachable = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer,
                new FleetOAuth2Properties.JwkSet());

        assertThatThrownBy(() -> unreachable.validate(token, "ai"))
                .isInstanceOf(JwtException.class)
                .isNotInstanceOf(BadJwtException.class)
                .hasMessageNotContaining(token);
    }

    @Test
    void constructingDoesNotContactTheIssuer() {
        assertThatCode(() -> new SubjectTokenValidator(TtsTestRegistry.properties(), null, "https://keycloak.invalid/realms/github-dev",
                new FleetOAuth2Properties.JwkSet())).doesNotThrowAnyException();
    }

    @Test
    void stuckKeysAreReportedAsUnavailable() throws IOException {
        String issuer = startStubKeycloak(KeycloakState.KEYS_STUCK);
        SubjectTokenValidator stuck = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(stuck, tokenOf(issuer));
        assertThat(requested).as("元数据、公钥各请求一次，不重发").containsExactly(METADATA_PATH, KEYS_PATH);
    }

    @Test
    void stuckMetadataIsReportedAsUnavailable() throws IOException {
        String issuer = startStubKeycloak(KeycloakState.METADATA_STUCK);
        SubjectTokenValidator stuck = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(stuck, tokenOf(issuer));
        assertThat(requested).containsExactly(METADATA_PATH);
    }

    @Test
    void stuckKeysAtAConfiguredJwkSetUriAreReportedAsUnavailable() throws IOException {
        String issuer = startStubKeycloak(KeycloakState.KEYS_STUCK);
        SubjectTokenValidator stuck = new SubjectTokenValidator(TtsTestRegistry.properties(), issuer + "/protocol/openid-connect/certs",
                issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(stuck, tokenOf(issuer));
        assertThat(requested).containsExactly(KEYS_PATH);
    }

    @Test
    void itRecoversOnceKeycloakAnswersAgain() throws IOException {
        String issuer = startStubKeycloak(KeycloakState.METADATA_STUCK);
        SubjectTokenValidator recovering = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());
        String token = tokenOf(issuer);

        assertUnavailableAfterTheReadTimeout(recovering, token);
        state.set(KeycloakState.KEYS_STUCK);
        assertUnavailableAfterTheReadTimeout(recovering, token);
        state.set(KeycloakState.ANSWERS);

        assertThat(recovering.validate(token, "ai").getClaimAsString("user_id")).as("Keycloak 恢复后不用重启").isEqualTo("u1");
    }

    private static void denied(ThrowingCallable call, String reason) {
        assertThatThrownBy(call).as(reason).isInstanceOfSatisfying(TtsDeniedException.class, e -> {
            assertThat(e.error()).isEqualTo("invalid_request");
            assertThat(e.reason()).isEqualTo(reason);
        });
    }

    /** 改签名中间的一个字符（末尾字符含填充位，改了可能不变）。 */
    private static String tampered(String token) {
        List<String> parts = List.of(token.split("\\."));
        char[] signature = parts.get(2).toCharArray();
        int middle = signature.length / 2;
        signature[middle] = signature[middle] == 'A' ? 'B' : 'A';
        return parts.get(0) + "." + parts.get(1) + "." + new String(signature);
    }

    /**
     * 取不到元数据或公钥按暂时不可用报 {@link JwtException}（不是令牌不合格），等满读超时才放弃。
     */
    private static void assertUnavailableAfterTheReadTimeout(SubjectTokenValidator validator, String token) {
        long started = System.nanoTime();
        Throwable failure = assertTimeoutPreemptively(HANG_GUARD, () -> catchThrowable(() -> validator.validate(token, "ai")),
                "Keycloak 卡住时一直等到了总时限：读超时没有生效，或连接与读的超时接反了");
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(failure).isInstanceOf(JwtException.class).isNotInstanceOf(BadJwtException.class).hasMessageNotContaining(token);
        assertThat(took).as("等满读超时才放弃（JDK 客户端按毫秒截断计时，留 50 毫秒）").isGreaterThanOrEqualTo(Duration.ofMillis(250));
    }

    /** 连接 30 秒（长过总时限）、整次请求 300 毫秒。 */
    private static FleetOAuth2Properties.JwkSet shortReadTimeout() {
        FleetOAuth2Properties.JwkSet timeouts = new FleetOAuth2Properties.JwkSet();
        timeouts.setConnectTimeout(Duration.ofSeconds(30));
        timeouts.setReadTimeout(Duration.ofMillis(300));
        return timeouts;
    }

    /** 签发方为桩的用户访问令牌，签名钥同 {@link FakeIssuer}。 */
    private static String tokenOf(String issuer) {
        return keycloak.token(claims -> claims.issuer(issuer).claim("user_id", "u1"));
    }

    /**
     * 起扮 Keycloak 的桩：元数据与公钥按 {@link #state} 回或不回（不回时收下请求、一直不应答）。同一个校验器会请求多次，应答带
     * {@code Connection: close}。
     *
     * @return 桩的签发方地址
     */
    private String startStubKeycloak(KeycloakState initial) throws IOException {
        state.set(initial);
        stub = new MockWebServer();
        stub.start(InetAddress.getByName("127.0.0.1"), 0);
        String issuer = "http://127.0.0.1:" + stub.getPort() + FakeIssuer.REALM_PATH;
        String metadata = JSONObjectUtils.toJSONString(Map.of("issuer", issuer, "jwks_uri", issuer + "/protocol/openid-connect/certs"));
        stub.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath();
                requested.add(path);
                KeycloakState now = state.get();
                if (METADATA_PATH.equals(path)) {
                    return now == KeycloakState.METADATA_STUCK ? stuck() : json(metadata);
                }
                if (KEYS_PATH.equals(path)) {
                    return now == KeycloakState.KEYS_STUCK ? stuck() : json(keySet);
                }
                return new MockResponse().setResponseCode(404).setHeader("Connection", "close");
            }
        });
        return issuer;
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setHeader("Connection", "close").setBody(body);
    }

    private static MockResponse stuck() {
        return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
    }

    /** 扮 Keycloak 的桩的几种状态：都正常、元数据不回、公钥不回。 */
    private enum KeycloakState {
        ANSWERS, METADATA_STUCK, KEYS_STUCK
    }
}
