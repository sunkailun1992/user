package com.kellen.auth.service;

import com.kellen.auth.entity.AuthResource;
import com.kellen.auth.entity.AuthRole;
import com.kellen.auth.entity.AuthUser;
import com.kellen.auth.entity.enums.AuthAdminTypeEnum;
import com.kellen.auth.entity.enums.AuthStateEnum;
import com.kellen.auth.mapper.AuthUserMapper;
import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.SecurityContextResult;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 计算认证横切的业务上下文：用户在所请求租户下的活动租户、部门、数据权限、权限码与角色。旧接口 {@code resolve}、令牌端点、
 * 签名的业务上下文接口与本地来源共用这一份计算（服务身份第三期）。
 *
 * <p>活动租户：请求指定且在用户可访问的启用租户里时用它，否则用户的归属租户；部门取该租户关系里登记的部门；
 * 权限码、角色与数据权限按该租户下的角色计算；平台超级管理员可选择任一启用租户。权限集合是后端权限码、
 * {@code ROLE_<角色编码>} 与 {@code ROLE_<管理员分类>}。结果带上该用户关联的 Keycloak 用户 ID（{@code idpSubject}），
 * 资源服务器据此核对令牌的 {@code sub}（OIDC Core §5.7）；还没关联 Keycloak 用户的账号不该有令牌，按账号未开通返回。</p>
 *
 * <p>查询都在 {@link AuthQueryScope} 里执行（跨租户或指定租户、忽略数据权限），所以结果与调用线程上有没有用户上下文无关；
 * 调用方的租户与数据权限上下文原样恢复。</p>
 *
 * @author 孙凯伦
 */
@Component
public class AuthSecurityContextResolver {

    private static final Logger log = LoggerFactory.getLogger(AuthSecurityContextResolver.class);

    private final AuthUserMapper authUserMapper;

    private final AuthTenantAccess tenantAccess;

    private final AuthGrantService authGrantService;

    private final AuthDataScopeResolver dataScopeResolver;

    /**
     * 构造业务上下文的计算。
     *
     * @param authUserMapper    用户 Mapper
     * @param tenantAccess      租户访问判断
     * @param authGrantService  授权服务（资源与权限码）
     * @param dataScopeResolver 数据权限范围计算
     */
    public AuthSecurityContextResolver(AuthUserMapper authUserMapper, AuthTenantAccess tenantAccess, AuthGrantService authGrantService,
                                       AuthDataScopeResolver dataScopeResolver) {
        this.authUserMapper = authUserMapper;
        this.tenantAccess = tenantAccess;
        this.authGrantService = authGrantService;
        this.dataScopeResolver = dataScopeResolver;
    }

    /**
     * 计算用户在所请求租户下的业务上下文。
     *
     * @param userId            用户 ID
     * @param requestedTenantId 请求指定的租户；为空表示用户的归属租户
     * @return 加载结果；用户不存在或未开通、已停用、租户越权时为对应状态
     */
    public SecurityContextResult resolve(String userId, String requestedTenantId) {
        if (StringUtils.isBlank(userId)) {
            return SecurityContextResult.of(SecurityContextResult.Status.USER_NOT_FOUND);
        }
        AuthUser user = AuthQueryScope.crossTenant(() -> authUserMapper.selectById(userId));
        if (user == null) {
            return SecurityContextResult.of(SecurityContextResult.Status.USER_NOT_FOUND);
        }
        if (user.getState() != AuthStateEnum.启用) {
            return SecurityContextResult.of(SecurityContextResult.Status.DISABLED);
        }
        if (StringUtils.isBlank(user.getIdpSubject())) {
            // 令牌只能由 Keycloak 账号取得；没关联 Keycloak 用户却拿着带这个 user_id 的令牌，按账号未开通处理。
            return SecurityContextResult.of(SecurityContextResult.Status.USER_NOT_FOUND);
        }
        List<String> tenantIds = tenantAccess.accessibleTenantIds(user);
        String tenantId = StringUtils.isBlank(requestedTenantId) ? user.getTenantId() : requestedTenantId.trim();
        if (tenantId == null || !tenantIds.contains(tenantId)) {
            return SecurityContextResult.of(SecurityContextResult.Status.TENANT_DENIED);
        }
        String deptId = tenantAccess.deptIdIn(user, tenantId);
        AuthDataScopeResolver.DataScope dataScope = dataScopeResolver.resolve(tenantId, userId, deptId);
        List<String> authorities = AuthQueryScope.inTenant(tenantId, () -> authorities(user));
        return SecurityContextResult.ok(SecurityUser.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .tenantId(tenantId)
                .deptId(deptId)
                .dataScope(dataScope.dataScope())
                .dataScopeDeptIds(dataScope.deptIds())
                .authorities(authorities)
                .enabled(true)
                .tenantIds(tenantIds)
                .idpSubject(user.getIdpSubject())
                .build());
    }

    private List<String> authorities(AuthUser user) {
        List<AuthResource> resources = authGrantService.findResourcesByUserId(user.getId());
        List<String> authorities = new ArrayList<>(authGrantService.toPermissionCodes(resources));
        for (AuthRole role : dataScopeResolver.rolesOf(user.getId())) {
            if (AuthAdminTypeEnum.reservesRoleCode(role.getCode())) {
                // 写入时已拒绝保留名；库里残留的重名角色不给角色，否则持有者带上管理员分类的 ROLE_ 角色。
                log.warn("角色编码与管理员分类重名，已跳过：roleId={}", role.getId());
            } else if (StringUtils.isNotBlank(role.getCode())) {
                authorities.add("ROLE_" + role.getCode());
            }
        }
        authorities.add("ROLE_" + tenantAccess.adminType(user).getValue());
        return authorities.stream().distinct().toList();
    }
}
