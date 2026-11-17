#ifndef SMSRELAY_RETRY_POLICY_H
#define SMSRELAY_RETRY_POLICY_H

/* Shared by the iOS client and native host tests; no platform dependencies. */
static inline double SMSRelayValidatedRetryWindow(double value, int integerNumber) {
    /* The range checks also reject NaN/infinity before the integer cast. */
    if (integerNumber && value >= 1.0 && value <= 180.0 && value == (int)value) {
        return value;
    }
    return 90.0;
}

static inline double SMSRelayRemainingRetryLifetime(double firstSeen, double window, double now) {
    double age = now - firstSeen;
    return window - (age > 0.0 ? age : 0.0);
}

#endif
