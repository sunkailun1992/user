package com.kellen.auth.rpc;

import com.kellen.auth.service.AuthSecurityContextResolver;
import com.kellen.auth.support.ContextSigningFixture;
import com.kellen.auth.tts.SecurityContextSigner;
import com.kellen.security.SecurityUser;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.SignedSecurityContext;
import com.kellen.security.txn.SignedContextCodec;
import com.kellen.security.txn.TxnTokenContext;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.VerifiedTxnToken;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.SignedJWT;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.kellen.auth.support.ContextSigningFixture.NOW;
import static com.kellen.auth.support.ContextSigningFixture.TRUST_DOMAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 签名的业务上下文接口 {@code current()}：按入站事务令牌的用户与租户计算，结果为 {@code OK} 且登记的 Keycloak 用户等于令牌的
 * {@code idp_sub} 时签名（寿命 5 分钟），否则只给状态；没有事务令牌就拒绝。签名用真实的签名器（钥在内存里的 Transit），结果用
 * 消费方同一个核对器解出来比。
 *
 * @author 孙凯伦
 */
class UserContextRpcServiceImplTest {

    private final ContextSigningFixture signing = new ContextSigningFixture();

    private final AuthSecurityContextResolver resolver = mock(AuthSecurityContextResolver.class);

    private final UserContextRpcServiceImpl provider = new UserContextRpcServiceImpl(resolver,
            ContextSigningFixture.provider(SecurityContextSigner.class, signing.signer()));

    @Test
    void returnsTheSignedContextOfTheTokensUserAndTenant() throws Exception {
        SecurityUser alice = user("kc-1");
        when(resolver.resolve("u1", "t1")).thenReturn(SecurityContextResult.ok(alice));

        SignedSecurityContext signed = currentWith(token("kc-1"));

        assertThat(signed.getStatus()).isEqualTo(SecurityContextResult.Status.OK);
        Optional<SignedContextCodec.Verified> verified = signing.codec().verify(signed.getJws(), "u1", "t1");
        assertThat(verified).as("消费方用同一套公钥核得过").isPresent();
        assertThat(verified.get().user()).usingRecursiveComparison().isEqualTo(alice);
        assertThat(verified.get().usableUntil()).as("寿命 5 分钟，加时钟偏差")
                .isEqualTo(NOW.plus(Duration.ofMinutes(5)).plus(TxnTokens.CLOCK_SKEW));
        JWSHeader header = SignedJWT.parse(signed.getJws()).getHeader();
        assertThat(header.getType().getType()).isEqualTo(TxnTokens.CONTEXT_TYPE);
        assertThat(header.getKeyID()).as("用当前的签名钥").isEqualTo(signing.keys().active().kid());
        verify(resolver).resolve("u1", "t1");
    }

    @Test
    void aDisabledUserGetsDisabledWithoutASignature() {
        when(resolver.resolve("u1", "t1")).thenReturn(SecurityContextResult.of(SecurityContextResult.Status.DISABLED));
        UserContextRpcServiceImpl withoutSigner = new UserContextRpcServiceImpl(resolver,
                ContextSigningFixture.provider(SecurityContextSigner.class, null));

        SignedSecurityContext signed;
        try (TxnTokenContext.Scope ignored = TxnTokenContext.bind(token("kc-1"))) {
            signed = withoutSigner.current();
        }

        assertThat(signed.getStatus()).isEqualTo(SecurityContextResult.Status.DISABLED);
        assertThat(signed.getJws()).isNull();
    }

    @Test
    void idpSubjectDifferentFromTheTokenIsSubjectMismatch() {
        when(resolver.resolve("u1", "t1")).thenReturn(SecurityContextResult.ok(user("kc-1")));

        SignedSecurityContext signed = currentWith(token("kc-someone-else"));

        assertThat(signed.getStatus()).isEqualTo(SecurityContextResult.Status.SUBJECT_MISMATCH);
        assertThat(signed.getJws()).isNull();
    }

    @Test
    void aTokenWithoutAnIdpSubjectIsSubjectMismatch() {
        when(resolver.resolve("u1", "t1")).thenReturn(SecurityContextResult.ok(user("kc-1")));

        SignedSecurityContext signed = currentWith(token(null));

        assertThat(signed.getStatus()).as("令牌没带 idp_sub 时不签").isEqualTo(SecurityContextResult.Status.SUBJECT_MISMATCH);
        assertThat(signed.getJws()).isNull();
    }

    @Test
    void refusesWithoutAToken() {
        assertThatThrownBy(provider::current)
                .isInstanceOfSatisfying(RpcException.class, e -> assertThat(e.getCode()).isEqualTo(RpcException.FORBIDDEN_EXCEPTION));
        verifyNoInteractions(resolver);
    }

    @Test
    void aSigningFailureIsAnErrorNotAStatus() {
        when(resolver.resolve("u1", "t1")).thenReturn(SecurityContextResult.ok(user("kc-1")));
        signing.transit().failNextSign();

        assertThatThrownBy(() -> currentWith(token("kc-1")))
                .as("签不出来是故障，由消费方按暂不可用处理，不能回一个状态")
                .hasRootCauseInstanceOf(TransitUnavailableException.class);
    }

    private SignedSecurityContext currentWith(VerifiedTxnToken token) {
        try (TxnTokenContext.Scope ignored = TxnTokenContext.bind(token)) {
            return provider.current();
        }
    }

    private static VerifiedTxnToken token(String idpSubject) {
        return new VerifiedTxnToken("txn-1", "u1", "t1", idpSubject, Set.of(TxnTokens.SCOPE_CONTEXT),
                SpiffeId.forService(TRUST_DOMAIN, "ai"), NOW.plusSeconds(300), "compact-token");
    }

    private static SecurityUser user(String idpSubject) {
        return SecurityUser.builder().userId("u1").username("alice").tenantId("t1").deptId("d1").dataScope("CUSTOM")
                .dataScopeDeptIds(List.of("d1")).authorities(List.of("user:auth:manage", "ROLE_manager")).enabled(true)
                .tenantIds(List.of("t1", "t2")).idpSubject(idpSubject).build();
    }
}
