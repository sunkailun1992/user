package com.kellen.auth.tts;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.config.web.CanaryGrantBindingFilter;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.oauth2.FleetResourceServerAutoConfiguration;
import com.kellen.security.oauth2.FleetSecurityContextUnavailableException;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SecurityContextSource;
import com.kellen.security.oauth2.SecurityUserCache;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.rpc.RpcCallerContext;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.UserContextDecisions;
import com.kellen.security.txn.UserContextModes;
import com.kellen.traffic.CanaryContext;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.RpcContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Objects;
import java.util.Optional;

/**
 * user 自己的业务上下文来源（服务身份第三期）：资源服务器的转换器与 Dubbo 提供方过滤器都按 bean 名
 * {@value FleetResourceServerAutoConfiguration#SECURITY_CONTEXT_SOURCE} 取它，代替 utils 缺省的来源。业务上下文就在本服务算
 * （{@link AuthSecurityContextResolver}），不经 Dubbo，也不向令牌服务申请事务令牌（不碰会话的 {@code token()}）。
 *
 * <ul>
 *   <li>用户上下文模式 {@code off}：照旧走不签名的缓存与本地计算。</li>
 *   <li>其余模式：走签名的缓存，加载器在本地计算，结果为 {@code OK} 时签名（{@link SecurityContextSigner}）；与别的服务共用同一套签名副本。</li>
 *   <li>灰度核验没通过的请求（{@link CanaryGrantBindingFilter#GRANT_REJECTED_ATTRIBUTE}）在任何模式下都直接计算、不进缓存：user 的灰度实例
 *       自己就是提供方，这样算出的结果不能记进稳定那一路。</li>
 *   <li>计算失败（如数据库不可用）按暂不可用（503），同 utils 的 resolve 来源。</li>
 *   <li>签不出来等技术故障：strict 下按暂不可用；permissive 下记 {@code would_reject}（原因 {@value #CONTEXT_UNAVAILABLE}）后退回
 *       不签名的缓存与本地计算，同 utils 凭事务令牌取的来源。</li>
 * </ul>
 *
 * <p>标 {@link Primary}，并用 utils 缺省来源的 bean 名：缺省来源只在没有别的 {@link SecurityContextSource} 时才建。签名器只在服务身份开启时有，
 * 所以按需取；用户上下文模式不是 {@code off} 时服务身份必然开启（utils 的启动校验）。</p>
 *
 * @author 孙凯伦
 */
@Primary
@Component(FleetResourceServerAutoConfiguration.SECURITY_CONTEXT_SOURCE)
public class LocalSecurityContextSource implements SecurityContextSource {

    /** 技术故障在判定计数里的原因（同 utils 凭事务令牌取的来源）。 */
    static final String CONTEXT_UNAVAILABLE = "context_unavailable";

    private static final String NONE = "-";

    private final UserContextModes modes;

    private final SecurityUserCache cache;

    private final AuthSecurityContextResolver resolver;

    private final ObjectProvider<SecurityContextSigner> signer;

    /**
     * 构造本地的业务上下文来源。
     *
     * @param modes    用户上下文模式
     * @param cache    业务上下文缓存
     * @param resolver 业务上下文的计算
     * @param signer   签名器（服务身份开启时才有）
     */
    public LocalSecurityContextSource(UserContextModes modes, SecurityUserCache cache, AuthSecurityContextResolver resolver,
                                      ObjectProvider<SecurityContextSigner> signer) {
        this.modes = Objects.requireNonNull(modes, "modes");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.signer = Objects.requireNonNull(signer, "signer");
    }

    @Override
    public SecurityContextResult load(String userId, String requestedTenantId, TxnTokenSession session) {
        Objects.requireNonNull(session, "session");
        if (rejectedByCanaryRules()) {
            return computeLocally(userId, requestedTenantId);
        }
        CanaryContext.Snapshot canary = CanaryContext.get();
        String route = SecurityUserCache.route(canary == null ? null : canary.grant().tag());
        SecurityMode mode = modes.current();
        if (mode == SecurityMode.OFF) {
            return unsigned(userId, requestedTenantId, route);
        }
        try {
            return cache.getSigned(userId, requestedTenantId, route, () -> signLocally(userId, requestedTenantId)).result();
        } catch (RuntimeException e) {
            if (mode == SecurityMode.STRICT) {
                if (e instanceof FleetSecurityContextUnavailableException unavailable) {
                    throw unavailable;
                }
                throw new FleetSecurityContextUnavailableException("本地签业务上下文失败（" + e.getClass().getSimpleName() + "）", e);
            }
            recordWouldReject(session, e);
            return unsigned(userId, requestedTenantId, route);
        }
    }

    private SecurityContextResult unsigned(String userId, String requestedTenantId, String route) {
        return cache.get(userId, requestedTenantId, route, () -> computeLocally(userId, requestedTenantId));
    }

    private SecurityContextResult computeLocally(String userId, String requestedTenantId) {
        try {
            return resolver.resolve(userId, requestedTenantId);
        } catch (RuntimeException e) {
            throw new FleetSecurityContextUnavailableException("加载用户安全上下文失败（" + e.getClass().getSimpleName() + "）", e);
        }
    }

    private SignedSecurityContext signLocally(String userId, String requestedTenantId) {
        SecurityContextResult result = computeLocally(userId, requestedTenantId);
        if (result.getStatus() != SecurityContextResult.Status.OK) {
            return SignedSecurityContext.of(result.getStatus());
        }
        return SignedSecurityContext.ok(signer.getObject().sign(result.getUser()));
    }

    /** 同 utils 的“按当前位置记判定”：在 Dubbo 提供方调用里记 rpc、provider 与接口名，否则记 http、resource-server。 */
    private static void recordWouldReject(TxnTokenSession session, RuntimeException failure) {
        String txn = session.txn().orElse(null);
        Optional<SpiffeId> caller = RpcCallerContext.current();
        if (caller.isPresent()) {
            UserContextDecisions.recordProvider(currentInterface(), "would_reject", CONTEXT_UNAVAILABLE, caller, txn, failure);
        } else {
            UserContextDecisions.recordResourceServer("would_reject", CONTEXT_UNAVAILABLE, txn, failure);
        }
    }

    private static String currentInterface() {
        URL url = RpcContext.getServiceContext().getUrl();
        String name = url == null ? null : url.getServiceInterface();
        return name == null || name.isBlank() ? NONE : name;
    }

    private static boolean rejectedByCanaryRules() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes != null && Boolean.TRUE.equals(
                attributes.getAttribute(CanaryGrantBindingFilter.GRANT_REJECTED_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST));
    }
}
