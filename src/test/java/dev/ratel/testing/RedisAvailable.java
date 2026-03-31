package dev.ratel.testing;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a test class or method as requiring a live Redis instance.
 *
 * <p>Tests annotated with {@code @RedisAvailable} are automatically skipped
 * when Redis is not reachable at {@code redis.test.host:redis.test.port}
 * (default {@code localhost:6379}).
 *
 * <p>To run these tests locally:
 * <pre>
 *   docker run -d --rm -p 6379:6379 redis:7-alpine
 *   mvn test
 * </pre>
 *
 * @see RedisAvailableCondition
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(RedisAvailableCondition.class)
public @interface RedisAvailable {
}
