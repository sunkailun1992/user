package com.kellen.auth.tts;

import com.kellen.security.SecurityUser;
import com.kellen.security.txn.SignedContextCodec;

import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * 给业务上下文签名（{@code typ} 为 {@code fleet-ctx+jwt}，设计第三期第 3 节）：与事务令牌同一把 Transit 签名钥（ES256），签发时刻取到秒，
 * 寿命 {@link #LIFETIME}。签名的业务上下文接口 {@code current()} 与 user 自己的业务上下文来源共用。
 *
 * <p>签不出来（读不到 Transit 或签名失败）时抛运行时异常，由调用方按暂不可用处理；不回任何状态。</p>
 *
 * @author 孙凯伦
 */
public class SecurityContextSigner {

    /** 签名的业务上下文的寿命：5 分钟。 */
    public static final Duration LIFETIME = Duration.ofMinutes(5);

    private final TxnSigningKeys keys;

    private final TransitJwsSigner signer;

    private final SignedContextCodec codec;

    private final Clock clock;

    /**
     * 构造签名器。
     *
     * @param keys   签名钥（取当前版本的 {@code kid}）
     * @param signer 经 Transit 签名
     * @param codec  业务上下文的编码
     * @param clock  时钟
     */
    public SecurityContextSigner(TxnSigningKeys keys, TransitJwsSigner signer, SignedContextCodec codec, Clock clock) {
        this.keys = Objects.requireNonNull(keys, "keys");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 签一份业务上下文。
     *
     * @param user 业务上下文
     * @return 紧凑序列化的 JWS
     */
    public String sign(SecurityUser user) {
        return codec.encode(user, clock.instant().truncatedTo(ChronoUnit.SECONDS), LIFETIME, keys.active().kid(), signer);
    }
}
