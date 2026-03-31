package dev.ratel.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LimitingRuleTest {

    @Test
    void valid_rule_createsSuccessfully() {
        assertDoesNotThrow(() -> new LimitingRule(
                "r1", "t1", AlgorithmType.TOKEN_BUCKET, 100, 60, FailurePolicy.FAIL_OPEN));
    }

    @Test
    void limitRequests_zero_throws() {
        assertThrows(IllegalArgumentException.class, () ->
                new LimitingRule("r", "t", AlgorithmType.TOKEN_BUCKET, 0, 60, FailurePolicy.FAIL_OPEN));
    }

    @Test
    void limitRequests_aboveMax_throws() {
        assertThrows(IllegalArgumentException.class, () ->
                new LimitingRule("r", "t", AlgorithmType.TOKEN_BUCKET,
                        LimitingRule.MAX_LIMIT_REQUESTS + 1, 60, FailurePolicy.FAIL_OPEN));
    }

    @Test
    void limitRequests_atMax_succeeds() {
        assertDoesNotThrow(() -> new LimitingRule(
                "r", "t", AlgorithmType.TOKEN_BUCKET,
                LimitingRule.MAX_LIMIT_REQUESTS, 60, FailurePolicy.FAIL_OPEN));
    }

    @Test
    void windowSeconds_zero_throws() {
        assertThrows(IllegalArgumentException.class, () ->
                new LimitingRule("r", "t", AlgorithmType.TOKEN_BUCKET, 100, 0, FailurePolicy.FAIL_OPEN));
    }

    @Test
    void windowSeconds_aboveMax_throws() {
        assertThrows(IllegalArgumentException.class, () ->
                new LimitingRule("r", "t", AlgorithmType.TOKEN_BUCKET,
                        100, LimitingRule.MAX_WINDOW_SECONDS + 1, FailurePolicy.FAIL_OPEN));
    }

    @Test
    void windowSeconds_atMax_succeeds() {
        assertDoesNotThrow(() -> new LimitingRule(
                "r", "t", AlgorithmType.TOKEN_BUCKET,
                100, LimitingRule.MAX_WINDOW_SECONDS, FailurePolicy.FAIL_OPEN));
    }
}
