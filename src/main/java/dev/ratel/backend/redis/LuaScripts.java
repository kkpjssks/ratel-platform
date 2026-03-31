package dev.ratel.backend.redis;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Loads Lua rate-limit scripts from classpath resources at startup.
 *
 * <p>Scripts are loaded once and cached as plain strings. The Redis backend
 * uses {@code EVAL} for simplicity; a future optimisation can switch to
 * {@code EVALSHA} (load with {@code SCRIPT LOAD}, retry on NOSCRIPT error).
 */
@Component
@Profile("!test")
public class LuaScripts {

    public final String tokenBucket;
    public final String fixedWindow;
    public final String slidingWindow;
    public final String leakyBucket;

    public LuaScripts() {
        tokenBucket   = load("lua/token_bucket.lua");
        fixedWindow   = load("lua/fixed_window.lua");
        slidingWindow = load("lua/sliding_window.lua");
        leakyBucket   = load("lua/leaky_bucket.lua");
    }

    private static String load(String path) {
        try (InputStream is = LuaScripts.class.getClassLoader().getResourceAsStream(path)) {
            if (is == null) {
                throw new IllegalStateException("Lua script not found on classpath: " + path);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load Lua script: " + path, e);
        }
    }
}
