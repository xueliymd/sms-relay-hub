"""Regression checks for the iOS 12 InCallService sandbox bridge (0.2.4)."""

import plistlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ANSWER = (ROOT / "SMSRelayVoiceAnswer.m").read_text(encoding="utf-8")
SYNC = (ROOT / "SMSRelayVoiceSync.m").read_text(encoding="utf-8")


def test_voice_answer_only_writes_inside_sandbox_allowed_library_phone() -> None:
    assert 'kBridgeSubdir = @"Library/Phone/SMSRelay"' in ANSWER
    assert "NSHomeDirectory()" in ANSWER
    # Paths outside InCallService's container are forbidden by its entitlements.
    assert "/var/mobile/Library/Caches" not in ANSWER
    assert "/var/mobile/Documents" not in ANSWER


def test_voice_answer_uses_native_ics_selectors_and_no_aec_mode() -> None:
    assert 'NSSelectorFromString(@"answerCall:")' in ANSWER
    assert 'NSSelectorFromString(@"disconnectCall:withReason:")' in ANSWER
    assert 'AVAudioSessionModeMeasurement' in ANSWER
    assert 'AVAudioSessionCategoryOptionMixWithOthers' in ANSWER
    assert 'routeForSpeakerEnable' in ANSWER
    assert 'pickRoute:' in ANSWER
    # Must hook status notifications, not only viewDidLoad (reused process).
    assert '"_callStatusChanged:"' in ANSWER
    assert '"audioCallStatusChanged:"' in ANSWER
    assert '"updateCallControllerForCurrentState"' in ANSWER
    assert '"hook_loaded"' in ANSWER


def test_filter_matches_only_incallservice_executable() -> None:
    raw = (ROOT / "SMSRelayVoiceAnswer.plist").read_bytes()
    assert not raw.startswith(b"\xef\xbb\xbf")
    plist = plistlib.loads(raw)
    assert plist["Filter"] == {"Executables": ["InCallService"]}


def test_webmessage_sync_mirrors_policy_with_mobile_readable_permissions() -> None:
    assert "kInCallBridgeRelative = @\"Library/Phone/SMSRelay\"" in SYNC
    assert "MCMMetadataIdentifier" in SYNC
    assert "chmod(path.fileSystemRepresentation, 0644)" in SYNC
    assert 'meta[@"phone_number"]' in SYNC
    assert '"sim_slot": @0' in SYNC
