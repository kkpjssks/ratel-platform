package dev.ratel.backend.redis;

/**
 * Builds Redis key names for rate-limit state.
 *
 * <h3>Key conventions</h3>
 * <ul>
 *   <li>Single-key algorithms (token bucket, leaky bucket, fixed window):
 *       {@code ratel:{tenantId}:{ruleId}:{sanitizedKey}[:{suffix}]}</li>
 *   <li>Multi-key algorithms (sliding window): keys share a cluster hash tag so
 *       both window-epoch keys always land on the same Redis hash slot:
 *       {@code ratel:{tenantId:ruleId:sanitizedKey}:sw:{epoch}}</li>
 * </ul>
 *
 * <h3>User-key sanitization</h3>
 * User-supplied {@code key} values (e.g. {@code "user:42"}) are sanitized before
 * embedding:
 * <ul>
 *   <li>Colons ({@code :}) → {@code _}: preserves the structured key prefix.</li>
 *   <li>Curly braces ({@code {}/{}}) → {@code _}: prevents user input from
 *       injecting Redis cluster hash-tags. Hash tags in keys are exclusively
 *       builder-controlled (see sliding window).</li>
 * </ul>
 *
 * <h3>Supported Redis topology</h3>
 * <ul>
 *   <li><b>Standalone / Sentinel</b>: all algorithms fully supported.</li>
 *   <li><b>Cluster</b>: token bucket, leaky bucket, and fixed window are
 *       cluster-safe (single-key Lua). Sliding window is cluster-safe because
 *       both window keys share the hash tag {@code {tenantId:ruleId:key}},
 *       guaranteeing co-location on the same hash slot.</li>
 * </ul>
 */
public final class RedisKeyBuilder {

    private static final String NS = "ratel";

    private RedisKeyBuilder() {}

    /** Base key for single-key algorithms (token bucket, leaky bucket). */
    public static String base(String tenantId, String ruleId, String key) {
        return NS + ":" + tenantId + ":" + ruleId + ":" + sanitize(key);
    }

    /**
     * Fixed-window key — the window-start epoch is embedded so the key auto-rotates.
     * Single-key operation: no hash tag required.
     */
    public static String fixedWindow(String tenantId, String ruleId, String key,
                                     long windowStartSecs) {
        return base(tenantId, ruleId, key) + ":fw:" + windowStartSecs;
    }

    /**
     * Sliding-window counter key for a specific window-start epoch.
     *
     * <p>The stable base ({@code tenantId:ruleId:sanitizedKey}) is wrapped in a
     * Redis cluster hash tag so the current-window and previous-window keys always
     * map to the same hash slot, preventing CROSSSLOT errors in cluster mode.
     *
     * <p>Example: {@code ratel:{tenant-a:api-default:user_42}:sw:1718000000}
     */
    public static String slidingWindow(String tenantId, String ruleId, String key,
                                       long windowStartSecs) {
        // Hash tag wraps the stable part; the epoch suffix varies between the two window
        // keys — but Redis slot assignment uses only the first {...} content, so both
        // keys always land on the same slot.
        return NS + ":{" + tenantId + ":" + ruleId + ":" + sanitize(key) + "}:sw:" + windowStartSecs;
    }

    /**
     * Sanitizes a user-supplied key for safe embedding in Redis key names.
     * Curly braces are stripped so user input cannot inject cluster hash-tags;
     * hash tags in keys are exclusively added by this builder in a controlled way.
     */
    static String sanitize(String s) {
        return s.replace(":", "_").replace("{", "_").replace("}", "_");
    }
}
