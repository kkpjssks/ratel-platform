import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Quick stress test for the Ratel rate-limiter service.
 * Run with: java StressTest.java [host] [port] [threads] [requests-per-thread]
 *
 * Defaults: localhost 8082 50 threads 20 requests each = 1000 total
 */
void main(String[] args) throws Exception {
    String host       = args.length > 0 ? args[0] : "localhost";
    int    port       = args.length > 1 ? Integer.parseInt(args[1]) : 8082;
    int    threads    = args.length > 2 ? Integer.parseInt(args[2]) : 50;
    int    perThread  = args.length > 3 ? Integer.parseInt(args[3]) : 20;
    int    total      = threads * perThread;

    System.out.printf("Stress test → http://%s:%d/check%n", host, port);
    System.out.printf("Threads: %d  |  Requests/thread: %d  |  Total: %d%n%n", threads, perThread, total);

    HttpClient client = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    AtomicLong allowed     = new AtomicLong();
    AtomicLong denied      = new AtomicLong();
    AtomicLong errors      = new AtomicLong();
    AtomicLong totalNanos  = new AtomicLong();

    CountDownLatch latch = new CountDownLatch(threads);
    Instant start = Instant.now();

    for (int t = 0; t < threads; t++) {
        final int threadId = t;
        Thread.ofVirtual().start(() -> {
            // Every 5 threads share a key to trigger rate limiting; rest get unique keys
            String key = (threadId % 5 == 0) ? "shared-key-" + (threadId / 5) : "user-" + threadId;
            String body = """
                    {"key":"%s","algorithm":"token_bucket","limit":10,"windowSeconds":60}
                    """.formatted(key);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + host + ":" + port + "/check"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            for (int i = 0; i < perThread; i++) {
                long t0 = System.nanoTime();
                try {
                    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                    totalNanos.addAndGet(System.nanoTime() - t0);
                    if (resp.statusCode() == 200)      allowed.incrementAndGet();
                    else if (resp.statusCode() == 429) denied.incrementAndGet();
                    else                               errors.incrementAndGet();
                } catch (Exception e) {
                    errors.incrementAndGet();
                }
            }
            latch.countDown();
        });
    }

    latch.await();
    Duration elapsed = Duration.between(start, Instant.now());

    long   sent      = allowed.get() + denied.get() + errors.get();
    double elapsedMs = elapsed.toMillis();
    double rps       = sent / (elapsedMs / 1000.0);
    double avgMs     = totalNanos.get() / (double) sent / 1_000_000.0;

    System.out.println("========================================");
    System.out.printf("Total sent    : %d%n",     sent);
    System.out.printf("Allowed (200) : %d  (%.1f%%)%n", allowed.get(), 100.0 * allowed.get() / sent);
    System.out.printf("Denied  (429) : %d  (%.1f%%)%n", denied.get(),  100.0 * denied.get()  / sent);
    System.out.printf("Errors        : %d%n",     errors.get());
    System.out.printf("Elapsed       : %.2f s%n", elapsedMs / 1000.0);
    System.out.printf("Throughput    : %.0f req/s%n", rps);
    System.out.printf("Avg latency   : %.2f ms%n", avgMs);
    System.out.println("========================================");

    System.out.println("\nFetching /metrics...");
    HttpResponse<String> metrics = client.send(
            HttpRequest.newBuilder().uri(URI.create("http://" + host + ":" + port + "/metrics")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    System.out.println(metrics.body());
}
