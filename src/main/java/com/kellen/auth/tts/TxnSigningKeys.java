package com.kellen.auth.tts;

import com.kellen.security.identity.openbao.TransitKey;
import com.kellen.security.identity.openbao.TransitKeyVersion;
import com.kellen.security.identity.openbao.TransitOperations;
import com.kellen.security.identity.openbao.TransitUnavailableException;
import com.kellen.security.txn.TxnTokens;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 事务令牌签名钥的轮换阶段（OIDC Core 第 10.1.1 节）。签名钥在 OpenBao Transit 里，版本由 OpenBao 按周期自动加一；本类读各版本的
 * 公钥与创建时间，按创建时间 {@code c(v)} 算出此刻用哪个版本签名、公钥集合里发布哪些版本：
 * <pre>
 * active    = max{ v : c(v) + publishLead ≤ now }；没有这样的版本就取最小的版本（刚建钥时）
 * published = { v : v ≥ active } ∪ { v &lt; active : now &lt; c(v 的下一个版本) + publishLead + tokenLifetime + 60 秒 }
 * </pre>
 * 新版本一建好就发布，过 {@code publishLead} 才用它签名，各服务缓存的公钥集合先换上新版本；被替换的版本签的最后一张令牌到期后
 * （再加验证方允许的 60 秒时钟偏差）才移出公钥集合。各实例只按 OpenBao 记的创建时间算，不需要彼此协调：读钥结果缓存 60 秒，
 * 远短于 {@code publishLead}，新版本启用前每个实例都已读到它，任何时刻各实例算出的启用版本相同。
 *
 * @author 孙凯伦
 */
public class TxnSigningKeys {

    /**
     * 仪表：此刻用来签名的版本。
     */
    static final String ACTIVE_VERSION_GAUGE = "fleet.tts.signing.key.active.version";

    /**
     * 读钥结果的缓存时长。
     */
    static final Duration READ_INTERVAL = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(TxnSigningKeys.class);

    private final TransitOperations transit;

    private final String keyName;

    private final Duration publishLead;

    /**
     * 被替换的版本在启用新版本之后还要留的时长：一个令牌寿命加验证方允许的时钟偏差。
     */
    private final Duration retention;

    private final Clock clock;

    private final AtomicInteger activeVersion = new AtomicInteger();

    /** 上一次读到的钥；由 {@code this} 保护。 */
    private TransitKey key;

    /** 上一次读钥的时刻；由 {@code this} 保护。 */
    private Instant readAt;

    /**
     * 仪表注册到 {@link Metrics#globalRegistry}（同 OpenBao 客户端）。
     *
     * @param transit    Transit 客户端
     * @param properties 令牌服务配置：钥名、提前发布的时长、令牌寿命
     * @param clock      时钟
     */
    public TxnSigningKeys(TransitOperations transit, TtsProperties properties, Clock clock) {
        this(transit, properties, clock, Metrics.globalRegistry);
    }

    /**
     * @param transit    Transit 客户端
     * @param properties 令牌服务配置：钥名、提前发布的时长、令牌寿命
     * @param clock      时钟
     * @param registry   仪表注册到这里
     */
    public TxnSigningKeys(TransitOperations transit, TtsProperties properties, Clock clock, MeterRegistry registry) {
        this.transit = Objects.requireNonNull(transit, "transit");
        this.keyName = properties.getSigningKey().getName();
        this.publishLead = properties.getSigningKey().getPublishLead();
        this.retention = properties.getTokenLifetime().plus(TxnTokens.CLOCK_SKEW);
        this.clock = Objects.requireNonNull(clock, "clock");
        Gauge.builder(ACTIVE_VERSION_GAUGE, activeVersion, AtomicInteger::get)
                .description("事务令牌此刻用来签名的签名钥版本")
                .register(registry);
    }

    /**
     * @return 此刻用来签名的版本，及其在令牌头部的 {@code kid}
     * @throws TransitUnavailableException 读不到 Transit 的钥
     */
    public synchronized ActiveKey active() {
        Instant now = clock.instant();
        int version = activeVersion(versions(now), now);
        return new ActiveKey(TxnTokens.keyId(keyName, version), version);
    }

    /**
     * @return 此刻发布的公钥集合：每把钥写明 {@code kty}、{@code crv}、{@code x}、{@code y}、{@code kid}、{@code use}、{@code alg}
     * @throws TransitUnavailableException 读不到 Transit 的钥
     */
    public synchronized JWKSet published() {
        Instant now = clock.instant();
        SortedMap<Integer, TransitKeyVersion> versions = versions(now);
        int active = activeVersion(versions, now);
        List<JWK> keys = new ArrayList<>();
        for (TransitKeyVersion version : versions.values()) {
            if (version.version() >= active || now.isBefore(removedAt(versions, version.version()))) {
                keys.add(jwk(version));
            }
        }
        return new JWKSet(keys);
    }

    /** 读钥，结果缓存 {@link #READ_INTERVAL}；时钟回拨也重读。 */
    private SortedMap<Integer, TransitKeyVersion> versions(Instant now) {
        if (key == null || now.isBefore(readAt) || !now.isBefore(readAt.plus(READ_INTERVAL))) {
            TransitKey read = transit.readKey(keyName);
            if (read.versions().isEmpty()) {
                throw new TransitUnavailableException("OpenBao Transit 的钥 " + keyName + " 没有版本");
            }
            key = read;
            readAt = now;
        }
        return key.versions();
    }

    /** 创建时间加提前发布的时长不晚于此刻的最大版本；没有就取最小的版本。版本变了记一行 INFO。 */
    private int activeVersion(SortedMap<Integer, TransitKeyVersion> versions, Instant now) {
        int active = versions.firstKey();
        for (TransitKeyVersion version : versions.values()) {
            if (!version.createdAt().plus(publishLead).isAfter(now)) {
                active = version.version();
            }
        }
        if (activeVersion.getAndSet(active) != active) {
            log.info("事务令牌签名钥 {} 启用版本 {}", keyName, active);
        }
        return active;
    }

    /** 比启用版本旧的版本：它的下一个版本启用、再过一个令牌寿命加时钟偏差，移出公钥集合。 */
    private Instant removedAt(SortedMap<Integer, TransitKeyVersion> versions, int version) {
        TransitKeyVersion next = versions.get(versions.tailMap(version + 1).firstKey());
        return next.createdAt().plus(publishLead).plus(retention);
    }

    private JWK jwk(TransitKeyVersion version) {
        return new ECKey.Builder(Curve.P_256, version.publicKey())
                .keyID(TxnTokens.keyId(keyName, version.version()))
                .keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.ES256)
                .build();
    }

    /**
     * 此刻用来签名的版本。
     *
     * @param kid     令牌头部的 {@code kid}：{@code <钥名>.v<版本>}
     * @param version Transit 钥的版本
     */
    public record ActiveKey(String kid, int version) {
    }
}
