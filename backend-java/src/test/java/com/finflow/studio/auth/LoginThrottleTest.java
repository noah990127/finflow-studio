package com.finflow.studio.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class LoginThrottleTest {
    @Test void successfulMembersBehindOneGatewayDoNotConsumeItsFailureBudget() {
        var throttle = new LoginThrottle();
        for (int i = 0; i < 1000; i++) {
            throttle.check("gateway", "invite").success();
            throttle.check("gateway", "member-" + i).success();
        }
    }

    @Test void onlyTheSuccessfulAttemptIsRefundedAndOnlyOnce() {
        var throttle = new LoginThrottle();
        var accepted = throttle.check("gateway", "invite");
        for (int i = 0; i < 9; i++) throttle.check("gateway", "invite");
        assertThatThrownBy(() -> throttle.check("gateway", "invite")).isInstanceOf(RateLimitException.class);
        accepted.success();
        accepted.success();
        throttle.check("gateway", "invite");
        assertThatThrownBy(() -> throttle.check("other", "invite")).isInstanceOf(RateLimitException.class);
    }

    @Test void failedRequestsStillAccumulateAcrossAccountsAndAddresses() {
        var throttle = new LoginThrottle();
        for (int i = 0; i < 120; i++) {
            throttle.check("gateway", "ok").success();
            throttle.check("gateway", "different-" + i);
        }
        assertThatThrownBy(() -> throttle.check("gateway", "new")).isInstanceOf(RateLimitException.class);
        assertThatThrownBy(() -> throttle.check("other", "new")).isInstanceOf(RateLimitException.class);
    }
}
