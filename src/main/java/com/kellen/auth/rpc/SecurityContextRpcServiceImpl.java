package com.kellen.auth.rpc;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextRpcService;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.config.annotation.Method;
import org.springframework.context.annotation.Primary;

import java.util.Objects;

/**
 * 按请求加载认证横切的业务上下文的旧接口 {@code resolve}（各服务的资源服务器经 Dubbo 调用）。服务身份第三期起它只给用户上下文模式
 * {@code off} 用；计算在 {@link AuthSecurityContextResolver}，与令牌端点、签名的业务上下文接口、本地来源共用。
 *
 * <p>标 {@link Primary}：本服务里同时有 utils 自动生成的 Dubbo 引用（{@code @DubboService} 由 Dubbo 扫描注册，自动配置的条件看不到它），
 * 按类型取用时优先用本地实现。</p>
 *
 * <p>{@code resolve} 声明为幂等（{@code idempotent}）：它只读用户、租户、角色与数据范围，不改任何状态。utils 2.1.1 起的
 * Dubbo 调用端统一重试据此在请求发出后的连接类失败时重试它。</p>
 *
 * @author 孙凯伦
 */
@Primary
@DubboService(methods = @Method(name = "resolve", parameters = {"idempotent", "true"}))
public class SecurityContextRpcServiceImpl implements SecurityContextRpcService {

    private final AuthSecurityContextResolver resolver;

    /**
     * 构造业务上下文提供方。
     *
     * @param resolver 业务上下文的计算
     */
    public SecurityContextRpcServiceImpl(AuthSecurityContextResolver resolver) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    @Override
    public SecurityContextResult resolve(String userId, String requestedTenantId) {
        return resolver.resolve(userId, requestedTenantId);
    }
}
