package com.kellen.auth.rpc;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.auth.tts.SecurityContextSigner;
import com.kellen.security.SecurityUser;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.oauth2.UserContextRpcService;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.VerifiedTxnToken;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.config.annotation.Method;
import org.apache.dubbo.rpc.RpcException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;

import java.util.Objects;

/**
 * 签名的业务上下文接口（服务身份第三期）：各服务的资源服务器与 Dubbo 提供方凭事务令牌调 {@code current()}，取令牌里那个用户在令牌的
 * 租户下的业务上下文。计算与旧接口 {@code resolve} 同一份（{@link AuthSecurityContextResolver}）。
 *
 * <p>只有结果为 {@code OK}、且登记的 Keycloak 用户 ID 等于令牌的 {@code idp_sub} 时才签名（{@link SecurityContextSigner}，寿命 5 分钟）；
 * 令牌没带 {@code idp_sub} 或对不上时回 {@code SUBJECT_MISMATCH}，其余状态原样回，都不签。线程上没有事务令牌（utils 的提供方过滤器
 * 只在令牌验过时绑定）就拒绝，同那个过滤器回 {@code FORBIDDEN}。签不出来时抛异常，由调用方按暂不可用处理。</p>
 *
 * <p>标 {@link Primary}：本服务里同时有 utils 自动生成的 Dubbo 引用（{@code @DubboService} 由 Dubbo 扫描注册，自动配置的条件看不到它），
 * 按类型取用时优先用本地实现。签名器只在服务身份开启时有，所以按需取。</p>
 *
 * <p>{@code current} 声明为幂等（{@code idempotent}）：它只读，签名不改任何状态。utils 2.1.1 起的 Dubbo 调用端统一重试据此在请求发出后的
 * 连接类失败时重试它。</p>
 *
 * @author 孙凯伦
 */
@Primary
@DubboService(methods = @Method(name = "current", parameters = {"idempotent", "true"}))
public class UserContextRpcServiceImpl implements UserContextRpcService {

    private final AuthSecurityContextResolver resolver;

    private final ObjectProvider<SecurityContextSigner> signer;

    /**
     * 构造签名的业务上下文提供方。
     *
     * @param resolver 业务上下文的计算
     * @param signer   签名器（服务身份开启时才有）
     */
    public UserContextRpcServiceImpl(AuthSecurityContextResolver resolver, ObjectProvider<SecurityContextSigner> signer) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.signer = Objects.requireNonNull(signer, "signer");
    }

    @Override
    public SignedSecurityContext current() {
        VerifiedTxnToken token = TxnTokenContext.current().orElseThrow(() ->
                new RpcException(RpcException.FORBIDDEN_EXCEPTION, "User context rejected: no transaction token"));
        SecurityContextResult result = resolver.resolve(token.userId(), token.tenantId());
        if (result.getStatus() != SecurityContextResult.Status.OK) {
            return SignedSecurityContext.of(result.getStatus());
        }
        SecurityUser user = result.getUser();
        if (token.idpSubject() == null || !token.idpSubject().equals(user.getIdpSubject())) {
            return SignedSecurityContext.of(SecurityContextResult.Status.SUBJECT_MISMATCH);
        }
        return SignedSecurityContext.ok(signer.getObject().sign(user));
    }
}
