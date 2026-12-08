package com.kellen.auth.rpc;

import com.kellen.auth.entity.AuthUser;
import com.kellen.auth.mapper.AuthUserMapper;
import com.kellen.auth.support.UserContextTestModes;
import com.kellen.rpc.user.UserRpcDTO;
import com.kellen.rpc.user.UserRpcService;
import com.kellen.security.SecurityUser;
import com.kellen.security.TenantBoundary;
import com.kellen.security.UserContextHolder;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.txn.UserContextGuard;
import com.kellen.security.txn.UserContextRejectedException;
import com.kellen.utils.context.TenantContextHolder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code getUserById(tenantId, userId)} 的租户规则（设计测试 7）：提供方过滤器按事务令牌绑了用户上下文时，参数里的租户必须是令牌的
 * 租户，平台超级管理员除外；strict 拒绝，permissive 只记 {@code would_reject} 照常返回；没有用户上下文时不核。
 *
 * @author 孙凯伦
 */
class GetUserByIdTenantRuleTest {

    private static final String METRIC = "fleet.user.context.decisions";

    private final AuthUserMapper mapper = mock(AuthUserMapper.class);

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(registry);
        AuthUser stored = new AuthUser();
        stored.setId("u2");
        stored.setTenantId("t2");
        stored.setUsername("bob");
        when(mapper.selectById("u2")).thenReturn(stored);
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
        UserContextHolder.clear();
        TenantContextHolder.clear();
        RpcContext.removeServiceContext();
    }

    @Test
    void anotherTenantIsRejectedInStrict() {
        UserRpcServiceImpl service = service("strict");
        UserContextHolder.set(caller("t1"));
        RpcContext.getServiceContext().setUrl(URL.valueOf("dubbo://localhost:20880/" + UserRpcService.class.getName()));

        try (RpcCallerContext.Scope ignored = RpcCallerContext.enter(SpiffeId.forService("github-dev", "message"))) {
            assertThatThrownBy(() -> service.getUserById("t2", "u2"))
                    .isInstanceOfSatisfying(UserContextRejectedException.class, e -> assertThat(e.reason()).isEqualTo("tenant_mismatch"));
        }

        verify(mapper, never()).selectById(any());
        Counter rejected = registry.find(METRIC).tags("link", "rpc", "side", "provider", "service", UserRpcService.class.getName(),
                "result", "rejected", "reason", "tenant_mismatch").counter();
        assertThat(rejected).as("记在提供方一侧、带接口名").isNotNull();
        assertThat(rejected.count()).isEqualTo(1);
    }

    @Test
    void anotherTenantIsOnlyRecordedInPermissive() {
        UserRpcServiceImpl service = service("permissive");
        UserContextHolder.set(caller("t1"));

        UserRpcDTO user = service.getUserById("t2", "u2");

        assertThat(user).isNotNull();
        assertThat(user.getId()).isEqualTo("u2");
        assertThat(count("would_reject")).isEqualTo(1);
        assertThat(count("rejected")).isZero();
    }

    @Test
    void platformSuperAdminMayReadAnyTenant() {
        UserRpcServiceImpl service = service("strict");
        UserContextHolder.set(caller("t1", TenantBoundary.PLATFORM_SUPER_ADMIN));

        UserRpcDTO user = service.getUserById("t2", "u2");

        assertThat(user).isNotNull();
        assertThat(count("would_reject")).isZero();
        assertThat(count("rejected")).isZero();
    }

    @Test
    void sameTenantIsAllowed() {
        UserRpcServiceImpl service = service("strict");
        UserContextHolder.set(caller("t2"));

        UserRpcDTO user = service.getUserById("t2", "u2");

        assertThat(user).isNotNull();
        assertThat(count("would_reject")).isZero();
        assertThat(count("rejected")).isZero();
    }

    @Test
    void withoutAUserContextNothingIsChecked() {
        UserRpcServiceImpl service = service("strict");

        UserRpcDTO user = service.getUserById("t2", "u2");

        assertThat(user).as("off，或 permissive 下没带令牌：提供方没有用户上下文").isNotNull();
        assertThat(count("would_reject")).isZero();
        assertThat(count("rejected")).isZero();
    }

    @Test
    void blankArgumentsStillReadNothing() {
        UserRpcServiceImpl service = service("strict");
        UserContextHolder.set(caller("t1"));

        assertThat(service.getUserById(" ", "u2")).isNull();
        assertThat(service.getUserById("t1", null)).isNull();

        verify(mapper, never()).selectById(any());
        assertThat(count("rejected")).as("空参数什么都读不到，不必记判定").isZero();
    }

    private UserRpcServiceImpl service(String userContextMode) {
        return new UserRpcServiceImpl(mapper, new UserContextGuard(UserContextTestModes.of(userContextMode)));
    }

    private double count(String result) {
        return registry.find(METRIC).tags("result", result, "reason", "tenant_mismatch").counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    private static SecurityUser caller(String tenantId, String... authorities) {
        return SecurityUser.builder().userId("u1").username("alice").tenantId(tenantId).deptId("d1").dataScope("ALL")
                .authorities(List.of(authorities)).enabled(true).tenantIds(List.of(tenantId)).idpSubject("kc-1").build();
    }
}
