package main

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"
)

func TestRCSProbeDetectsMAAPEvenWhenMainRCSOff(t *testing.T) {
	props := map[string]string{
		"ro.product.brand":        "Xiaomi",
		"ro.product.manufacturer": "Xiaomi",
		"ro.product.model":        "MI11",
		"ro.build.version.sdk":    "31",
		"ro.miui.ui.version.name": "V125",
	}
	settings := map[string]string{
		"secure|sms_default_application":      "com.android.mms",
		"system|pref_rcs_enable":              "0",
		"system|pref_rcs_maap_enable":         "1",
		"system|rcs_enable_cm":                "0",
		"secure|pref_free_network_sms_enable": "1",
	}
	fake := func(ctx context.Context, name string, args ...string) (string, error) {
		if len(args) == 1 && strings.Contains(name, "getprop") {
			if v, ok := props[args[0]]; ok {
				return v + "\n", nil
			}
			return "\n", nil
		}
		if len(args) == 3 && args[0] == "get" {
			key := args[1] + "|" + args[2]
			if v, ok := settings[key]; ok {
				return v + "\n", nil
			}
			return "null\n", nil
		}
		if len(args) > 0 && args[0] == "package" {
			return "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\ncom.android.mms/com.android.mms.ui.ComposeMessageActivity\n", nil
		}
		return "", errors.New("unexpected command")
	}
	report := probeRCSWithRunner(context.Background(), fake, time.Unix(1800000000, 0).UTC())
	if report.ROMFamily != "MIUI / HyperOS" {
		t.Fatalf("rom_family=%q", report.ROMFamily)
	}
	if report.DefaultSMSPackage != "com.android.mms" {
		t.Fatalf("default_sms_package=%q", report.DefaultSMSPackage)
	}
	if report.SDK != 31 {
		t.Fatalf("sdk=%d", report.SDK)
	}
	if len(report.EnabledRisks) != 2 {
		t.Fatalf("expected 2 enabled risks (MAAP + free network sms), got %d: %+v", len(report.EnabledRisks), report.EnabledRisks)
	}
	joinedWarnings := strings.Join(report.Warnings, "\n")
	if !strings.Contains(joinedWarnings, "MAAP 行业 5G 消息仍开启") {
		t.Fatalf("MAAP warning missing: %q", joinedWarnings)
	}
	joinedFixes := strings.Join(report.SuggestedFixes, "\n")
	if !strings.Contains(joinedFixes, "settings put system pref_rcs_maap_enable 0") ||
		!strings.Contains(joinedFixes, "settings put secure pref_free_network_sms_enable 0") {
		t.Fatalf("fix commands incomplete: %q", joinedFixes)
	}
	// Nonexistent keys (e.g. switch_key_rcs_message returning null) must NOT appear as closed observations.
	for _, obs := range report.Observations {
		if obs.Key == "switch_key_rcs_message" {
			t.Fatalf("nonexistent key should be omitted, got %+v", obs)
		}
	}
	// Closed main RCS key must appear as present & disabled.
	foundMain := false
	for _, obs := range report.Observations {
		if obs.Key == "pref_rcs_enable" {
			foundMain = true
			if obs.Enabled {
				t.Fatal("pref_rcs_enable should be disabled")
			}
		}
	}
	if !foundMain {
		t.Fatal("existing closed pref_rcs_enable should be listed")
	}
}

func TestRCSProbeColorOSVerificationProtectionAndFallbackPackage(t *testing.T) {
	fake := func(ctx context.Context, name string, args ...string) (string, error) {
		if len(args) == 1 && strings.Contains(name, "getprop") {
			switch args[0] {
			case "ro.product.brand":
				return "OnePlus", nil
			case "ro.build.version.sdk":
				return "35", nil
			case "ro.build.version.oplusrom":
				return "V15.0.0", nil
			}
			return "", nil
		}
		if len(args) == 3 && args[0] == "get" {
			if args[2] == "pref_key_forbid_read_verification_code" {
				if args[1] == "system" {
					return "true", nil
				}
			}
			return "null", nil
		}
		if len(args) > 0 && args[0] == "package" {
			return "com.oplus.mms/com.oplus.mms.ui.MainActivity\n", nil
		}
		return "", nil
	}
	report := probeRCSWithRunner(context.Background(), fake, time.Now())
	if report.ROMFamily != "ColorOS / OxygenOS" {
		t.Fatalf("rom_family=%q", report.ROMFamily)
	}
	if report.DefaultSMSPackage != "com.oplus.mms" {
		t.Fatalf("fallback default sms package=%q", report.DefaultSMSPackage)
	}
	if len(report.EnabledRisks) != 1 || report.EnabledRisks[0].Key != "pref_key_forbid_read_verification_code" {
		t.Fatalf("verification protection risk not captured: %+v", report.EnabledRisks)
	}
	if report.EnabledRisks[0].Namespace != "system" {
		t.Fatalf("namespace=%q", report.EnabledRisks[0].Namespace)
	}
	if !strings.Contains(strings.Join(report.Warnings, "\n"), "禁止读取验证码保护已开启") {
		t.Fatalf("verification warning missing: %+v", report.Warnings)
	}
	raw := marshalRCSProbeJSON(report)
	var decoded rcsProbeReport
	if err := json.Unmarshal([]byte(raw), &decoded); err != nil {
		t.Fatalf("marshal invalid JSON: %v", err)
	}
	if decoded.CoverageNote == "" || !strings.Contains(decoded.CoverageNote, "mmssms.db") {
		t.Fatal("coverage note missing from JSON")
	}
}

func TestRCSProbeCleanDeviceHasEmptyWarningsAndNeverWritesSettings(t *testing.T) {
	wroteSettings := false
	fake := func(ctx context.Context, name string, args ...string) (string, error) {
		if strings.Contains(name, "settings") && len(args) > 0 && args[0] == "put" {
			wroteSettings = true
			return "", errors.New("must never write settings")
		}
		if strings.Contains(name, "settings") {
			return "0\n", nil // every key present and off
		}
		if strings.Contains(name, "getprop") {
			return "generic", nil
		}
		return "", nil
	}
	report := probeRCSWithRunner(context.Background(), fake, time.Now())
	if wroteSettings {
		t.Fatal("probe must be strictly read-only")
	}
	if len(report.Warnings) != 0 || len(report.SuggestedFixes) != 0 || len(report.EnabledRisks) != 0 {
		t.Fatalf("clean device should have no warnings: %+v", report.Warnings)
	}
	if len(report.Observations) != len(rootRCSProbeRules) {
		t.Fatalf("expected %d observations, got %d", len(rootRCSProbeRules), len(report.Observations))
	}
	if report.DefaultSMSPackage != "" {
		t.Fatalf("unexpected default package %q", report.DefaultSMSPackage)
	}
}
