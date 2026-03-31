package dev.ratel.backend.redis;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.observability.RatelMetrics;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Distributed rate-limit backend backed by Redis Lua scripts.
 *
 * <p>Each algorithm is implemented as an atomic Lua script that runs entirely
 * inside Redis — no read-modify-write races across nodes.
 *
 * <h3>Script execution strategy</h3>
 * Scripts are loaded into Redis via {@code SCRIPT LOAD} at construction time,
 * then invoked with {@code EVALSHA} (sends only the 40-byte SHA1 digest per call).
 * If Redis has flushed its script cache (e.g. after a restart or {@code SCRIPT FLUSH}),
 * the resulting {@code NOSCRIPT} error is caught, the script is reloaded transparently,
 * and the call is retried once with {@code EVAL}. Subsequent calls will use
 * {@code EVALSHA} again.
 *
 * <p>On any Redis failure (timeout, connection error, WRONGTYPE, etc.) the
 * rule's {@link FailurePolicy} is applied:
 * <ul>
 *   <li>{@code FAIL_OPEN} — allow the request, emit a warn log.</li>
 *   <li>{@code FAIL_CLOSED} — deny the request (429 with backend=fail-closed).</li>
 * </ul>
 *
 * <h3>Circuit breaker</h3>
 * A lightweight half-open circuit breaker prevents thread pile-up during
 * sustained Redis outages.  After {@value #CB_FAILURE_THRESHOLD} consecutive
 * failures the circuit opens and subsequent requests immediately receive the
 * failure-policy response without blocking.  After {@value #CB_PROBE_INTERVAL_MS} ms
 * one probe request is allowed through; on success the circuit closes; on failure
 * it re-opens for another probe interval.
 *
 * <p>This bean is {@code @Primary} so controllers prefer it over the in-memory
 * backend in non-test profiles.
 */
@Component
@Primary
@Profile("!test")
public class RedisLimiterBackend implements LimiterBackend {

    private static final Logger log = LoggerFactory.getLogger(RedisLimiterBackend.class);

    /** Circuit breaker: consecutive failures required to open the circuit. */
    static final int  CB_FAILURE_THRESHOLD = 5;
    /** Circuit breaker: milliseconds to wait before allowing a single probe through. */
    static final long CB_PROBE_INTERVAL_MS = 10_000L;

    private final RedisAsyncCommands<String, String> async;
    private final LuaScripts scripts;
    private final RatelMetrics metrics;
    private final long commandTimeoutMs;

    // Circuit breaker state
    private final int  cbFailureThreshold;
    private final long cbProbeIntervalMs;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    /**
     * Circuit state encoding:
     * <ul>
     *   <li>{@code 0} — CLOSED (normal operation)</li>
     *   <li>{@code Long.MAX_VALUE} — probe in flight (one thread let through)</li>
     *   <li>any other positive value — OPEN since that system-time-ms</li>
     * </ul>
     */
    private final AtomicLong openSinceMs = new AtomicLong(0L);

    /** Cached SHA1 digests from SCRIPT LOAD — null means not yet loaded or load failed. */
    private final AtomicReference<String> tokenBucketSha  = new AtomicReference<>();
    private final AtomicReference<String> fixedWindowSha  = new AtomicReference<>();
    private final AtomicReference<String> slidingWindowSha = new AtomicReference<>();
    private final AtomicReference<String> leakyBucketSha  = new AtomicReference<>();

    @Autowired
    public RedisLimiterBackend(RedisAsyncCommands<String, String> async,
                               LuaScripts scripts,
                               RatelProperties props,
                               RatelMetrics metrics) {
        this(async, scripts, props, metrics, CB_FAILURE_THRESHOLD, CB_PROBE_INTERVAL_MS);
    }

    /** Package-private constructor — allows tests to inject short circuit-breaker intervals. */
    RedisLimiterBackend(RedisAsyncCommands<String, String> async,
                        LuaScripts scripts,
                        RatelProperties props,
                        RatelMetrics metrics,
                        int cbFailureThreshold,
                        long cbProbeIntervalMs) {
        this.async               = async;
        this.scripts             = scripts;
        this.metrics             = metrics;
        this.commandTimeoutMs    = props.redis().commandTimeoutMs();
        this.cbFailureThreshold  = cbFailureThreshold;
        this.cbProbeIntervalMs   = cbProbeIntervalMs;

        // Pre-load scripts — failure is non-fatal; we fall back to EVAL transparently.
        loadScript(scripts.tokenBucket,   tokenBucketSha,   "token_bucket");
        loadScript(scripts.fixedWindow,   fixedWindowSha,   "fixed_window");
        loadScript(scripts.slidingWindow, slidingWindowSha, "sliding_window");
        loadScript(scripts.leakyBucket,   leakyBucketSha,   "leaky_bucket");
    }

    @Override
    public RateDecision evaluate(LimitingRule rule, String key, int tokens,
                                 boolean dryRun, String requestId) {
        // Circuit breaker fast-path: skip Redis entirely when circuit is open
        if (isCircuitOpen()) {
            log.debug("Circuit OPEN — short-circuiting ruleId={} to failure policy", rule.ruleId());
            return rule.failurePolicy() == FailurePolicy.FAIL_OPEN
                    ? RateDecision.failOpen(rule.ruleId(), requestId)
                    : RateDecision.failClosed(rule.ruleId(), requestId);
        }

        try {
            RateDecision result = doEval(rule, key, tokens, dryRun, requestId);
            onSuccess();
            return result;
        } catch (Exception e) {
            onFailure();
            log.warn("Redis backend failure [ruleId={} policy={}]: {}",
                    rule.ruleId(), rule.failurePolicy(), e.getMessage());
            return rule.failurePolicy() == FailurePolicy.FAIL_OPEN
                    ? RateDecision.failOpen(rule.ruleId(), requestId)
                    : RateDecision.failClosed(rule.ruleId(), requestId);
        }
    }

    @Override
    public String backendName() {
        return "redis";
    }

    // ── Circuit breaker ───────────────────────────────────────────────────────

    /**
     * Returns {@code true} when the circuit is open and requests should be
     * short-circuited without touching Redis.  Returns {@code false} when the
     * circuit is CLOSED or when this call has been selected as the half-open probe.
     */
    private boolean isCircuitOpen() {
        long since = openSinceMs.get();
        if (since == 0L) return false;                        // CLOSED
        long now = System.currentTimeMillis();
        if (now - since < cbProbeIntervalMs) return true;    // genuinely OPEN
        // Probe window: CAS to MAX_VALUE to claim exactly one probe slot.
        // MAX_VALUE is treated as "open" by concurrent threads (now - MAX_VALUE < 0 < interval).
        return !openSinceMs.compareAndSet(since, Long.MAX_VALUE); // probe claimed → not open
    }

    private void onSuccess() {
        if (consecutiveFailures.getAndSet(0) > 0) {
            openSinceMs.set(0L);
            log.info("Redis circuit CLOSED — probe succeeded, normal operation resumed");
            metrics.recordCircuitClosed();
        }
    }

    private void onFailure() {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= cbFailureThreshold) {
            long since = openSinceMs.get();
            if (since == 0L || since == Long.MAX_VALUE) {
                // Transition to OPEN (first time) or re-open after failed probe
                long now = System.currentTimeMillis();
                if (openSinceMs.compareAndSet(since, now)) {
                    log.warn("Redis circuit OPEN after {} consecutive failures — "
                             + "short-circuiting requests for {} ms", failures, cbProbeIntervalMs);
                    metrics.recordCircuitOpen();
                }
            }
        }
    }

    // ── Per-algorithm dispatch ────────────────────────────────────────────────

    private RateDecision doEval(LimitingRule rule, String key, int tokens,
                                boolean dryRun, String requestId) throws Exception {
        long nowMs     = System.currentTimeMillis();
        long windowMs  = rule.windowSeconds() * 1_000L;
        long ttlSecs   = rule.windowSeconds() * 2;
        String dry     = dryRun ? "1" : "0";
        String cap     = String.valueOf(rule.limitRequests());
        String winMs   = String.valueOf(windowMs);
        String tok     = String.valueOf(tokens);
        String now     = String.valueOf(nowMs);
        String ttl     = String.valueOf(ttlSecs);
        String algoTag = rule.algorithm().name().toLowerCase();

        return switch (rule.algorithm()) {
            case TOKEN_BUCKET -> {
                String bk = RedisKeyBuilder.base(rule.tenantId(), rule.ruleId(), key);
                yield eval(scripts.tokenBucket, tokenBucketSha, algoTag, rule,
                        arr(bk), arr(cap, winMs, tok, now, ttl, dry), requestId);
            }
            case FIXED_WINDOW -> {
                long windowStartSecs = (nowMs / windowMs) * windowMs / 1_000L;
                String wk = RedisKeyBuilder.fixedWindow(rule.tenantId(), rule.ruleId(),
                        key, windowStartSecs);
                yield eval(scripts.fixedWindow, fixedWindowSha, algoTag, rule,
                        arr(wk), arr(cap, tok, String.valueOf(rule.windowSeconds()), dry),
                        requestId);
            }
            case SLIDING_WINDOW -> {
                long windowStartMs  = (nowMs / windowMs) * windowMs;
                long prevWindowMs   = windowStartMs - windowMs;
                long elapsedMs      = nowMs - windowStartMs;
                String ck = RedisKeyBuilder.slidingWindow(rule.tenantId(), rule.ruleId(),
                        key, windowStartMs / 1_000L);
                String pk = RedisKeyBuilder.slidingWindow(rule.tenantId(), rule.ruleId(),
                        key, prevWindowMs / 1_000L);
                yield eval(scripts.slidingWindow, slidingWindowSha, algoTag, rule,
                        arr(ck, pk),
                        arr(cap, tok, String.valueOf(rule.windowSeconds()),
                                String.valueOf(elapsedMs), dry),
                        requestId);
            }
            case LEAKY_BUCKET -> {
                String bk = RedisKeyBuilder.base(rule.tenantId(), rule.ruleId(), key);
                yield eval(scripts.leakyBucket, leakyBucketSha, algoTag, rule,
                        arr(bk), arr(cap, winMs, tok, now, ttl, dry), requestId);
            }
        };
    }

    /**
     * Executes a Lua script using EVALSHA when a cached SHA is available,
     * falling back to EVAL (and re-caching the SHA) on a NOSCRIPT error.
     */
    @SuppressWarnings("unchecked")
    private RateDecision eval(String script, AtomicReference<String> shaRef,
                               String algo, LimitingRule rule,
                               String[] keys, String[] argv, String requestId) throws Exception {
        String sha = shaRef.get();
        if (sha != null) {
            try {
                List<Object> result = (List<Object>) async
                        .evalsha(sha, ScriptOutputType.MULTI, keys, argv)
                        .get(commandTimeoutMs, TimeUnit.MILLISECONDS);
                return parse(result, algo, rule, requestId);
            } catch (Exception e) {
                if (!isNoscript(e)) {
                    throw e;
                }
                // Script flushed from Redis cache (restart / SCRIPT FLUSH) — clear SHA,
                // increment observable counter, and fall through to EVAL.
                log.warn("NOSCRIPT on EVALSHA for algo={} — Redis script cache was flushed; " +
                         "reloading script via EVAL. Check ratel.redis.noscript.recoveries metric.", algo);
                metrics.recordNoscriptRecovery(algo);
                shaRef.set(null);
            }
        }

        // EVAL fallback — also reloads the SHA asynchronously for subsequent calls
        List<Object> result = (List<Object>) async
                .eval(script, ScriptOutputType.MULTI, keys, argv)
                .get(commandTimeoutMs, TimeUnit.MILLISECONDS);

        // Reload SHA in the background so the next call can use EVALSHA again
        async.scriptLoad(script.getBytes(StandardCharsets.UTF_8))
                .thenAccept(newSha -> {
                    shaRef.set(newSha);
                    log.debug("Reloaded script SHA for algo={}: {}", algo, newSha);
                });

        return parse(result, algo, rule, requestId);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void loadScript(String script, AtomicReference<String> shaRef, String name) {
        try {
            String sha = async.scriptLoad(script.getBytes(StandardCharsets.UTF_8))
                    .get(commandTimeoutMs, TimeUnit.MILLISECONDS);
            shaRef.set(sha);
            log.debug("Loaded Lua script '{}' → SHA={}", name, sha);
        } catch (Exception e) {
            // Non-fatal: will fall back to EVAL on first request
            log.warn("Could not pre-load Lua script '{}' (will use EVAL fallback): {}", name, e.getMessage());
        }
    }

    private static boolean isNoscript(Throwable e) {
        String msg = e.getMessage();
        if (msg != null && msg.contains("NOSCRIPT")) return true;
        Throwable cause = e.getCause();
        return cause != null && cause.getMessage() != null && cause.getMessage().contains("NOSCRIPT");
    }

    private static RateDecision parse(List<Object> result, String algo,
                                       LimitingRule rule, String requestId) {
        long allowed       = toLong(result.get(0));
        long remaining     = toLong(result.get(1));
        long retryAfterMs  = toLong(result.get(2));

        if (allowed == 1L) {
            return RateDecision.allowed(algo, remaining, rule.ruleId(), "redis", requestId);
        } else {
            return RateDecision.denied(algo, retryAfterMs, rule.ruleId(), "redis", requestId);
        }
    }

    private static long toLong(Object o) {
        if (o instanceof Long l)    return l;
        if (o instanceof Integer i) return i.longValue();
        if (o instanceof String s)  return Long.parseLong(s);
        return 0L;
    }

    private static String[] arr(String... values) { return values; }
}
