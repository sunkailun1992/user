package com.kellen.auth.keycloak;

import com.kellen.security.oauth2.client.FleetOAuth2ClientAutoConfiguration;
import com.kellen.utils.enumeration.ReturnCode;
import com.kellen.utils.exception.UserException;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Keycloak 管理接口的超时（服务间熔断设计稿“Redis、数据库、Keycloak 与 OpenBao”）：连接 2 秒、读 5 秒，键
 * {@code fleet.keycloak.admin.connect-timeout}、{@code fleet.keycloak.admin.read-timeout}，都必须大于 0。管理接口卡住时，账号同步按现有的
 * “同步到 Keycloak 失败”报错，不一直等下去。
 *
 * <p>MockWebServer 扮 Keycloak：令牌接口照常发令牌，管理接口收下请求后一直不回，或者每 50 毫秒只给 1 个字节、几分钟才吐得完。按测试规范
 * 不卡耗时上限：桩回不完，调用能结束只能是客户端自己按读超时放弃；耗时只核对不短于读超时，另设总时限防止挂住。用例把连接超时调成 30 秒（长过总时限），
 * 连接与读的超时接反了也会卡到总时限而失败。</p>
 *
 * <p>不短于读超时是有保证的：Spring 的 JDK 请求工厂在请求发出以后才开始计时，到点由定时线程触发，不会提前。读超时配成 5.5 秒（比缺省
 * 5 秒长）的那一例靠这个下限证明用上了配置的值：写死或退回 5 秒时会早于 5.5 秒放弃。</p>
 *
 * @author 孙凯伦
 */
class KeycloakAccountTimeoutTest {

    private static final String REALM_PATH = "/realms/github-dev";

    private static final String TOKEN_PATH = REALM_PATH + "/protocol/openid-connect/token";

    private static final String ACCOUNT_REQUEST = "GET /admin" + REALM_PATH + "/users/kc-1";

    /** 短的读超时：用例都在它到点时放弃。 */
    private static final Duration SHORT_READ_TIMEOUT = Duration.ofMillis(300);

    /** 比缺省 5 秒长的读超时，用来区分配置的值与缺省或写死的 5 秒。 */
    private static final Duration LONG_READ_TIMEOUT = Duration.ofMillis(5500);

    /** 短读超时用例的总时限：远长于 300 毫秒，短于原来写死的 10 秒和用例的连接超时 30 秒。 */
    private static final Duration HANG_GUARD = Duration.ofSeconds(8);

    /** 长读超时用例的总时限：远长于 5.5 秒，短于用例的连接超时 30 秒。 */
    private static final Duration LONG_HANG_GUARD = Duration.ofSeconds(15);

    /** 一点一点吐的账号：1 万多个字节，每 50 毫秒 1 个要吐几分钟，用例里吐不完。 */
    private static final String ENDLESS_ACCOUNT = "{\"id\":\"kc-1\",\"note\":\"" + "x".repeat(10_000) + "\"}";

    /** 管理接口此刻的样子。 */
    private final AtomicReference<AdminApi> adminApi = new AtomicReference<>(AdminApi.STUCK);

    private final MockWebServer keycloak = new MockWebServer();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(KeycloakAccountConfiguration.class)
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
                    OAuth2ClientAutoConfiguration.class, FleetOAuth2ClientAutoConfiguration.class))
            .withPropertyValues(
                    "spring.security.oauth2.client.registration.keycloak-admin.provider=keycloak",
                    "spring.security.oauth2.client.registration.keycloak-admin.client-id=github-user-admin",
                    "spring.security.oauth2.client.registration.keycloak-admin.client-secret=" + UUID.randomUUID(),
                    "spring.security.oauth2.client.registration.keycloak-admin.authorization-grant-type=client_credentials",
                    "fleet.keycloak.admin.client-registration-id=keycloak-admin");

    @BeforeEach
    void startKeycloak() throws IOException {
        keycloak.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (TOKEN_PATH.equals(request.getPath())) {
                    return new MockResponse().setHeader("Content-Type", "application/json").setHeader("Connection", "close")
                            .setBody("{\"access_token\":\"stub-access-token\",\"token_type\":\"Bearer\",\"expires_in\":300}");
                }
                return switch (adminApi.get()) {
                    case STUCK -> new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
                    case TRICKLE -> new MockResponse().setHeader("Content-Type", "application/json")
                            .setBody(ENDLESS_ACCOUNT).throttleBody(1, 50, TimeUnit.MILLISECONDS);
                };
            }
        });
        keycloak.start(InetAddress.getByName("127.0.0.1"), 0);
    }

    @AfterEach
    void stopKeycloak() throws IOException {
        keycloak.shutdown();
    }

    @Test
    void adminTimeoutsDefaultToTwoAndFiveSeconds() {
        runner.withPropertyValues(keycloakAt(keycloak)).run(context -> {
            KeycloakAdminProperties properties = context.getBean(KeycloakAdminProperties.class);
            assertThat(properties.getConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(properties.getReadTimeout()).isEqualTo(Duration.ofSeconds(5));
        });
    }

    /**
     * 读超时写 0 在 JDK 客户端里等于不限时，负数让每个请求立刻失败：都不收，启动失败，消息只写键名。
     */
    @Test
    void timeoutsThatAreNotPositiveFailTheStartup() {
        runner.withPropertyValues(keycloakAt(keycloak)).withPropertyValues("fleet.keycloak.admin.read-timeout=0")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessage("fleet.keycloak.admin.read-timeout 必须大于 0"));
        runner.withPropertyValues(keycloakAt(keycloak)).withPropertyValues("fleet.keycloak.admin.connect-timeout=-1s")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessage("fleet.keycloak.admin.connect-timeout 必须大于 0"));
    }

    /**
     * Nacos 里键留空不会变成不限时，按缺省 5 秒。
     */
    @Test
    void anEmptyReadTimeoutKeepsTheDefault() {
        runner.withPropertyValues(keycloakAt(keycloak)).withPropertyValues("fleet.keycloak.admin.read-timeout=")
                .run(context -> assertThat(context.getBean(KeycloakAdminProperties.class).getReadTimeout())
                        .isEqualTo(Duration.ofSeconds(5)));
    }

    @Test
    void aStuckAdminApiEndsAtTheReadTimeout() {
        adminApi.set(AdminApi.STUCK);
        assertSyncFailsAfterTheReadTimeout(SHORT_READ_TIMEOUT, HANG_GUARD);
    }

    /**
     * 每次读都等得到字节，但整次请求到读超时就断开，不会被拖上几十秒。
     */
    @Test
    void aTricklingAdminApiIsCutAtTheReadTimeout() {
        adminApi.set(AdminApi.TRICKLE);
        assertSyncFailsAfterTheReadTimeout(SHORT_READ_TIMEOUT, HANG_GUARD);
    }

    /**
     * 读超时配成 5.5 秒：不短于 5.5 秒才放弃，说明用的是配置的值，不是缺省或写死的 5 秒。
     */
    @Test
    void theConfiguredReadTimeoutIsTheOneUsed() {
        adminApi.set(AdminApi.STUCK);
        assertSyncFailsAfterTheReadTimeout(LONG_READ_TIMEOUT, LONG_HANG_GUARD);
    }

    /**
     * 停用账号（先取回整份账号）按“同步到 Keycloak 失败”报错，不短于读超时才放弃，管理接口只请求一次。
     */
    private void assertSyncFailsAfterTheReadTimeout(Duration readTimeout, Duration hangGuard) {
        runner.withPropertyValues(keycloakAt(keycloak))
                .withPropertyValues("fleet.keycloak.admin.connect-timeout=30s",
                        "fleet.keycloak.admin.read-timeout=" + readTimeout.toMillis() + "ms")
                .run(context -> {
                    KeycloakAdminProperties properties = context.getBean(KeycloakAdminProperties.class);
                    assertThat(properties.getConnectTimeout()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(properties.getReadTimeout()).isEqualTo(readTimeout);
                    KeycloakAccountClient client = context.getBean(KeycloakAccountClient.class);

                    long started = System.nanoTime();
                    Throwable failure = assertTimeoutPreemptively(hangGuard, () -> catchThrowable(() -> client.setEnabled("kc-1", false)),
                            "管理接口回不完时一直等到了总时限：读超时没有生效，或连接与读的超时接反了");
                    Duration took = Duration.ofNanos(System.nanoTime() - started);

                    assertThat(failure).isInstanceOfSatisfying(UserException.class,
                            ex -> assertThat(ex.getReturnCode()).isEqualTo(ReturnCode.THIRD_PARTY_SERVICE_ERROR));
                    assertThat(took).as("不短于读超时才放弃").isGreaterThanOrEqualTo(readTimeout);
                    assertRequested("POST " + TOKEN_PATH, ACCOUNT_REQUEST);
                });
    }

    /**
     * 桩依次收到这几个请求，再没有别的，即不重发。请求用桩自己的记录（交给应答逻辑之前就记下）按总时限取，不看桩线程什么时候被调度。
     */
    private void assertRequested(String... expected) throws InterruptedException {
        for (String request : expected) {
            RecordedRequest recorded = keycloak.takeRequest(HANG_GUARD.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(recorded).as("桩收到 %s", request).isNotNull();
            assertThat(recorded.getMethod() + " " + recorded.getPath()).isEqualTo(request);
        }
        assertThat(keycloak.getRequestCount()).as("取一次令牌，管理接口只请求一次，不重发").isEqualTo(expected.length);
    }

    /** 管理接口的两种卡法：收下请求一直不回；每 50 毫秒只给 1 个字节。 */
    private enum AdminApi {
        STUCK, TRICKLE
    }

    /** 管理接口与令牌接口都指向扮 Keycloak 的桩。 */
    private static String[] keycloakAt(MockWebServer keycloak) {
        String issuer = "http://127.0.0.1:" + keycloak.getPort() + REALM_PATH;
        return new String[]{"fleet.keycloak.admin.issuer-uri=" + issuer,
                "spring.security.oauth2.client.provider.keycloak.token-uri=" + issuer + "/protocol/openid-connect/token"};
    }
}
