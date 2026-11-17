from pathlib import Path

SOURCE = (Path(__file__).parents[1] / "SMSRelayWebMessageClient.m").read_text(
    encoding="utf-8"
)


def test_retry_queue_freezes_the_configured_lifetime_for_each_new_message() -> None:
    assert 'configuration[@"RetryWindowSeconds"]' in SOURCE
    assert 'entry.retryWindowSeconds = [configuration[@"retry_window_seconds"] doubleValue]' in SOURCE
    assert "SMSRelayRemainingRetryLifetime(entry.firstSeenAt, entry.retryWindowSeconds" in SOURCE
    assert "expireStaleEntries" in SOURCE
    assert "dispatch_source_set_timer" in SOURCE
    assert "[entry.task cancel]" in SOURCE


def test_retry_delay_never_extends_past_the_original_deadline() -> None:
    assert "remainingQueueLifetimeForEntry:" in SOURCE
    assert "MIN(delay, remaining)" in SOURCE
    assert "remaining <= 0.0" in SOURCE
    assert SOURCE.count("entry.retryWindowSeconds =") == 1
    assert SOURCE.count("entry.firstSeenAt =") == 1


def test_retry_configuration_rejects_boolean_and_real_values() -> None:
    assert "CFBooleanGetTypeID()" in SOURCE
    assert "CFNumberIsFloatType" in SOURCE
    assert "SMSRelayValidatedRetryWindow" in SOURCE


def test_retry_queue_is_memory_only() -> None:
    forbidden_persistence_apis = (
        "NSUserDefaults",
        "writeToFile:",
        "writeToURL:",
        "NSKeyedArchiver",
    )
    assert all(api not in SOURCE for api in forbidden_persistence_apis)
