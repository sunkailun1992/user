package com.kellen.auth.tts;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.auth.support.ContextSigningFixture;
import com.kellen.auth.support.UserContextTestModes;
import com.kellen.config.web.CanaryGrantBindingFilter;
import com.kellen.rpc.user.UserRpcService;
import com.kellen.security.SecurityUser;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.oauth2.FleetResourceServerAutoConfiguration;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenServiceClient;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextModes;
import com.kellen.security.txn.VerifiedTxnToken;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static com.kellen.auth.support.ContextSigningFixture.NOW;
import static com.kellen.auth.support.ContextSigningFixture.TRUST_DOMAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * user 自己的业务上下文来源：在本地计算，不经 Dubbo、不向令牌服务申请令牌。{@code off} 照旧走不签名的缓存；其余模式走签名的缓存，
 * 加载器在本地计算并签名；灰度核验没通过的请求直接计算、不进缓存；签不出来时 strict 按暂不可用（503），permissive 记
 * {@code would_reject} 后退回本地计算。缓存与核对器是真的（不连 Redis），签名用内存里的 Transit。
 *
 * @author 孙凯伦
 */
class LocalSecurityContextSourceTest {

    private static final String METRIC = "fleet.user.context.decisions";

    private final ContextSigningFixture signing = new ContextSigningFixture();

    private final AuthSecurityContextResolver resolver = mock(AuthSecurityContextResolver.class);

    private SecurityUserCache cache;

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        cache = newCache();
        registry = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(registry);
        when(resolver.resolve("u1", "t1")).thenReturn(SecurityContextResult.ok(alice()));
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
        RequestContextHolder.resetRequestAttributes();
        RpcContext.removeServiceContext();
    }

    @Test
    void offKeepsTheUnsignedCacheAndTheLocalComputation() {
        LocalSecurityContextSource source = source("off", null);

        SecurityContextResult first = source.load("u1", "t1", TxnTokenSession.unavailable());
        SecurityContextResult second = source.load("u1", "t1", TxnTokenSession.unavailable());

        assertThat(first.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(second.getUser()).usingRecursiveComparison().isEqualTo(alice());
        verify(resolver, times(1)).resolve("u1", "t1");
    }

    @Test
    void strictSignsLocallyAndKeepsTheSignedCopy() {
        LocalSecurityContextSource source = source("strict", signing.signer());
        TxnTokenServiceClient tokenService = mock(TxnTokenServiceClient.class);
        TxnTokenSession session = TxnTokenSession.acquiring(new TxnTokenRequest("subject-access-token", "t1", null, "https", null),
                tokenService);

        SecurityContextResult first = source.load("u1", "t1", session);
        SecurityContextResult second = source.load("u1", "t1", session);

        assertThat(first.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(second.getUser()).usingRecursiveComparison().isEqualTo(alice());
        verify(resolver, times(1)).resolve("u1", "t1");
        SecurityUserCache.SignedContextResult cached = cache.getSigned("u1", "t1", SecurityUserCache.route(null), () -> {
            throw new AssertionError("签名的副本应当已在缓存里");
        });
        assertThat(signing.codec().verify(cached.signed().getJws(), "u1", "t1")).as("缓存里是 user 签的业务上下文").isPresent();
        assertThat(session.acquired()).as("user 自己的请求不申请事务令牌").isFalse();
        verifyNoInteractions(tokenService);
    }

    @Test
    void aResultOtherThanOkIsReturnedWithoutSigning() {
        when(resolver.resolve("u2", "t1")).thenReturn(SecurityContextResult.of(SecurityContextResult.Status.DISABLED));
        LocalSecurityContextSource source = source("strict", null);

        SecurityContextResult result = source.load("u2", "t1", TxnTokenSession.unavailable());

        assertThat(result.getStatus()).as("没有签名器也能回状态：不是 OK 的不签").isEqualTo(SecurityContextResult.Status.DISABLED);
    }

    @Test
    void requestsRejectedByCanaryRulesAreComputedAfreshInEveryMode() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE, Boolean.TRUE);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        for (String mode : List.of("off", "permissive", "strict")) {
            cache = newCache();
            clearInvocations(resolver);
            LocalSecurityContextSource source = source(mode, null);

            assertThat(source.load("u1", "t1", TxnTokenSession.unavailable()).getStatus()).as(mode).isEqualTo(SecurityContextResult.Status.OK);
            assertThat(source.load("u1", "t1", TxnTokenSession.unavailable()).getStatus()).as(mode).isEqualTo(SecurityContextResult.Status.OK);

            verify(resolver, times(2)).resolve("u1", "t1");
        }
        assertThat(registry.find(METRIC).counters()).as("不签名，也就没有签名失败")
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
    }

    @Test
    void aSigningFailureInStrictMeansTheContextIsUnavailable() {
        LocalSecurityContextSource source = source("strict", signing.signer());
        signing.transit().failNextSign();

        assertThatThrownBy(() -> source.load("u1", "t1", TxnTokenSession.unavailable()))
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
        assertThat(registry.find(METRIC).counters()).allSatisfy(counter -> assertThat(counter.count()).isZero());
    }

    @Test
    void permissiveFallsBackToTheLocalComputationAndCountsWouldReject() {
        LocalSecurityContextSource source = source("permissive", signing.signer());
        signing.transit().failNextSign();

        SecurityContextResult result = source.load("u1", "t1", TxnTokenSession.unavailable());

        assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(result.getUser()).usingRecursiveComparison().isEqualTo(alice());
        Counter wouldReject = registry.find(METRIC).tags("link", "http", "side", "resource-server", "result", "would_reject",
                "reason", "context_unavailable").counter();
        assertThat(wouldReject).isNotNull();
        assertThat(wouldReject.count()).isEqualTo(1);
    }

    @Test
    void aFallbackInsideAProviderCallIsCountedOnTheRpcSide() {
        LocalSecurityContextSource source = source("permissive", signing.signer());
        signing.transit().failNextSign();
        RpcContext.getServiceContext().setUrl(URL.valueOf("dubbo://localhost:20880/" + UserRpcService.class.getName()));
        VerifiedTxnToken token = new VerifiedTxnToken("txn-1", "u1", "t1", "kc-1", Set.of(TxnTokens.SCOPE_RPC),
                SpiffeId.forService(TRUST_DOMAIN, "message"), NOW.plusSeconds(300), "compact-token");

        SecurityContextResult result;
        try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(SpiffeId.forService(TRUST_DOMAIN, "message"))) {
            result = source.load("u1", "t1", TxnTokenSession.of(token));
        }

        assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        Counter wouldReject = registry.find(METRIC).tags("link", "rpc", "side", "provider", "service", UserRpcService.class.getName(),
                "result", "would_reject", "reason", "context_unavailable").counter();
        assertThat(wouldReject).isNotNull();
        assertThat(wouldReject.count()).isEqualTo(1);
    }

    @Test
    void aComputationFailureIsUnavailableInOff() {
        when(resolver.resolve("u1", "t1")).thenThrow(new IllegalStateException("数据库不可用"));
        LocalSecurityContextSource source = source("off", null);

        assertThatThrownBy(() -> source.load("u1", "t1", TxnTokenSession.unavailable()))
                .as("同 utils 的 resolve 来源：算不出来按暂不可用（503），不是 500")
                .isInstanceOf(FleetSecurityContextUnavailableException.class);
    }

    @Test
    void isTheServicesContextSourceUnderTheSharedBeanName() {
        new ApplicationContextRunner()
                .withUserConfiguration(LocalSecurityContextSource.class)
                .withBean(UserContextModes.class, () -> UserContextTestModes.of("off"))
                .withBean(SecurityUserCache.class, () -> cache)
                .withBean(AuthSecurityContextResolver.class, () -> resolver)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SecurityContextSource.class);
                    assertThat(context.getBean(FleetResourceServerAutoConfiguration.SECURITY_CONTEXT_SOURCE))
                            .as("资源服务器的转换器与 Dubbo 提供方过滤器都按这个名字取来源；服务身份关闭时没有签名器也能启动")
                            .isInstanceOf(LocalSecurityContextSource.class);
                });
    }

    private LocalSecurityContextSource source(String mode, SecurityContextSigner signer) {
        return new LocalSecurityContextSource(UserContextTestModes.of(mode), cache, resolver,
                ContextSigningFixture.provider(SecurityContextSigner.class, signer));
    }

    private SecurityUserCache newCache() {
        return new SecurityUserCache(null, Duration.ofMinutes(5), signing.codec());
    }

    private static SecurityUser alice() {
        return SecurityUser.builder().userId("u1").username("alice").tenantId("t1").deptId("d1").dataScope("ALL")
                .dataScopeDeptIds(List.of()).authorities(List.of("user:auth:manage", "ROLE_manager")).enabled(true)
                .tenantIds(List.of("t1")).idpSubject("kc-1").build();
    }
}
