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
import java.util.concurrent.TimeUnit;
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
 * {@link FakeIssuer}），元数据或公钥收下请求一直不回，或者每 50 毫秒只给 1 个字节、几分钟才吐得完；读超时调成 300 毫秒。按测试规范
 * 不卡耗时上限：桩回不完，调用能结束只能是客户端自己按读超时放弃，耗时只核对不短于读超时（Spring 的 JDK 请求工厂在请求发出以后才开始
 * 计时，到点由定时线程触发，不会提前），另设总时限防止挂住。连接超时调成 30 秒（长过总时限），连接与读的超时接反了也会卡到总时限而失败。</p>
 *
 * @author 孙凯伦
 */
class SubjectTokenValidatorTest {

    private static final String METADATA_PATH = FakeIssuer.REALM_PATH + "/.well-known/openid-configuration";

    private static final String KEYS_PATH = FakeIssuer.REALM_PATH + "/protocol/openid-connect/certs";

    /** 卡住用例的读超时。 */
    private static final Duration READ_TIMEOUT = Duration.ofMillis(300);

    /** 总时限：远长于卡住用例的读超时 300 毫秒，短于用例的连接超时与库缺省的各 30 秒。 */
    private static final Duration HANG_GUARD = Duration.ofSeconds(10);

    /** 一点一点吐的正文在原有内容后面补的字节数：每 50 毫秒 1 个要吐几分钟，用例里吐不完。 */
    private static final int ENDLESS_PADDING = 10_000;

    private static FakeIssuer keycloak;

    /** {@link FakeIssuer} 的公钥集，扮 Keycloak 的桩原样返回。 */
    private static String keySet;

    private final SubjectTokenValidator validator = new SubjectTokenValidator(TtsTestRegistry.properties(), null, keycloak.issuer(),
            new FleetOAuth2Properties.JwkSet());

    /** 扮 Keycloak 的桩此刻怎么回元数据。 */
    private final AtomicReference<Reply> metadataReply = new AtomicReference<>(Reply.ANSWERS);

    /** 扮 Keycloak 的桩此刻怎么回公钥集合。 */
    private final AtomicReference<Reply> keysReply = new AtomicReference<>(Reply.ANSWERS);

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
    void stuckKeysAreReportedAsUnavailable() throws IOException, InterruptedException {
        String issuer = startStubKeycloak(Reply.ANSWERS, Reply.STUCK);
        SubjectTokenValidator stuck = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(stuck, tokenOf(issuer));
        assertRequested(METADATA_PATH, KEYS_PATH);
    }

    /**
     * 每次读都等得到字节，但整次请求到读超时就断开，不会被拖上几十秒。
     */
    @Test
    void tricklingKeysAreCutAtTheReadTimeout() throws IOException, InterruptedException {
        String issuer = startStubKeycloak(Reply.ANSWERS, Reply.TRICKLES);
        SubjectTokenValidator trickling = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(trickling, tokenOf(issuer));
        assertRequested(METADATA_PATH, KEYS_PATH);
    }

    @Test
    void stuckMetadataIsReportedAsUnavailable() throws IOException, InterruptedException {
        String issuer = startStubKeycloak(Reply.STUCK, Reply.ANSWERS);
        SubjectTokenValidator stuck = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(stuck, tokenOf(issuer));
        assertRequested(METADATA_PATH);
    }

    @Test
    void tricklingMetadataIsCutAtTheReadTimeout() throws IOException, InterruptedException {
        String issuer = startStubKeycloak(Reply.TRICKLES, Reply.ANSWERS);
        SubjectTokenValidator trickling = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(trickling, tokenOf(issuer));
        assertRequested(METADATA_PATH);
    }

    @Test
    void stuckKeysAtAConfiguredJwkSetUriAreReportedAsUnavailable() throws IOException, InterruptedException {
        String issuer = startStubKeycloak(Reply.ANSWERS, Reply.STUCK);
        SubjectTokenValidator stuck = new SubjectTokenValidator(TtsTestRegistry.properties(), issuer + "/protocol/openid-connect/certs",
                issuer, shortReadTimeout());

        assertUnavailableAfterTheReadTimeout(stuck, tokenOf(issuer));
        assertRequested(KEYS_PATH);
    }

    @Test
    void itRecoversOnceKeycloakAnswersAgain() throws IOException {
        String issuer = startStubKeycloak(Reply.STUCK, Reply.ANSWERS);
        SubjectTokenValidator recovering = new SubjectTokenValidator(TtsTestRegistry.properties(), null, issuer, shortReadTimeout());
        String token = tokenOf(issuer);

        assertUnavailableAfterTheReadTimeout(recovering, token);
        metadataReply.set(Reply.ANSWERS);
        keysReply.set(Reply.STUCK);
        assertUnavailableAfterTheReadTimeout(recovering, token);
        keysReply.set(Reply.ANSWERS);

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
     * 取不到元数据或公钥按暂时不可用报 {@link JwtException}（不是令牌不合格），不短于读超时才放弃。
     */
    private static void assertUnavailableAfterTheReadTimeout(SubjectTokenValidator validator, String token) {
        long started = System.nanoTime();
        Throwable failure = assertTimeoutPreemptively(HANG_GUARD, () -> catchThrowable(() -> validator.validate(token, "ai")),
                "Keycloak 卡住时一直等到了总时限：读超时没有生效，或连接与读的超时接反了");
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(failure).isInstanceOf(JwtException.class).isNotInstanceOf(BadJwtException.class).hasMessageNotContaining(token);
        assertThat(took).as("不短于读超时才放弃").isGreaterThanOrEqualTo(READ_TIMEOUT);
    }

    /**
     * 桩依次收到这几个请求，再没有别的，即不重发。请求用桩自己的记录（交给应答逻辑之前就记下）按总时限取，不看桩线程什么时候被调度。
     */
    private void assertRequested(String... paths) throws InterruptedException {
        for (String path : paths) {
            RecordedRequest recorded = stub.takeRequest(HANG_GUARD.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(recorded).as("桩收到 %s", path).isNotNull();
            assertThat(recorded.getPath()).isEqualTo(path);
        }
        assertThat(stub.getRequestCount()).as("各请求一次，不重发").isEqualTo(paths.length);
    }

    /** 连接 30 秒（长过总时限）、整次请求 300 毫秒。 */
    private static FleetOAuth2Properties.JwkSet shortReadTimeout() {
        FleetOAuth2Properties.JwkSet timeouts = new FleetOAuth2Properties.JwkSet();
        timeouts.setConnectTimeout(Duration.ofSeconds(30));
        timeouts.setReadTimeout(READ_TIMEOUT);
        return timeouts;
    }

    /** 签发方为桩的用户访问令牌，签名钥同 {@link FakeIssuer}。 */
    private static String tokenOf(String issuer) {
        return keycloak.token(claims -> claims.issuer(issuer).claim("user_id", "u1"));
    }

    /**
     * 起扮 Keycloak 的桩：元数据与公钥分别按 {@link #metadataReply}、{@link #keysReply} 回。同一个校验器会请求多次，应答带
     * {@code Connection: close}。
     *
     * @return 桩的签发方地址
     */
    private String startStubKeycloak(Reply metadataInitially, Reply keysInitially) throws IOException {
        metadataReply.set(metadataInitially);
        keysReply.set(keysInitially);
        stub = new MockWebServer();
        stub.start(InetAddress.getByName("127.0.0.1"), 0);
        String issuer = "http://127.0.0.1:" + stub.getPort() + FakeIssuer.REALM_PATH;
        String metadata = JSONObjectUtils.toJSONString(Map.of("issuer", issuer, "jwks_uri", issuer + "/protocol/openid-connect/certs"));
        stub.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath();
                if (METADATA_PATH.equals(path)) {
                    return reply(metadataReply.get(), metadata);
                }
                if (KEYS_PATH.equals(path)) {
                    return reply(keysReply.get(), keySet);
                }
                return new MockResponse().setResponseCode(404).setHeader("Connection", "close");
            }
        });
        return issuer;
    }

    /** 照常回给出的 JSON；不回时收下请求、一直不应答；慢慢吐时 JSON 后面补上 1 万个字节，每 50 毫秒给 1 个。 */
    private static MockResponse reply(Reply reply, String json) {
        return switch (reply) {
            case ANSWERS -> json(json);
            case STUCK -> new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
            case TRICKLES -> json(json.substring(0, json.lastIndexOf('}')) + ",\"padding\":\"" + "x".repeat(ENDLESS_PADDING) + "\"}")
                    .throttleBody(1, 50, TimeUnit.MILLISECONDS);
        };
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setHeader("Connection", "close").setBody(body);
    }

    /** 桩对一个接口的回法：照常回；收下请求一直不回；每 50 毫秒只给 1 个字节、几分钟才吐得完。 */
    private enum Reply {
        ANSWERS, STUCK, TRICKLES
    }
}
