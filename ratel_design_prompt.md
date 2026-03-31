# Ratel — Production-Grade Rate Limiting Engine in Java
## Claude Code Build Prompt (v1.0)

> Paste this entire document as your first message to Claude Code.
> It contains the full architecture, implementation spec, and testing strategy.
> Claude Code should read this completely before writing a single line of code.

---

## 0. Project Charter

Build **Ratel**, a high-throughput, multi-algorithm rate limiting engine in Java.
The goal is not to write a CRUD app. Every design decision must be defensible under
interview scrutiny: why this algorithm, why this concurrency primitive, why this
data structure, what are the failure modes.

**Target audience for the resume artifact:** Platform/infra SDE roles, backend
roles at API-heavy companies (Stripe, Cloudflare, Twilio), and any role where
"design a rate limiter" is a likely system design question.

**Non-goals:** Distributed consistency (no Raft, no ZooKeeper). Redis integration
is optional and clearly separated behind an interface so it can be swapped.

---

## 1. Build System and Project Setup

Use **Gradle** (Kotlin DSL). Java 21 (virtual threads available, use them
deliberately). No Spring. No Spring Boot. This is intentional — you are
demonstrating that you understand the layers Spring hides.

### 1.1 Directory Layout

```
ratel/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/
│   └── libs.versions.toml          # version catalog
├── src/
│   ├── main/java/dev/ratel/
│   │   ├── RatelServer.java         # main entry point
│   │   ├── config/
│   │   │   ├── RatelConfig.java     # immutable config record
│   │   │   └── ConfigLoader.java    # YAML → RatelConfig, hot-reload aware
│   │   ├── algorithm/
│   │   │   ├── RateLimiter.java     # interface
│   │   │   ├── TokenBucket.java
│   │   │   ├── SlidingWindowCounter.java
│   │   │   ├── FixedWindowCounter.java
│   │   │   └── LeakyBucket.java
│   │   ├── store/
│   │   │   ├── LimiterStore.java    # interface
│   │   │   ├── InMemoryStore.java   # ConcurrentHashMap + atomic ops
│   │   │   └── RedisStore.java      # optional, Lua scripts for atomicity
│   │   ├── http/
│   │   │   ├── HttpServer.java      # raw NIO selector loop
│   │   │   ├── HttpParser.java      # FSM HTTP/1.1 parser
│   │   │   ├── HttpRequest.java     # immutable value object
│   │   │   ├── HttpResponse.java    # builder
│   │   │   └── Router.java          # path → handler dispatch
│   │   ├── handler/
│   │   │   ├── CheckHandler.java    # POST /check → allow/deny decision
│   │   │   ├── MetricsHandler.java  # GET /metrics → Prometheus text format
│   │   │   └── HealthHandler.java   # GET /health
│   │   ├── metrics/
│   │   │   ├── MetricsRegistry.java # holds all counters/histograms
│   │   │   ├── Counter.java         # LongAdder-backed
│   │   │   └── Histogram.java       # HDR histogram for P99 latency
│   │   └── util/
│   │       ├── Clock.java           # interface (System.nanoTime + test fake)
│   │       └── LockFreeRingBuffer.java  # SPSC ring buffer, power-of-2 size
│   └── test/java/dev/ratel/
│       ├── algorithm/
│       │   ├── TokenBucketTest.java
│       │   ├── SlidingWindowCounterTest.java
│       │   ├── FixedWindowCounterTest.java
│       │   └── LeakyBucketTest.java
│       ├── concurrency/
│       │   ├── TokenBucketConcurrencyTest.java    # JCStress or manual
│       │   └── RingBufferConcurrencyTest.java
│       ├── http/
│       │   ├── HttpParserTest.java               # FSM edge cases
│       │   └── RouterTest.java
│       ├── integration/
│       │   └── RatelIntegrationTest.java         # full server lifecycle
│       └── benchmark/
│           ├── TokenBucketBenchmark.java         # JMH
│           └── SlidingWindowBenchmark.java       # JMH
```

### 1.2 Gradle Dependencies (libs.versions.toml)

```toml
[versions]
junit = "5.10.2"
jmh = "1.37"
hdrhistogram = "2.2.2"
snakeyaml = "2.2"
jedis = "5.1.2"          # optional, only for RedisStore
jctools = "4.0.2"        # MpmcArrayQueue reference if needed
slf4j = "2.0.12"
logback = "1.5.6"

[libraries]
junit-api = { module = "org.junit.jupiter:junit-jupiter-api", version.ref = "junit" }
junit-engine = { module = "org.junit.jupiter:junit-jupiter-engine", version.ref = "junit" }
jmh-core = { module = "org.openjdk.jmh:jmh-core", version.ref = "jmh" }
jmh-annprocess = { module = "org.openjdk.jmh:jmh-generator-annprocess", version.ref = "jmh" }
hdrhistogram = { module = "org.hdrhistogram:HdrHistogram", version.ref = "hdrhistogram" }
snakeyaml = { module = "org.yaml:snakeyaml", version.ref = "snakeyaml" }
jedis = { module = "redis.clients:jedis", version.ref = "jedis" }
jctools = { module = "org.jctools:jctools-core", version.ref = "jctools" }
slf4j-api = { module = "org.slf4j:slf4j-api", version.ref = "slf4j" }
logback = { module = "ch.qos.logback:logback-classic", version.ref = "logback" }

[plugins]
jmh = { id = "me.champeau.jmh", version = "0.7.2" }
```

---

## 2. Core Algorithms — Exact Specification

Implement all four. Each implements `RateLimiter`. The interface is:

```java
public interface RateLimiter {
    /**
     * @param key      identifying string (IP, user ID, API key)
     * @param nowNanos current time from Clock.nanoTime()
     * @return         RateDecision (allow/deny + metadata)
     */
    RateDecision tryAcquire(String key, long nowNanos);

    /**
     * Called periodically to evict expired state and prevent unbounded memory growth.
     * Must be safe to call from a single maintenance thread while tryAcquire
     * is called from multiple threads simultaneously.
     */
    void evictExpired(long nowNanos);

    LimiterStats stats();
}
```

`RateDecision` is a record:
```java
public record RateDecision(
    boolean allowed,
    long remainingTokens,     // -1 if algorithm doesn't track this
    long retryAfterNanos,     // 0 if allowed, else estimated wait
    String algorithm          // "token_bucket", "sliding_window", etc.
) {}
```

### 2.1 Token Bucket

**Algorithm:** Each key has a bucket with capacity `C` and refill rate `R` tokens/second.
On each request, compute tokens added since last refill using wall-clock delta,
cap at capacity, then attempt to consume 1 token.

**Concurrency requirement:** Lock-free for the common path (allow).
Use a single `AtomicLong` to pack `(tokens, lastRefillNanos)` into one 64-bit word
for a CAS-based update. This avoids a lock entirely.

Bit layout for the packed long:
- Bits 63–32: token count as fixed-point integer (upper 32 bits), scaled by 1000
  to handle fractional tokens
- Bits 31–0: a 32-bit truncation of `lastRefillNanos >> 20` (gives ~1ms resolution)

**Explain this packing in a comment block above the class.** It will be an
interview question.

**State storage:** `ConcurrentHashMap<String, AtomicLong> buckets` in `InMemoryStore`.

**Eviction:** In `evictExpired`, iterate buckets and remove any entry whose
last-refill timestamp is older than `2 * (capacity / rate)` seconds. This is safe
because a fully-refilled idle bucket is equivalent to a new bucket.

### 2.2 Sliding Window Counter

**Algorithm (Approximate Sliding Window):** Divide time into 1-second fixed windows.
For a request at time T with window size W:
- `currentWindowCount` = requests in floor(T) window
- `previousWindowCount` = requests in floor(T)-1 window
- `fraction` = fractional part of T (0.0 to 1.0)
- `estimatedCount` = previousWindowCount * (1 - fraction) + currentWindowCount

Allow if `estimatedCount < limit`.

This is the algorithm Redis uses internally. Explain its approximation error
(up to ~0.003% over-counting) in a Javadoc comment.

**Concurrency:** Use two `AtomicLong[]` arrays (current window, previous window)
keyed by `abs(key.hashCode()) % arraySize`. Use a striped approach with 256 stripes
to reduce contention. `arraySize = 256`.

**State:** `record WindowState(long count, long windowStartNanos)` wrapped in
`AtomicReference<WindowState>` per key. CAS on window transitions.

### 2.3 Fixed Window Counter

**Algorithm:** Simplest implementation. Count requests per fixed window.
Reset counter at window boundary.

**Concurrency:** `ConcurrentHashMap<String, LongAdder>` for the counter.
`ConcurrentHashMap<String, AtomicLong>` for window start time.
Window transitions require a CAS on the start time; exactly one thread wins
and resets the `LongAdder`. Losers proceed with the new window's counter.

**Known limitation:** Document the thundering herd / boundary burst problem explicitly
in the class Javadoc. A client can make `2 * limit` requests in a 1-second span
straddling a window boundary. This is why `SlidingWindowCounter` exists.

### 2.4 Leaky Bucket (as a Queue)

**Algorithm:** Model each key as a FIFO queue of capacity `C`. Requests are "drained"
at a fixed rate of `R` requests/second. A new request is admitted if the queue
has space (queue size < C). Excess requests are dropped (leaked).

**Implementation note:** Do NOT use an actual blocking queue with a drain thread.
Use the virtual-time approach: track `(lastDrainNanos, queueDepth)` in a packed
`AtomicLong` (same packing trick as TokenBucket). On each `tryAcquire`:
1. Compute tokens drained since lastDrain: `drained = (nowNanos - lastDrain) * rate / 1e9`
2. New depth = max(0, depth - drained)
3. If new depth < capacity, increment and allow. Else deny.

**Use case distinction:** Document when to use Leaky vs Token Bucket. Leaky Bucket
enforces a strict output rate (smoothing bursts). Token Bucket allows controlled
bursts up to capacity. This is a standard interview follow-up.

---

## 3. HTTP Server — Raw NIO (No Netty, No Servlet API)

This is intentional. You are building the server from `java.nio.channels.Selector`.

### 3.1 HttpServer.java

```
Architecture:
  - One Selector thread (the event loop)
  - Virtual thread pool (Executors.newVirtualThreadPerTaskExecutor()) for request handling
  - The selector thread does ONLY: accept, read bytes into a per-connection ByteBuffer,
    detect complete HTTP requests, hand off to virtual thread, write responses back
  - NO blocking I/O on the selector thread ever

ServerSocketChannel setup:
  channel.configureBlocking(false)
  channel.setOption(StandardSocketOptions.SO_REUSEADDR, true)
  channel.setOption(StandardSocketOptions.SO_REUSEPORT, true)
  channel.bind(new InetSocketAddress(port))
  channel.register(selector, SelectionKey.OP_ACCEPT)
```

**Event loop skeleton (implement this exactly):**
```java
while (running.get()) {
    int readyCount = selector.select(SELECTOR_TIMEOUT_MS);
    if (readyCount == 0) continue;

    Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
    while (keys.hasNext()) {
        SelectionKey key = keys.next();
        keys.remove();

        if (!key.isValid()) continue;
        if (key.isAcceptable()) handleAccept(key);
        else if (key.isReadable()) handleRead(key);
        else if (key.isWritable()) handleWrite(key);
    }
}
```

**Connection state** (attach to SelectionKey):
```java
record ConnectionState(
    ByteBuffer readBuffer,    // 8KB, flipped for reading after write
    ByteBuffer writeBuffer,   // allocated on demand when response ready
    HttpParser parser,        // one parser per connection, carries FSM state
    AtomicBoolean handoffPending  // true if virtual thread has this connection
) {}
```

**handleRead:** Read bytes into `readBuffer`. Pass buffer slice to `parser.feed()`.
If parser returns `ParseResult.COMPLETE`, submit a virtual thread task:
`virtualPool.submit(() -> dispatch(request, connection))`. Set `handoffPending = true`.
Do NOT de-register OP_READ while handoff is pending (new requests on same connection
will be buffered by the kernel; you'll handle them after response is sent).

**handleWrite:** Drain `writeBuffer` to channel. When fully drained, clear
`handoffPending`, reset parser for next request on the same connection,
re-register `OP_READ`.

**Graceful shutdown:** On `SIGTERM`, stop accepting new connections, finish in-flight
requests (drain the selector loop once with a timeout), then close all channels.
Use `Runtime.getRuntime().addShutdownHook(...)`.

### 3.2 HttpParser.java — Finite State Machine

States:
```
REQUEST_LINE → HEADER_NAME → HEADER_VALUE → HEADER_VALUE_CONT →
HEADERS_DONE → BODY → COMPLETE → ERROR
```

The FSM must handle:
1. **Fragmented packets:** `feed(ByteBuffer)` may be called multiple times before
   returning `COMPLETE`. State persists between calls.
2. **Pipelining:** After `COMPLETE`, calling `reset()` returns parser to `REQUEST_LINE`.
3. **Limits:** Max header count = 64, max header name = 256 bytes, max header value = 8KB,
   max request line = 4KB. Exceed any → transition to `ERROR`.
4. Only `GET` and `POST` need to be supported.

Parser state machine — critical transitions to implement correctly:
- `\r` in REQUEST_LINE → stay in REQUEST_LINE (accumulate), look for `\n`
- `\r\n` → transition to HEADER_NAME
- Blank header line (`\r\n\r\n`) → if Content-Length > 0, go to BODY; else COMPLETE
- `\r\n` inside header value with next char being space/tab → HEADER_VALUE_CONT (line folding, RFC 7230)

**Test this explicitly.** See testing section.

### 3.3 Router.java

Simple trie or prefix map. Routes:
- `POST /check` → `CheckHandler`
- `GET /metrics` → `MetricsHandler`
- `GET /health` → `HealthHandler`
- `*` → 404 handler

No regex. No Spring MVC. Path matching is exact + prefix only.

---

## 4. API Contract

### 4.1 POST /check

Request body (JSON, parsed manually with no library — use `split` and `indexOf`
for simple key extraction, document why you avoided a JSON library):
```json
{
  "key": "user:12345",
  "algorithm": "token_bucket",
  "limit": 100,
  "windowSeconds": 60
}
```

Response:
```json
{
  "allowed": true,
  "remaining": 99,
  "retryAfterMs": 0,
  "algorithm": "token_bucket"
}
```

HTTP status: `200` if allowed, `429` if denied. Set header `X-RateLimit-Remaining`,
`X-RateLimit-Limit`, `Retry-After` (seconds).

**Design note:** In a real system, the limit/window config would come from a
pre-loaded policy store, not the request payload. Document this limitation
explicitly in a `DESIGN_NOTES.md` file. It matters for interviews.

### 4.2 GET /metrics (Prometheus Text Format)

Emit in [Prometheus exposition format](https://prometheus.io/docs/instrumenting/exposition_formats/):
```
# HELP ratel_requests_total Total rate limit check requests
# TYPE ratel_requests_total counter
ratel_requests_total{algorithm="token_bucket",result="allowed"} 10234
ratel_requests_total{algorithm="token_bucket",result="denied"} 891

# HELP ratel_request_latency_ns Request processing latency
# TYPE ratel_request_latency_ns summary
ratel_request_latency_ns{quantile="0.5"} 12400
ratel_request_latency_ns{quantile="0.99"} 48200
ratel_request_latency_ns_count 11125
ratel_request_latency_ns_sum 138450000

# HELP ratel_active_keys Current number of tracked keys in memory
# TYPE ratel_active_keys gauge
ratel_active_keys{algorithm="token_bucket"} 4321
```

Use `HdrHistogram` from the `HdrHistogram` library for the latency histogram.
It is lock-free, accurate, and used in production at major companies.
Explain why `HdrHistogram` is better than a naive `LongAdder[]` approach
(it uses logarithmic bucketing for sub-microsecond precision across a wide range).

### 4.3 GET /health

```json
{ "status": "UP", "uptimeSeconds": 3821 }
```

---

## 5. Configuration (Hot-Reload)

Config file: `ratel.yaml`

```yaml
server:
  port: 8080
  selectorTimeoutMs: 100
  readBufferBytes: 8192

rateLimiter:
  defaultAlgorithm: token_bucket
  evictionIntervalSeconds: 30

algorithms:
  token_bucket:
    defaultCapacity: 100
    defaultRefillRatePerSecond: 10.0
  sliding_window:
    windowSizeSeconds: 60
    stripeCount: 256
  fixed_window:
    windowSizeSeconds: 60
  leaky_bucket:
    defaultCapacity: 100
    defaultDrainRatePerSecond: 10.0

metrics:
  histogramHighestTrackableValueNs: 10000000000
  histogramSignificantDigits: 3
```

**Hot-reload implementation:**
1. Register a `SIGHUP` signal handler: `Signal.handle(new Signal("HUP"), handler)`
   using `sun.misc.Signal`. Document that this is an internal JDK API.
2. On SIGHUP, re-parse `ratel.yaml` on a separate virtual thread.
3. Replace the `volatile RatelConfig config` field atomically. Since `RatelConfig`
   is an immutable record, in-flight requests complete with the old config;
   new requests pick up the new config. No locks needed. Explain this in a comment.
4. Log the config diff at INFO level (which fields changed).

---

## 6. Metrics Layer

### 6.1 Counter.java

```java
public final class Counter {
    private final LongAdder value = new LongAdder();
    private final String name;
    private final Map<String, String> labels;

    public void increment() { value.increment(); }
    public void add(long n) { value.add(n); }
    public long get() { return value.sum(); }
    // toPrometheusLine() emits: name{label=value,...} count\n
}
```

Use `LongAdder` not `AtomicLong` for counters. Explain why in a comment:
`LongAdder` maintains per-CPU cell stripes to reduce CAS contention under high
write concurrency. `sum()` is slightly expensive (iterates cells) but counters
are read rarely (on scrape) and written frequently.

### 6.2 Histogram.java

Wraps `org.HdrHistogram.Histogram` with a `Recorder`/`Histogram` double-buffer
pattern for lock-free recording. On metrics scrape, flip the recorder and read
from the inactive histogram.

```java
public final class Histogram {
    private final Recorder recorder;
    private Histogram inactiveHistogram;

    public void record(long valueNanos) {
        recorder.recordValue(valueNanos);
    }

    public synchronized HistogramSnapshot snapshot() {
        inactiveHistogram = recorder.intervalHistogram(inactiveHistogram);
        return new HistogramSnapshot(
            inactiveHistogram.getValueAtPercentile(50),
            inactiveHistogram.getValueAtPercentile(99),
            inactiveHistogram.getTotalCount(),
            inactiveHistogram.getTotalCount() // sum approximation
        );
    }
}
```

---

## 7. Utility Classes

### 7.1 Clock.java

```java
public interface Clock {
    long nanoTime();
    static Clock system() { return System::nanoTime; }
    static Clock fixed(long nanos) { return () -> nanos; }
    static Clock advancing(AtomicLong ref) { return ref::get; }
}
```

Every class that needs time takes a `Clock` in its constructor.
This is the key that makes all algorithms fully deterministic in tests.
No `System.nanoTime()` calls anywhere except in `Clock.system()`.

### 7.2 LockFreeRingBuffer.java (SPSC)

Single-Producer, Single-Consumer ring buffer. Power-of-2 capacity.
Use `@Contended` (JVM flag `-XX:-RestrictContended`) on `head` and `tail`
fields to prevent false sharing.

```java
public final class LockFreeRingBuffer<T> {
    private final Object[] buffer;
    private final int mask;

    @jdk.internal.vm.annotation.Contended
    private volatile long head = 0;

    @jdk.internal.vm.annotation.Contended
    private volatile long tail = 0;

    // offer: write buffer[tail & mask], then VarHandle.releaseFence(), tail++
    // poll: read buffer[head & mask], check null, then head++
    // Use VarHandle for ordered store/load (not full volatile fence)
}
```

Explain in Javadoc: this is SPSC only. For MPMC use JCTools `MpmcArrayQueue`.
Document the memory ordering model (acquire/release semantics) explicitly.

---

## 8. Testing Strategy — Full Specification

### 8.1 Algorithm Unit Tests

For EACH algorithm, write tests covering:

**Correctness:**
- `allow_when_under_limit`: basic happy path
- `deny_when_at_limit`: exactly at limit
- `deny_when_over_limit`: burst attempt
- `refill_after_window`: time-advance then allow again
- `independent_keys_do_not_interfere`: two keys, one exhausted, other unaffected
- `partial_refill_is_correct`: advance time by half window, check count

**Clock manipulation (all tests use `Clock.advancing(AtomicLong)`):**
```java
AtomicLong clock = new AtomicLong(0);
TokenBucket limiter = new TokenBucket(10, 1.0, Clock.advancing(clock), store);

// consume all tokens
for (int i = 0; i < 10; i++) limiter.tryAcquire("k", clock.get());

// advance 5 seconds
clock.addAndGet(5_000_000_000L);

// should allow 5 more
for (int i = 0; i < 5; i++) {
    assertThat(limiter.tryAcquire("k", clock.get()).allowed()).isTrue();
}
assertThat(limiter.tryAcquire("k", clock.get()).allowed()).isFalse();
```

**Edge cases:**
- Key with empty string
- Key with 1000-character string
- `limit = 1` (only one request per window)
- `limit = Integer.MAX_VALUE` (no effective limiting)
- Clock going backwards (must not throw, must not corrupt state)
- Concurrent eviction during tryAcquire (call evictExpired from another thread mid-test)

### 8.2 Concurrency Tests

Write these manually (JCStress is ideal but hard to set up in CI; use manual
multi-thread tests with `CountDownLatch` and `CyclicBarrier`):

**TokenBucketConcurrencyTest:**
```java
@Test
void exactly_N_requests_allowed_under_concurrent_load() throws Exception {
    int capacity = 1000;
    int threads = 32;
    int requestsPerThread = 100;
    TokenBucket limiter = new TokenBucket(capacity, 0.0, Clock.fixed(0), store);
    // rate = 0 means no refill, so exactly `capacity` allows expected

    AtomicInteger allowed = new AtomicInteger(0);
    AtomicInteger denied = new AtomicInteger(0);
    CyclicBarrier barrier = new CyclicBarrier(threads);

    List<Thread> workers = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
        workers.add(Thread.ofVirtual().start(() -> {
            barrier.await(); // synchronized start
            for (int i = 0; i < requestsPerThread; i++) {
                if (limiter.tryAcquire("key", 0).allowed()) allowed.incrementAndGet();
                else denied.incrementAndGet();
            }
        }));
    }
    for (Thread w : workers) w.join();

    assertThat(allowed.get()).isEqualTo(capacity);
    assertThat(denied.get()).isEqualTo(threads * requestsPerThread - capacity);
    assertThat(allowed.get() + denied.get()).isEqualTo(threads * requestsPerThread);
}
```

Run the same pattern for `SlidingWindowCounter` and `FixedWindowCounter`.
The total allowed + total denied must always equal total requests.
This is the fundamental correctness invariant.

**No-duplicate-allow test:** For `capacity = 1`, verify exactly 1 thread wins
across 1000 concurrent attempts. Use `AtomicInteger` as above.

### 8.3 HTTP Parser Tests

**Fragmentation tests — these are the hard ones:**
```java
@Test
void parses_request_split_across_two_reads() {
    HttpParser parser = new HttpParser();
    String full = "GET /check HTTP/1.1\r\nHost: localhost\r\n\r\n";

    // Split at various positions and verify COMPLETE always results
    for (int splitAt = 1; splitAt < full.length(); splitAt++) {
        parser.reset();
        ByteBuffer part1 = ByteBuffer.wrap(full.substring(0, splitAt).getBytes());
        ByteBuffer part2 = ByteBuffer.wrap(full.substring(splitAt).getBytes());

        ParseResult r1 = parser.feed(part1);
        ParseResult r2 = parser.feed(part2);

        assertThat(r2).isEqualTo(ParseResult.COMPLETE)
            .as("Failed at split position %d", splitAt);
    }
}

@Test
void rejects_request_exceeding_header_size_limit() { ... }

@Test
void handles_http_line_folding() { ... }

@Test
void handles_multiple_pipelined_requests() { ... }
```

### 8.4 Integration Tests

Spin up the full server in a `@BeforeAll` on a random port. Use
`java.net.http.HttpClient` (JDK built-in) to make real HTTP requests.

```java
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RatelIntegrationTest {
    private RatelServer server;
    private HttpClient client;
    private int port;

    @BeforeAll
    void startServer() throws Exception {
        port = findFreePort();
        server = new RatelServer(RatelConfig.defaults().withPort(port));
        server.startAsync();
        waitForHealthy(port, Duration.ofSeconds(5));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    void stopServer() throws Exception {
        server.shutdown(Duration.ofSeconds(5));
    }

    @Test
    void health_endpoint_returns_200() { ... }

    @Test
    void check_endpoint_allows_under_limit() { ... }

    @Test
    void check_endpoint_denies_at_limit_and_returns_429() { ... }

    @Test
    void metrics_endpoint_returns_prometheus_format() { ... }

    @Test
    void server_handles_1000_sequential_requests_without_error() { ... }

    @Test
    void server_handles_100_concurrent_requests() { ... }

    @Test
    void graceful_shutdown_completes_inflight_requests() {
        // Submit a slow request, then trigger shutdown, verify request completes
    }
}
```

### 8.5 JMH Benchmarks

```java
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 2)
public class TokenBucketBenchmark {

    private TokenBucket limiter;
    private InMemoryStore store;

    @Setup
    public void setup() {
        store = new InMemoryStore();
        limiter = new TokenBucket(Integer.MAX_VALUE, 1_000_000.0, Clock.system(), store);
    }

    @Benchmark
    public RateDecision singleKeyContended() {
        return limiter.tryAcquire("fixed-key", System.nanoTime());
    }

    @Benchmark
    @Threads(8)
    public RateDecision singleKeyHighContention() {
        return limiter.tryAcquire("fixed-key", System.nanoTime());
    }

    @Benchmark
    public RateDecision randomKey(ThreadState ts) {
        return limiter.tryAcquire("key-" + ts.nextKey(), System.nanoTime());
    }

    @State(Scope.Thread)
    public static class ThreadState {
        private int counter = 0;
        public int nextKey() { return (counter++) % 10_000; }
    }
}
```

Run benchmarks with: `./gradlew jmh`

**Expected baseline targets (document these in README):**
- Single-key uncontended: > 10M ops/sec
- 8-thread contended single key: > 2M ops/sec (CAS contention visible here)
- Random-key 10k keys: > 20M ops/sec (no contention)

If you don't hit these, something is wrong with the concurrency model. Investigate.

### 8.6 Memory Leak Verification

Since Valgrind doesn't apply to JVM, use this approach:

```bash
# Run with async-profiler to check allocation rate doesn't grow unboundedly
java -agentpath:/path/to/libasyncProfiler.so=start,event=alloc,file=alloc.html \
     -jar ratel.jar

# Separately: run GC pressure test
# Use JVM flags:
# -Xmx256m -verbose:gc -Xlog:gc*:file=gc.log:time
# After 1M requests, GC log should show stable heap, not growing old-gen

# Or use JFR:
java -XX:StartFlightRecording=duration=60s,filename=ratel.jfr -jar ratel.jar
# Open in JDK Mission Control and check heap allocation tree
```

Write a `MemoryStabilityTest` that:
1. Starts server
2. Sends 100K requests via `HttpClient`
3. Forces GC: `System.gc()`
4. Takes heap snapshot via `ManagementFactory.getMemoryMXBean()`
5. Sends another 100K requests
6. Forces GC
7. Takes second snapshot
8. Asserts heap growth < 10MB between snapshots

---

## 9. DESIGN_NOTES.md — Required Artifact

Create this file. It must contain:

1. **Algorithm comparison table** with columns:
   Use case / Burst handling / Memory per key / Contention model / Known failure modes

2. **Why no JSON library:** Parsing `{"key":"x","algorithm":"y","limit":100,"windowSeconds":60}`
   is ~10 field extractions. Pulling in Jackson for this adds 3MB of JAR and
   initialization time. For a hot path rate-limit check, manual parsing is
   appropriate. Document the tradeoff.

3. **CAS vs Lock for algorithm state:** Explain the ABA problem (does it apply here?),
   why CAS loops are safe when the "lost update" means retrying a refill computation
   (idempotent), and when you would choose `ReentrantLock` instead
   (when the critical section is too complex for a single CAS word).

4. **Virtual threads vs platform threads:** Why virtual threads for request handling:
   virtual threads are cheap (1KB stack vs 512KB for platform thread), so you can
   have one per connection without pool exhaustion. The selector thread is a platform
   thread because it must never be preempted by the scheduler — it owns the event loop.

5. **What's missing for production:**
   - Distributed coordination (Redis Lua scripts for cross-node atomicity)
   - TLS termination
   - Request signing / API key authentication
   - Circuit breakers for upstream dependencies
   - Persistent rule storage (rules currently in-memory only)

---

## 10. README.md — Required Artifact

Must contain:
1. Architecture diagram (ASCII is fine)
2. `./gradlew test` — run all tests
3. `./gradlew jmh` — run benchmarks
4. `java -jar ratel.jar --config ratel.yaml` — start server
5. `curl -X POST localhost:8080/check -d '{"key":"u:1","algorithm":"token_bucket","limit":10,"windowSeconds":1}'`
6. `curl localhost:8080/metrics`
7. `kill -HUP <pid>` — trigger hot config reload
8. Benchmark results table (fill in after running)
9. Known limitations section (same as DESIGN_NOTES point 5)

---

## 11. Build and Execution Instructions for Claude Code

Execute steps in this order. Do not skip steps or reorder:

1. Initialize Gradle project with `gradle init --type java-application`
2. Replace `build.gradle.kts` and `settings.gradle.kts` with the spec above
3. Create all package directories
4. Implement `Clock.java` first (everything depends on it)
5. Implement `RateLimiter.java` interface and `RateDecision` record
6. Implement `InMemoryStore.java`
7. Implement all four algorithms. After each, write and run its unit tests
8. Implement `HttpParser.java`. Write all parser tests before continuing
9. Implement `HttpServer.java`
10. Implement `Router.java` and all three handlers
11. Implement `MetricsRegistry.java`, `Counter.java`, `Histogram.java`
12. Implement `ConfigLoader.java` and hot-reload signal handler
13. Implement `RatelServer.java` main entry point
14. Write integration tests
15. Write JMH benchmarks
16. Write `DESIGN_NOTES.md` and `README.md`
17. Run `./gradlew test` — all tests must pass before marking done
18. Run `./gradlew jmh` — record baseline numbers in README

**At no point should Claude Code proceed to the next step if tests from
the current step are failing.** Failing tests are a build break.

---

## 12. Code Quality Non-Negotiables

- Every public class has a Javadoc comment explaining its responsibility
- Every non-obvious concurrency decision has an inline comment explaining
  the memory ordering model being relied upon
- No `synchronized` on hot paths (algorithm `tryAcquire`). Use atomics.
- No `Thread.sleep` in tests. Use `Clock` injection to simulate time passage.
- No `System.out.println`. Use SLF4J + Logback throughout.
- Checkstyle or SpotBugs plugin in Gradle — add one and fix all warnings.
- All fields that should be final are final.
- `record` types used for all value objects (Java 16+).
- No raw types. No unchecked cast warnings.
