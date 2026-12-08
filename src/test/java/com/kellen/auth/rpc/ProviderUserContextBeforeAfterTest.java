package com.kellen.auth.rpc;

import com.kellen.auth.entity.AuthResource;
import com.kellen.auth.entity.AuthRole;
import com.kellen.auth.service.AuthDataScopeResolver;
import com.kellen.auth.service.AuthGrantService;
import com.kellen.auth.service.AuthQueryScope;
import com.kellen.auth.service.AuthSecurityContextInvalidator;
import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.auth.service.AuthTenantAccess;
import com.kellen.auth.service.impl.AuthGrantServiceImpl;
import com.kellen.auth.service.results.AuthResourceServiceResults;
import com.kellen.auth.support.AuthH2TestConfiguration;
import com.kellen.auth.support.UserContextTestModes;
import com.kellen.datapermission.DataPermissionContextHolder;
import com.kellen.security.SecurityUser;
import com.kellen.security.TenantBoundary;
import com.kellen.security.UserContextHolder;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextGuard;
import com.kellen.security.txn.VerifiedTxnToken;
import com.kellen.utils.context.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 查询前后对比（设计测试 6）：第三期起提供方过滤器按事务令牌把调用方的用户上下文与令牌的租户绑到线程上（之前提供方线程上没有），
 * 数据权限照绑上的用户过滤 user 的查询；业务上下文的计算不受线程上的用户上下文影响。数据权限规则与线上 security-auth.yaml 相同，
 * 真实 Mapper、租户插件与数据权限插件跑在 H2（PostgreSQL 模式）上。
 *
 * @author 孙凯伦
 */
@SpringBootTest(classes = ProviderUserContextBeforeAfterTest.Config.class, properties = {
        "tenant.enabled=true", "tenant.ignore-without-tenant=false",
        "security.data-permission.enabled=true",
        "security.data-permission.table-rules.auth_user.user-column=id",
        "security.data-permission.table-rules.auth_user.dept-column=dept_id",
        "security.data-permission.table-rules.auth_dept.user-column=owner_user_id",
        "security.data-permission.table-rules.auth_dept.dept-column=id",
        "security.data-permission.table-rules.auth_role.user-column=owner_user_id",
        "security.data-permission.table-rules.auth_role.dept-column=dept_id"})
class ProviderUserContextBeforeAfterTest {

    @Autowired
    private UserRpcServiceImpl users;

    @Autowired
    private AuthSecurityContextResolver contexts;

    @Autowired
    private AuthGrantService grants;

    @Autowired
    private AuthDataScopeResolver dataScopes;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void fixture() {
        AuthH2TestConfiguration.recreateTables(dataSource);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO auth_tenant(id,name,tenant_id,state) VALUES ('t1','租户一','t1',1),('t2','租户二','t2',1)");
        jdbc.update("INSERT INTO auth_user(id,username,nickname,admin_type,dept_id,tenant_id,state,idp_subject) VALUES"
                + " ('u-caller','alice','Alice','TENANT_ADMIN','d1','t1',1,'kc-alice'),"
                + " ('u-colleague','carol','Carol','TENANT_ADMIN','d1','t1',1,'kc-carol'),"
                + " ('u-other','dave','Dave','TENANT_ADMIN','d2','t1',1,'kc-dave'),"
                + " ('u-platform','root','Root','PLATFORM_SUPER_ADMIN','d9','t1',1,'kc-root'),"
                + " ('u-t2','erin','Erin','TENANT_ADMIN','d5','t2',1,'kc-erin')");
        jdbc.update("INSERT INTO auth_role(id,code,name,data_scope,tenant_id,state) VALUES"
                + " ('r-dept','manager','经理','DEPT','t1',1),('r-all','auditor','审计','ALL','t1',1)");
        jdbc.update("INSERT INTO auth_user_role(id,user_id,role_id,tenant_id) VALUES"
                + " ('ur-1','u-caller','r-dept','t1'),('ur-2','u-platform','r-all','t1')");
        jdbc.update("INSERT INTO auth_resource(id,code,name,resource_category,tenant_id,state,sort) VALUES"
                + " ('res-1','user:auth:manage','管理','BACKEND','t1',1,1)");
        jdbc.update("INSERT INTO auth_role_resource(id,role_id,resource_id,tenant_id) VALUES ('rr-1','r-dept','res-1','t1')");
        clearThreadContext();
    }

    @AfterEach
    void clearThreadContext() {
        UserContextHolder.clear();
        TenantContextHolder.clear();
        DataPermissionContextHolder.clear();
    }

    @Test
    void getUserByIdFollowsTheCallersDataScopeOnceBound() {
        assertThat(users.getUserById("t1", "u-other")).as("之前：提供方线程上没有用户上下文，不按数据权限过滤").isNotNull();

        SecurityUser caller = contextOf("u-caller");
        assertThat(caller.getDataScope()).as("经理角色是本部门").isEqualTo("CUSTOM");
        assertThat(caller.getDataScopeDeptIds()).containsExactly("d1");
        assertThat(boundAsTheProviderFilterDoes(caller, () -> users.getUserById("t1", "u-other")))
                .as("之后：本部门的数据范围取不到别的部门的用户").isNull();
        assertThat(boundAsTheProviderFilterDoes(caller, () -> users.getUserById("t1", "u-colleague")))
                .as("同部门照常取到").isNotNull();

        SecurityUser platform = contextOf("u-platform");
        assertThat(platform.getAuthorities()).contains(TenantBoundary.PLATFORM_SUPER_ADMIN);
        assertThat(platform.getDataScope()).isEqualTo("ALL");
        assertThat(users.getUserById("t2", "u-t2")).isNotNull();
        assertThat(boundAsTheProviderFilterDoes(platform, () -> users.getUserById("t1", "u-other")))
                .as("平台超管前后都能").isNotNull();
        assertThat(boundAsTheProviderFilterDoes(platform, () -> users.getUserById("t2", "u-t2")))
                .as("平台超管可读别的租户").isNotNull();
    }

    @Test
    void contextComputationIsTheSameWithOrWithoutABoundUserContext() {
        SecurityContextResult before = contexts.resolve("u-caller", "t1");
        assertThat(before.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(before.getUser().getAuthorities()).contains("user:auth:manage", "ROLE_manager");

        SecurityContextResult after = boundAsTheProviderFilterDoes(restrictiveCaller(), () -> {
            SecurityContextResult computed = contexts.resolve("u-caller", "t1");
            assertThat(TenantContextHolder.getTenantId()).as("调用方的租户原样恢复").isEqualTo("t2");
            assertThat(DataPermissionContextHolder.isIgnore()).as("调用方的数据权限原样恢复").isFalse();
            return computed;
        });

        assertThat(after.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        assertThat(after.getUser()).as("权限码、角色、数据范围逐项相等").usingRecursiveComparison().isEqualTo(before.getUser());
    }

    @Test
    void findResourcesByUserIdKeepsTheOuterIgnore() {
        List<AuthRole> roles = boundAsTheProviderFilterDoes(restrictiveCaller(), () -> AuthQueryScope.inTenant("t1", () -> {
            grants.findResourcesByUserId("u-caller");
            assertThat(DataPermissionContextHolder.isIgnore()).as("外层的忽略标记还在").isTrue();
            return dataScopes.rolesOf("u-caller");
        }));

        assertThat(roles).as("rolesOf 不受绑上的用户的数据权限限制").extracting(AuthRole::getId).containsExactly("r-dept");
    }

    @Test
    void findResourcesByUserIdStillClearsItsOwnIgnore() {
        TenantContextHolder.setTenantId("t1");

        List<AuthResource> resources = grants.findResourcesByUserId("u-caller");

        assertThat(resources).extracting(AuthResource::getId).containsExactly("res-1");
        assertThat(DataPermissionContextHolder.isIgnore()).as("进入前没有忽略，出来时清掉自己设的标记").isFalse();
    }

    private SecurityUser contextOf(String userId) {
        SecurityContextResult result = contexts.resolve(userId, "t1");
        assertThat(result.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        return result.getUser();
    }

    /** 别的租户里、数据范围只有本人的用户：绑上它，凡是被数据权限过滤的查询都查不到本测试的数据。 */
    private static SecurityUser restrictiveCaller() {
        return SecurityUser.builder().userId("u-someone").username("eve").tenantId("t2").deptId("d5").dataScope("SELF")
                .dataScopeDeptIds(List.of()).authorities(List.of()).enabled(true).tenantIds(List.of("t2")).idpSubject("kc-eve").build();
    }

    /** 照提供方过滤器的做法：绑事务令牌、令牌的用户上下文与租户，调用完恢复原样。 */
    private static <T> T boundAsTheProviderFilterDoes(SecurityUser user, Supplier<T> call) {
        VerifiedTxnToken token = new VerifiedTxnToken("txn-" + user.getUserId(), user.getUserId(), user.getTenantId(), user.getIdpSubject(),
                Set.of(TxnTokens.SCOPE_RPC), SpiffeId.forService("github-dev", "message"), Instant.parse("2026-12-08T01:05:00Z"),
                "compact-token");
        SecurityUser previousUser = UserContextHolder.get();
        String previousTenant = TenantContextHolder.getTenantId();
        try (TxnTokenContext.Scope ignored = TxnTokenContext.bind(token)) {
            UserContextHolder.set(user);
            TenantContextHolder.setTenantId(user.getTenantId());
            return call.get();
        } finally {
            UserContextHolder.set(previousUser);
            TenantContextHolder.setTenantId(previousTenant);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import({AuthH2TestConfiguration.class, UserRpcServiceImpl.class, AuthSecurityContextResolver.class, AuthTenantAccess.class,
            AuthDataScopeResolver.class, AuthGrantServiceImpl.class, AuthSecurityContextInvalidator.class})
    static class Config {

        @Bean
        AuthResourceServiceResults authResourceServiceResults() {
            return mock(AuthResourceServiceResults.class);
        }

        @Bean
        UserContextGuard userContextGuard() {
            return new UserContextGuard(UserContextTestModes.of("strict"));
        }
    }
}
