package com.atlas.application.provider.admission;

import com.atlas.order.dto.request.StockClaimRequest;
import com.atlas.order.exception.LocationClientException;
import com.atlas.order.exception.OrderException;
import com.atlas.order.service.LocationClient;
import com.atlas.order.service.StockAdmissionControl;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.masterreplica.MasterReplica;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * SKU별 "허용 가능 수량"을 Redis에 두고 Lua 한 번으로 확인·차감한다. 여러 SKU는 모두 통과해야 차감된다.
 *
 * <p>정본은 아니다. 수량은 location의 실제 판매 가능 수량으로 채우고 {@code stock-ttl}마다 다시 채운다.
 * 따라서 Redis가 비거나 틀려도 최악은 일시적인 오거절 또는 통과이며, 초과 예약은 location의 조건부 UPDATE가 막는다.
 * Redis 오류는 기본적으로 503/retry로 거절한다(fail-closed). fail-open을 명시하면 기존 PostgreSQL 경로로 통과한다.
 *
 * <p>단일 Redis 노드와 Sentinel upstream을 지원한다. 여러 key를 한 스크립트에서 다루므로 cluster에서는 hash tag 설계가 필요하다.
 */
@Component
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.admission-gate.enabled", havingValue = "true")
public class StockAdmissionGate implements StockAdmissionControl, DisposableBean {

    private static final Logger LOGGER = LoggerFactory.getLogger(StockAdmissionGate.class);
    private static final long UNSEEDED = -1;
    private static final int SEED_LOCK_STRIPES = 256;
    // decision 값: 0 거절, 1 승인(예약 전), 2 반환됨, 3 예약 확정. held 해시는 승인 때 잡은 SKU별 수량이다.
    private static final String ADMIT_SCRIPT = """
            local decided = redis.call('GET', KEYS[1])
            if decided then
              if decided == '0' then return 0 end
              return 1
            end
            for i = 2, #KEYS do
              local available = redis.call('GET', KEYS[i])
              if not available then return -1 end
              if tonumber(available) < tonumber(ARGV[i]) then
                redis.call('SET', KEYS[1], '0', 'PX', ARGV[1])
                return 0
              end
            end
            local held = KEYS[1] .. ':held'
            for i = 2, #KEYS do
              redis.call('DECRBY', KEYS[i], ARGV[i])
              redis.call('INCRBY', 'atlas:adm:pend:' .. KEYS[i], ARGV[i])
              -- pending은 stock TTL창 안에서만 미예약 수량을 반영한다. decision TTL(10분)을 쓰면
              -- 스톡 재시드(5초) 뒤에도 pending이 남아 다음 요청을 오거절한다.
              redis.call('PEXPIRE', 'atlas:adm:pend:' .. KEYS[i], ARGV[#ARGV])
              redis.call('HSET', held, KEYS[i], ARGV[i])
            end
            redis.call('PEXPIRE', held, ARGV[1])
            redis.call('SET', KEYS[1], '1', 'PX', ARGV[1])
            return 1
            """;
    private static final String CONFIRM_SCRIPT = """
            if redis.call('GET', KEYS[1]) ~= '1' then return 0 end
            local held = KEYS[1] .. ':held'
            local flat = redis.call('HGETALL', held)
            for i = 1, #flat, 2 do
              local pend = 'atlas:adm:pend:' .. flat[i]
              -- 0 이하가 되면 TTL 없는 0 키를 남기지 않고 삭제한다.
              if redis.call('DECRBY', pend, flat[i + 1]) <= 0 then redis.call('DEL', pend) end
            end
            redis.call('DEL', held)
            redis.call('SET', KEYS[1], '3', 'PX', ARGV[1])
            return 1
            """;
    private static final String RELEASE_SCRIPT = """
            if redis.call('GET', KEYS[1]) ~= '1' then return 0 end
            local held = KEYS[1] .. ':held'
            local flat = redis.call('HGETALL', held)
            for i = 1, #flat, 2 do
              if redis.call('EXISTS', flat[i]) == 1 then redis.call('INCRBY', flat[i], flat[i + 1]) end
              local pend = 'atlas:adm:pend:' .. flat[i]
              -- 0 이하가 되면 TTL 없는 0 키를 남기지 않고 삭제한다.
              if redis.call('DECRBY', pend, flat[i + 1]) <= 0 then redis.call('DEL', pend) end
            end
            redis.call('DEL', held)
            redis.call('SET', KEYS[1], '2', 'PX', ARGV[1])
            return 1
            """;

    private final LocationClient inventory;
    private final RedisClient client;
    private final RedisURI redisUri;
    private volatile StatefulRedisConnection<String, String> connection;
    private final long decisionTtlMillis;
    private final long stockTtlMillis;
    /**
     * 시드(location 조회 후 SET NX)를 SKU별로 직렬화하는 고정 개수의 lock. SKU마다 lock 객체를 맵에 쌓으면
     * 판매된 SKU 수만큼 줄지 않고 늘기 때문에, key의 hash로 고르는 stripe로 개수를 묶는다.
     */
    private final Object[] seedLocks = createSeedLocks();
    private final Counter admitted;
    private final Counter rejected;
    private final Counter failedOpen;
    /** fail_open의 사유별 분해. 총계({@code result=fail_open})는 그대로 두어 기존 집계가 깨지지 않는다. */
    private final Counter failedOpenBreakerOpen;
    private final Counter failedOpenUnseeded;
    private final Counter failedOpenTimeout;
    private final Counter failedOpenError;
    private final Counter failedOpenLocation;
    /** breaker 만료 직후 동시에 Redis로 몰리지 않도록, half-open probe를 하나만 허용한다. */
    private final Counter failedOpenHalfOpen;
    private final Counter settleSkipped;
    private final Counter failedClosed;
    private final boolean failOpenOnUnavailable;
    private final long breakerCooldownNanos;
    private volatile long breakerOpenUntilNanos;
    private volatile boolean breakerOpen;
    private final AtomicBoolean halfOpenProbe = new AtomicBoolean(false);

    @Autowired
    public StockAdmissionGate(LocationClient inventory, MeterRegistry meters,
            RedisClient client, RedisURI admissionGateRedisUri,
            @Value("${atlas.order-inventory-reservation.admission-gate.stock-ttl:PT5S}") Duration stockTtl,
            @Value("${atlas.order-inventory-reservation.admission-gate.decision-ttl:PT10M}") Duration decisionTtl,
            @Value("${atlas.order-inventory-reservation.admission-gate.breaker-cooldown:PT2S}") Duration breakerCooldown,
            @Value("${atlas.order-inventory-reservation.admission-gate.fail-open:false}") boolean failOpenOnUnavailable) {
        this(inventory, meters, client, stockTtl, decisionTtl, breakerCooldown, failOpenOnUnavailable,
                admissionGateRedisUri);
    }

    /** 테스트와 단일 노드 구성용. sentinel URI가 없으면 기존 standalone 연결을 쓴다. */
    public StockAdmissionGate(LocationClient inventory, MeterRegistry meters, RedisClient client,
            Duration stockTtl, Duration decisionTtl, Duration breakerCooldown, boolean failOpenOnUnavailable) {
        this(inventory, meters, client, stockTtl, decisionTtl, breakerCooldown, failOpenOnUnavailable, null);
    }

    private StockAdmissionGate(LocationClient inventory, MeterRegistry meters, RedisClient client, Duration stockTtl,
            Duration decisionTtl, Duration breakerCooldown, boolean failOpenOnUnavailable, RedisURI redisUri) {
        if (stockTtl.isZero() || stockTtl.isNegative() || decisionTtl.isZero() || decisionTtl.isNegative()) {
            throw new IllegalArgumentException("Admission gate TTLs must be positive");
        }
        this.inventory = inventory;
        this.stockTtlMillis = stockTtl.toMillis();
        this.decisionTtlMillis = decisionTtl.toMillis();
        this.breakerCooldownNanos = breakerCooldown.toNanos();
        this.client = Objects.requireNonNull(client, "client");
        this.redisUri = redisUri;
        this.admitted = Counter.builder("atlas.order.admission.gate").tag("result", "admitted").register(meters);
        this.rejected = Counter.builder("atlas.order.admission.gate").tag("result", "rejected").register(meters);
        this.failedOpen = Counter.builder("atlas.order.admission.gate").tag("result", "fail_open").register(meters);
        this.failedOpenBreakerOpen = failOpenReason(meters, "breaker_open");
        this.failedOpenUnseeded = failOpenReason(meters, "unseeded");
        this.failedOpenTimeout = failOpenReason(meters, "timeout");
        this.failedOpenError = failOpenReason(meters, "error");
        this.failedOpenLocation = failOpenReason(meters, "location_unavailable");
        this.failedOpenHalfOpen = failOpenReason(meters, "half_open");
        this.settleSkipped = Counter.builder("atlas.order.admission.gate.settle").tag("result", "skipped").register(meters);
        this.failedClosed = Counter.builder("atlas.order.admission.gate").tag("result", "fail_closed").register(meters);
        this.failOpenOnUnavailable = failOpenOnUnavailable;
    }

    @Override
    public boolean admit(String admissionKey, List<StockClaimRequest> claims) {
        boolean probe = false;
        if (breakerOpen) {
            if (System.nanoTime() - breakerOpenUntilNanos < 0) {
                // Redis가 방금 실패했다. 요청마다 timeout을 기다리지 않고 곧바로 정본 경로로 보낸다.
                return unavailable(failedOpenBreakerOpen);
            }
            // half-open: cooldown이 끝나면 probe 1건만 Redis로 보낸다. 나머지는 probe 결과를 기다리지 않고
            // 우회/거절한다(Azure Circuit Breaker pattern, "Half-Open: limited number of requests").
            if (!halfOpenProbe.compareAndSet(false, true)) {
                return unavailable(failedOpenHalfOpen);
            }
            probe = true;
        }
        try {
            Map<String, StockClaimRequest> merged = merge(claims);
            long first = evaluate(admissionKey, merged);
            if (first == UNSEEDED) {
                seedMissing(merged);
                first = evaluate(admissionKey, merged);
            }
            if (first == UNSEEDED) {
                if (probe) closeBreaker();
                return unavailable(failedOpenUnseeded);
            }
            if (probe) closeBreaker();
            if (first == 1) {
                admitted.increment();
                return true;
            }
            rejected.increment();
            return false;
        } catch (LocationClientException exception) {
            // location 조회 실패는 Redis 장애가 아니다. Redis breaker를 열어 무관한 SKU까지 막지 않는다.
            LOGGER.warn("Admission gate inventory lookup unavailable: {}", exception.providerCode());
            return unavailable(failedOpenLocation);
        } catch (OrderException exception) {
            throw exception;
        } catch (RedisException exception) {
            if (isSentinel() || !(exception instanceof RedisCommandTimeoutException)) {
                resetConnection();
            }
            breakerOpen = true;
            breakerOpenUntilNanos = System.nanoTime() + breakerCooldownNanos;
            LOGGER.warn("Admission gate Redis unavailable; rejecting for {} ms: {}",
                    breakerCooldownNanos / 1_000_000, exception.getClass().getSimpleName());
            return unavailable(
                    exception instanceof RedisCommandTimeoutException ? failedOpenTimeout : failedOpenError);
        } catch (RuntimeException exception) {
            // 잘못된 Redis 값·overflow 같은 데이터 오류다. Redis 연결 장애로 단정하지 않는다.
            LOGGER.warn("Admission gate evaluation failed: {}", exception.getClass().getSimpleName());
            return unavailable(failedOpenError);
        } finally {
            if (probe) halfOpenProbe.set(false);
        }
    }

    private void closeBreaker() {
        breakerOpen = false;
        breakerOpenUntilNanos = 0;
    }

    /** 실패한 연결을 버린다. standalone은 새 연결을, Sentinel은 새 primary를 찾는다. */
    private boolean isSentinel() {
        return redisUri != null && redisUri.getSentinelMasterId() != null;
    }

    private synchronized void resetConnection() {
        synchronized (this) {
            StatefulRedisConnection<String, String> current = connection;
            connection = null;
            if (current != null) {
                current.close();
            }
        }
    }

    @Override
    public void confirm(String admissionKey) {
        settle(CONFIRM_SCRIPT, admissionKey);
    }

    @Override
    public void release(String admissionKey) {
        settle(RELEASE_SCRIPT, admissionKey);
    }

    /** 정리는 최선 노력이다. Redis가 닫혀 있거나 실패하면 건너뛰고 stock TTL 재시드가 치유한다. */
    private void settle(String script, String admissionKey) {
        // breaker가 열려 있거나 half-open probe가 진행 중이면 Redis로 보내지 않는다. stock TTL 재시드가 정리를 치유한다.
        if (breakerOpen) {
            settleSkipped.increment();
            return;
        }
        try {
            commands().eval(script, ScriptOutputType.INTEGER, new String[] {"atlas:adm:decision:" + admissionKey},
                    Long.toString(decisionTtlMillis));
        } catch (RuntimeException exception) {
            if (exception instanceof RedisException
                    && (isSentinel() || !(exception instanceof RedisCommandTimeoutException))) {
                resetConnection();
            }
            breakerOpen = true;
            breakerOpenUntilNanos = System.nanoTime() + breakerCooldownNanos;
            LOGGER.warn("Admission gate settle failed: {}", exception.getClass().getSimpleName());
        }
    }

    private long evaluate(String admissionKey, Map<String, StockClaimRequest> merged) {
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>();
        keys.add("atlas:adm:decision:" + admissionKey);
        args.add(Long.toString(decisionTtlMillis));
        merged.forEach((key, claim) -> {
            keys.add(key);
            args.add(Integer.toString(claim.quantity()));
        });
        args.add(Long.toString(stockTtlMillis));
        RedisCommands<String, String> commands = commands();
        Long result = commands.eval(ADMIT_SCRIPT, ScriptOutputType.INTEGER,
                keys.toArray(String[]::new), args.toArray(String[]::new));
        return result == null ? UNSEEDED : result;
    }

    /** 비어 있는 SKU key만 location의 실제 판매 가능 수량으로 채운다. 이미 있으면 덮어쓰지 않는다. */
    private void seedMissing(Map<String, StockClaimRequest> merged) {
        RedisCommands<String, String> commands = commands();
        for (Map.Entry<String, StockClaimRequest> entry : merged.entrySet()) {
            Object lock = seedLocks[Math.floorMod(entry.getKey().hashCode(), seedLocks.length)];
            synchronized (lock) {
                if (commands.exists(entry.getKey()) > 0) {
                    continue;
                }
                StockClaimRequest claim = entry.getValue();
                long available = inventory.availableStock(
                        claim.fulfillmentLocationId(), claim.sellerId(), claim.skuId());
                // 승인됐지만 아직 location에 예약되지 않은 수량은 availableStock에 반영돼 있지 않다. 빼 줘야 과다 승인이 없다.
                String pending = commands.get("atlas:adm:pend:" + entry.getKey());
                long seeded = Math.max(0, available - (pending == null ? 0 : Long.parseLong(pending)));
                commands.set(entry.getKey(), Long.toString(seeded), SetArgs.Builder.nx().px(stockTtlMillis));
            }
        }
    }

    /** 첫 사용 때 연결한다. 부팅 시점의 Redis 장애가 애플리케이션 기동을 막지 않게 하기 위해서다. */
    private RedisCommands<String, String> commands() {
        StatefulRedisConnection<String, String> current = connection;
        if (current == null) {
            synchronized (this) {
                if (connection == null) {
                    if (redisUri != null && redisUri.getSentinelMasterId() != null) {
                        LOGGER.info("Admission gate Redis connection: sentinel master={} nodes={}",
                                redisUri.getSentinelMasterId(), redisUri.getSentinels());
                        connection = MasterReplica.connect(client, StringCodec.UTF8, redisUri);
                    } else {
                        LOGGER.info("Admission gate Redis connection: standalone");
                        connection = client.connect();
                    }
                }
                current = connection;
            }
        }
        return current.sync();
    }

    private static Map<String, StockClaimRequest> merge(List<StockClaimRequest> claims) {
        Map<String, StockClaimRequest> merged = new TreeMap<>();
        for (StockClaimRequest claim : claims) {
            String key = "atlas:adm:stock:" + claim.fulfillmentLocationId() + ":" + claim.sellerId()
                    + ":" + claim.skuId();
            merged.merge(key, claim, (left, right) -> new StockClaimRequest(left.fulfillmentLocationId(), left.sellerId(),
                    left.skuId(), Math.addExact(left.quantity(), right.quantity())));
        }
        return merged;
    }

    @Override
    public void destroy() {
        StatefulRedisConnection<String, String> current = connection;
        if (current != null) {
            current.close();
        }
    }

    private static Object[] createSeedLocks() {
        Object[] locks = new Object[SEED_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Counter failOpenReason(MeterRegistry meters, String reason) {
        return Counter.builder("atlas.order.admission.gate.fail_open").tag("reason", reason).register(meters);
    }

    /** fail-open이면 통과(true), fail-closed면 503으로 거절한다. 두 정책 모두 사유를 센다. */
    private boolean unavailable(Counter reason) {
        if (failOpenOnUnavailable) {
            failOpen(reason);
            return true;
        }
        failedClosed.increment();
        throw new OrderException(OrderException.Code.INVENTORY_UNAVAILABLE,
                "Inventory admission gate is unavailable; retry later");
    }

    private void failOpen(Counter reason) {
        failedOpen.increment();
        reason.increment();
    }
}
