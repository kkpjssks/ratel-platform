package dev.ratel.backend.redis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RedisKeyBuilderTest {

    // ── base / fixedWindow ────────────────────────────────────────────────────

    @Test
    void base_formatsCorrectly() {
        assertEquals("ratel:acme:api-default:user_42",
                RedisKeyBuilder.base("acme", "api-default", "user:42"));
    }

    @Test
    void fixedWindow_embedsEpoch() {
        String key = RedisKeyBuilder.fixedWindow("acme", "rule", "user:1", 1718000000L);
        assertEquals("ratel:acme:rule:user_1:fw:1718000000", key);
    }

    // ── slidingWindow — cluster hash tag ─────────────────────────────────────

    @Test
    void slidingWindow_containsHashTag() {
        String key = RedisKeyBuilder.slidingWindow("acme", "rule", "user:42", 1718000000L);
        // Must contain a Redis hash tag {...}
        assertTrue(key.contains("{") && key.contains("}"),
                "sliding window key must have a cluster hash tag: " + key);
    }

    @Test
    void slidingWindow_twoEpochsShareHashTag() {
        String curr = RedisKeyBuilder.slidingWindow("acme", "rule", "user:1", 1718000060L);
        String prev = RedisKeyBuilder.slidingWindow("acme", "rule", "user:1", 1718000000L);

        // Extract hash tag content from both keys — they must be identical
        String currTag = extractHashTag(curr);
        String prevTag = extractHashTag(prev);
        assertEquals(currTag, prevTag,
                "both window keys must share the same hash tag for cluster co-location");
    }

    @Test
    void slidingWindow_hashTag_doesNotContainUserCurlyBraces() {
        // User-supplied curly braces must be sanitized even inside the hash tag
        String key = RedisKeyBuilder.slidingWindow("acme", "rule", "{injected}:key", 1000L);
        String tag = extractHashTag(key);
        assertFalse(tag.contains("{") || tag.contains("}"),
                "user-supplied curly braces must not appear inside the hash tag: " + key);
    }

    @Test
    void slidingWindow_userColonSanitized() {
        String key = RedisKeyBuilder.slidingWindow("acme", "rule", "user:42", 1000L);
        // The colon in 'user:42' must be replaced with '_' everywhere in the key
        // (the hash tag contains the sanitized key, which uses '_' not ':')
        assertFalse(key.contains("user:42"), "raw colon from user key must be sanitized");
        assertTrue(key.contains("user_42"), "sanitized form 'user_42' must appear");
    }

    // ── sanitize (package-private — tested via key builders) ─────────────────

    @Test
    void sanitize_replacesColonsAndCurlyBraces() {
        assertEquals("user_42",       RedisKeyBuilder.sanitize("user:42"));
        assertEquals("_injected_key", RedisKeyBuilder.sanitize("{injected}key"));
        assertEquals("a_b_c",         RedisKeyBuilder.sanitize("a:b:c"));
        assertEquals("plain",         RedisKeyBuilder.sanitize("plain"));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String extractHashTag(String key) {
        int open  = key.indexOf('{');
        int close = key.indexOf('}');
        if (open < 0 || close < 0 || close < open) {
            throw new AssertionError("No hash tag found in key: " + key);
        }
        return key.substring(open + 1, close);
    }
}
