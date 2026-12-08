package com.kellen.auth.support;

import com.kellen.auth.tts.SecurityContextSigner;
import com.kellen.auth.tts.TransitJwsSigner;
import com.kellen.auth.tts.TtsProperties;
import com.kellen.auth.tts.TxnSigningKeys;
import com.kellen.security.identity.MutableClock;
import com.kellen.security.identity.openbao.FakeTransit;
import com.kellen.security.txn.SignedContextCodec;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.Instant;

/**
 * 签业务上下文的测试装置：内存里的 Transit（{@link FakeTransit}）、签名钥、签名器与核对器，时钟停在 {@link #NOW}。核对器的公钥取自
 * 签名钥的公开集合，与线上 user 本地验签同一来源。
 *
 * @author 孙凯伦
 */
public final class ContextSigningFixture {

    /** 信任域。 */
    public static final String TRUST_DOMAIN = "github-dev";

    /** 测试时刻。 */
    public static final Instant NOW = Instant.parse("2026-12-08T01:00:00Z");

    private final MutableClock clock = new MutableClock(NOW);

    private final FakeTransit transit = new FakeTransit(clock);

    private final TxnSigningKeys keys;

    private final SignedContextCodec codec;

    private final SecurityContextSigner signer;

    /** 建一套新的钥与签名器。 */
    public ContextSigningFixture() {
        TtsProperties properties = new TtsProperties();
        keys = new TxnSigningKeys(transit, properties, clock, new SimpleMeterRegistry());
        codec = new SignedContextCodec((selector, context) -> selector.select(keys.published()), TRUST_DOMAIN, clock);
        signer = new SecurityContextSigner(keys, new TransitJwsSigner(transit, properties.getSigningKey().getName()), codec, clock);
    }

    /**
     * 把一个对象包成 Spring 的 {@link ObjectProvider}。
     *
     * @param type 类型
     * @param bean 对象；为空表示没有
     * @param <T>  类型
     * @return 提供者
     */
    public static <T> ObjectProvider<T> provider(Class<T> type, T bean) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        if (bean != null) {
            factory.registerSingleton(type.getSimpleName(), bean);
        }
        return factory.getBeanProvider(type);
    }

    /** @return 时钟 */
    public MutableClock clock() {
        return clock;
    }

    /** @return 内存里的 Transit */
    public FakeTransit transit() {
        return transit;
    }

    /** @return 签名钥 */
    public TxnSigningKeys keys() {
        return keys;
    }

    /** @return 核对器 */
    public SignedContextCodec codec() {
        return codec;
    }

    /** @return 签名器 */
    public SecurityContextSigner signer() {
        return signer;
    }
}
