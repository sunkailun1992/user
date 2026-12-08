package com.kellen.auth.rpc;

import com.kellen.auth.entity.AuthUser;
import com.kellen.auth.entity.enums.AuthAdminTypeEnum;
import com.kellen.auth.entity.enums.AuthStateEnum;
import com.kellen.auth.mapper.AuthUserMapper;
import com.kellen.rpc.user.UserRpcDTO;
import com.kellen.rpc.user.UserRpcService;
import com.kellen.security.TenantBoundary;
import com.kellen.security.UserContextHolder;
import com.kellen.security.txn.UserContextGuard;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.commons.lang3.StringUtils;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.config.annotation.Method;

import java.util.Objects;

/**
 * 用户中心 Dubbo RPC 服务实现。
 *
 * <p>{@code getUserById} 声明为幂等（{@code idempotent}）：它只按主键读用户，不改任何状态。utils 2.1.1 起的 Dubbo 调用端
 * 统一重试据此在请求发出后的连接类失败时重试它。</p>
 *
 * <p>服务身份第三期起，提供方过滤器验过事务令牌后把调用方的用户上下文与令牌的租户绑到线程上：这时参数里的租户必须是令牌的租户
 * （平台超级管理员除外），由用户上下文守卫按模式处理（strict 拒绝，permissive 只记 {@code would_reject}）；查询照绑上的用户做数据权限过滤。
 * 线程上没有用户上下文（{@code off}，或 permissive 下没带令牌）时不核。</p>
 */
@DubboService(methods = @Method(name = "getUserById", parameters = {"idempotent", "true"}))
public class UserRpcServiceImpl implements UserRpcService {

    /** 参数里的租户不是令牌的租户时的判定原因。 */
    static final String TENANT_MISMATCH = "tenant_mismatch";

    /**
     * 用户 Mapper。
     */
    private final AuthUserMapper authUserMapper;

    /**
     * 用户上下文守卫：核对参数里的租户。
     */
    private final UserContextGuard guard;

    /**
     * 构造用户 RPC 服务。
     *
     * @param authUserMapper 用户 Mapper
     * @param guard          用户上下文守卫
     */
    public UserRpcServiceImpl(AuthUserMapper authUserMapper, UserContextGuard guard) {
        this.authUserMapper = authUserMapper;
        this.guard = Objects.requireNonNull(guard, "guard");
    }

    /**
     * 按租户和用户 ID 查询用户详情。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @return 用户详情；不存在时返回 null
     * @throws com.kellen.security.txn.UserContextRejectedException strict 下租户不是令牌的租户（原因 {@value #TENANT_MISMATCH}）
     */
    @Override
    public UserRpcDTO getUserById(String tenantId, String userId) {
        if (StringUtils.isAnyBlank(tenantId, userId)) {
            return null;
        }
        if (UserContextHolder.get() != null) {
            guard.check(TENANT_MISMATCH, TenantBoundary.canAccess(tenantId));
        }
        try {
            TenantContextHolder.setTenantId(tenantId);
            AuthUser user = authUserMapper.selectById(userId);
            return toRpcDTO(user);
        } finally {
            TenantContextHolder.clear();
        }
    }

    /**
     * 转换为 RPC DTO，避免把密码等内部实体字段暴露给调用方。
     *
     * @param user 用户实体
     * @return RPC DTO
     */
    private UserRpcDTO toRpcDTO(AuthUser user) {
        if (user == null) {
            return null;
        }
        UserRpcDTO dto = new UserRpcDTO();
        dto.setId(user.getId());
        dto.setTenantId(user.getTenantId());
        dto.setUsername(user.getUsername());
        dto.setNickname(user.getNickname());
        dto.setDeptId(user.getDeptId());
        dto.setVersion(user.getVersion());
        if (user.getAdminType() != null) {
            dto.setAdminType(user.getAdminType().getValue());
            dto.setAdminTypeDesc(AuthAdminTypeEnum.getDesc(user.getAdminType().getValue()));
        }
        if (user.getState() != null) {
            dto.setState(user.getState().getValue());
            dto.setStateDesc(AuthStateEnum.getDesc(user.getState().getValue()));
        }
        return dto;
    }
}
