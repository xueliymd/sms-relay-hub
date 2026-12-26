package main

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestInferCallerFromFilename(t *testing.T) {
	if got := inferCallerFromFilename("20261223_120000_in_95533.m4a"); got != "95533" {
		t.Fatalf("expected 95533, got %q", got)
	}
	if got := inferCallerFromFilename("广告推销(95533)_20261223183000.mp3"); got != "95533" {
		t.Fatalf("expected 95533 for MIUI format, got %q", got)
	}
	if got := inferCallerFromFilename("13800138000(13800138000)_20261223183000.mp3"); got != "13800138000" {
		t.Fatalf("expected 13800138000 for MIUI format, got %q", got)
	}
	if got := inferCallerFromFilename("call_record.wav"); got != "未知来电" {
		t.Fatalf("expected 未知来电, got %q", got)
	}
}

func TestScanAndUploadVoiceRecordingsRespectsPolicyPrefixFilter(t *testing.T) {
	recDir := t.TempDir()
	stateDir := t.TempDir()

	for _, name := range []string{
		"13800138000(13800138000)_20261223183000.mp3",
		"广告推销(95533)_20261223183001.mp3",
	} {
		p := filepath.Join(recDir, name)
		if err := os.WriteFile(p, make([]byte, 4096), 0o600); err != nil {
			t.Fatal(err)
		}
		past := time.Now().Add(-15 * time.Second)
		if err := os.Chtimes(p, past, past); err != nil {
			t.Fatal(err)
		}
	}

	var uploadedSenders []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
		s, _ := body["sender"].(string)
		uploadedSenders = append(uploadedSenders, s)
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"accepted":true}`))
	}))
	defer server.Close()

	secret := base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdef0123456789abcdef"))
	cfg := rootConfig{
		Enabled:    true,
		BaseURL:    server.URL,
		DeviceID:   "11111111-1111-1111-1111-111111111111",
		HMACSecret: secret,
	}
	policy := remoteVoicePolicy{
		Enabled:             true,
		Mode:                "always",
		ShouldAutoAnswerNow: true,
		CallerPrefixes:      []string{"95", "400"},
		AllowUnknownCallers: false,
	}
	count := scanAndUploadVoiceRecordingsWithPolicy(context.Background(), cfg, policy, stateDir, []string{recDir}, server.Client(), time.Now())
	if count != 1 || len(uploadedSenders) != 1 || uploadedSenders[0] != "95533" {
		t.Fatalf("expected only 95533 uploaded, got count=%d senders=%v", count, uploadedSenders)
	}
}

func TestScanAndUploadVoiceRecordings(t *testing.T) {
	recDir := t.TempDir()
	stateDir := t.TempDir()

	wavPath := filepath.Join(recDir, "call_95533_otp.wav")
	payload := make([]byte, 4096)
	if err := os.WriteFile(wavPath, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	past := time.Now().Add(-15 * time.Second)
	if err := os.Chtimes(wavPath, past, past); err != nil {
		t.Fatal(err)
	}

	var receivedSender string
	var receivedFormat string
	var uploads int
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/ingest/voice-call" {
			t.Fatalf("unexpected path: %s", r.URL.Path)
		}
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
		receivedSender, _ = body["sender"].(string)
		receivedFormat, _ = body["audio_format"].(string)
		uploads++
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"accepted":true,"otp_code":"123456"}`))
	}))
	defer server.Close()

	secret := base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdef0123456789abcdef"))
	cfg := rootConfig{
		Enabled:    true,
		BaseURL:    server.URL,
		DeviceID:   "11111111-1111-1111-1111-111111111111",
		HMACSecret: secret,
	}

	count1 := scanAndUploadVoiceRecordings(context.Background(), cfg, stateDir, []string{recDir}, server.Client(), time.Now())
	if count1 != 1 || uploads != 1 {
		t.Fatalf("expected 1 upload, got count=%d uploads=%d", count1, uploads)
	}
	if receivedSender != "95533" || receivedFormat != "wav" {
		t.Fatalf("unexpected sender=%q format=%q", receivedSender, receivedFormat)
	}

	// Second scan must deduplicate via voice-uploaded.json
	count2 := scanAndUploadVoiceRecordings(context.Background(), cfg, stateDir, []string{recDir}, server.Client(), time.Now())
	if count2 != 0 || uploads != 1 {
		t.Fatalf("expected 0 duplicate uploads, got count=%d uploads=%d", count2, uploads)
	}
}

func TestVoiceUploadTimeoutAndWindowActiveSemantics(t *testing.T) {
	if voiceUploadHTTPTimeout != 100*time.Second {
		t.Fatalf("voiceUploadHTTPTimeout=%s want=100s", voiceUploadHTTPTimeout)
	}
	cases := []struct {
		name   string
		policy remoteVoicePolicy
		now    int64
		want   bool
	}{
		{"epoch_before_expiry", remoteVoicePolicy{WindowExpiresEpoch: 2000, WindowActive: false}, 1999, true},
		{"epoch_at_expiry", remoteVoicePolicy{WindowExpiresEpoch: 2000, WindowActive: true}, 2000, false},
		{"epoch_after_expiry", remoteVoicePolicy{WindowExpiresEpoch: 2000, WindowActive: true}, 2001, false},
		{"legacy_active", remoteVoicePolicy{WindowExpiresEpoch: 0, WindowActive: true}, 5000, true},
		{"legacy_inactive", remoteVoicePolicy{WindowExpiresEpoch: 0, WindowActive: false}, 5000, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := tc.policy.isWindowActiveAt(tc.now); got != tc.want {
				t.Fatalf("isWindowActiveAt(%d)=%v want=%v", tc.now, got, tc.want)
			}
		})
	}
}

func TestMatchesCallerAtSemantics(t *testing.T) {
	cases := []struct {
		name   string
		policy remoteVoicePolicy
		caller string
		now    int64
		want   bool
	}{
		{
			name:   "window_active_allows_any_caller",
			policy: remoteVoicePolicy{Mode: "window", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"95"}, AllowUnknownCallers: false},
			caller: "12345", now: 1500, want: true,
		},
		{
			name:   "window_active_allows_unknown_even_when_disallowed",
			policy: remoteVoicePolicy{Mode: "window", WindowExpiresEpoch: 2000, AllowUnknownCallers: false},
			caller: "  ", now: 1500, want: true,
		},
		{
			name:   "window_inactive_does_not_fall_through_to_prefixes",
			policy: remoteVoicePolicy{Mode: "window", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"95"}, AllowUnknownCallers: true},
			caller: "95533", now: 2000, want: false,
		},
		{
			name:   "window_inactive_unknown_not_matched",
			policy: remoteVoicePolicy{Mode: "window", WindowActive: false, AllowUnknownCallers: true},
			caller: "", now: 2000, want: false,
		},
		{
			name:   "hybrid_active_bypasses_prefixes",
			policy: remoteVoicePolicy{Mode: "hybrid", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"95"}},
			caller: "12345", now: 1999, want: true,
		},
		{
			name:   "hybrid_inactive_uses_prefixes_digits_form",
			policy: remoteVoicePolicy{Mode: "hybrid", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"86138"}},
			caller: "+86-138-0013-8000", now: 2000, want: true,
		},
		{
			name:   "hybrid_inactive_plus_prefix_compact_match",
			policy: remoteVoicePolicy{Mode: "hybrid", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"+86 138"}},
			caller: "+86-138-0013-8000", now: 2000, want: true,
		},
		{
			name:   "prefix_mismatch",
			policy: remoteVoicePolicy{Mode: "hybrid", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"+86139", "400"}},
			caller: "+86-138-0013-8000", now: 2000, want: false,
		},
		{
			name:   "always_active_still_respects_prefixes",
			policy: remoteVoicePolicy{Mode: "always", WindowExpiresEpoch: 2000, CallerPrefixes: []string{"95"}},
			caller: "12345", now: 1500, want: false,
		},
		{
			name:   "always_unknown_allowed",
			policy: remoteVoicePolicy{Mode: "always", AllowUnknownCallers: true},
			caller: " ", now: 1500, want: true,
		},
		{
			name:   "always_unknown_rejected",
			policy: remoteVoicePolicy{Mode: "always", AllowUnknownCallers: false},
			caller: "", now: 1500, want: false,
		},
		{
			name:   "always_empty_prefixes_allows_all_known",
			policy: remoteVoicePolicy{Mode: "always", CallerPrefixes: nil, AllowUnknownCallers: false},
			caller: "12345", now: 1500, want: true,
		},
		{
			name:   "off_mode_never_matches",
			policy: remoteVoicePolicy{Mode: "off", WindowActive: true, CallerPrefixes: []string{"95"}},
			caller: "95533", now: 1500, want: false,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := tc.policy.matchesCallerAt(tc.caller, tc.now); got != tc.want {
				t.Fatalf("matchesCallerAt(%q, %d)=%v want=%v", tc.caller, tc.now, got, tc.want)
			}
		})
	}
	legacyWrapper := remoteVoicePolicy{Enabled: true, Mode: "always", CallerPrefixes: []string{"95"}}
	if !legacyWrapper.matchesCaller("95533") || legacyWrapper.matchesCaller("400123") {
		t.Fatal("matchesCaller compatibility wrapper returned unexpected result")
	}
}

func TestShouldSyncVoiceFileWindowGraceAndModes(t *testing.T) {
	const expires = int64(10_000)
	baseWindow := remoteVoicePolicy{
		Enabled:            true,
		Mode:               "window",
		MaxRecordSeconds:   60,
		WindowExpiresEpoch: expires,
		CallerPrefixes:     []string{"95"},
	}
	cases := []struct {
		name    string
		policy  remoteVoicePolicy
		modTime int64
		caller  string
		now     int64
		want    bool
	}{
		{
			name:    "recording_finished_after_window_end_collected",
			policy:  baseWindow,
			modTime: expires + 20, caller: "123456", now: expires + 25, want: true,
		},
		{
			name:    "recording_inside_window_collected_after_expiry_without_caller_prefix",
			policy:  baseWindow,
			modTime: expires - 5, caller: "123456", now: expires + 10, want: true,
		},
		{
			name:    "grace_upper_boundary_accepted",
			policy:  baseWindow,
			modTime: expires + 60 + 60, caller: "", now: expires + 60 + 600, want: true,
		},
		{
			name:    "after_catchup_deadline_not_collected",
			policy:  baseWindow,
			modTime: expires - 5, caller: "123456", now: expires + 60 + 601, want: false,
		},
		{
			name:    "window_outside_grace_not_collected",
			policy:  baseWindow,
			modTime: expires + 60 + 61, caller: "95533", now: expires + 60 + 70, want: false,
		},
		{
			name:    "very_old_file_outside_window_not_collected_window_mode",
			policy:  baseWindow,
			modTime: expires - 3600, caller: "95533", now: expires + 10, want: false,
		},
		{
			name:    "very_old_file_outside_window_not_collected_always_mode",
			policy:  remoteVoicePolicy{Enabled: true, Mode: "always", CallerPrefixes: []string{"95"}},
			modTime: 1_000, caller: "95533", now: 100_000, want: false,
		},
		{
			name:    "old_file_older_than_ten_minutes_outside_grace_not_collected",
			policy:  remoteVoicePolicy{Enabled: true, Mode: "always", CallerPrefixes: []string{"95"}},
			modTime: 90_000, caller: "95533", now: 90_601, want: false,
		},
		{
			name:    "always_mode_outside_window_matches_caller",
			policy:  remoteVoicePolicy{Enabled: true, Mode: "always", CallerPrefixes: []string{"95"}, AllowUnknownCallers: false},
			modTime: expires + 200, caller: "95533", now: expires + 205, want: true,
		},
		{
			name:    "always_mode_outside_window_rejects_non_matching_caller",
			policy:  remoteVoicePolicy{Enabled: true, Mode: "always", CallerPrefixes: []string{"95"}, AllowUnknownCallers: false},
			modTime: expires + 200, caller: "12345", now: expires + 205, want: false,
		},
		{
			name:    "disabled_policy_not_collected_even_in_grace",
			policy:  remoteVoicePolicy{Enabled: false, Mode: "window", MaxRecordSeconds: 60, WindowExpiresEpoch: expires},
			modTime: expires - 5, caller: "95533", now: expires + 10, want: false,
		},
		{
			name:    "off_mode_not_collected_even_in_grace",
			policy:  remoteVoicePolicy{Enabled: true, Mode: "off", MaxRecordSeconds: 60, WindowExpiresEpoch: expires},
			modTime: expires - 5, caller: "95533", now: expires + 10, want: false,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := shouldSyncVoiceFile(tc.policy, tc.modTime, tc.caller, tc.now); got != tc.want {
				t.Fatalf("shouldSyncVoiceFile(modTime=%d, caller=%q, now=%d)=%v want=%v", tc.modTime, tc.caller, tc.now, got, tc.want)
			}
		})
	}
}

func TestUploadVoiceRecordingFileIdempotencyKeyStable(t *testing.T) {
	type capture struct {
		headerKey string
		bodyKey   string
		received  string
		audio     string
	}
	var mu sync.Mutex
	var captures []capture
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Errorf("decode body: %v", err)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		mu.Lock()
		captures = append(captures, capture{
			headerKey: r.Header.Get("X-Idempotency-Key"),
			bodyKey:   fmt.Sprint(body["client_message_id"]),
			received:  fmt.Sprint(body["received_at"]),
			audio:     fmt.Sprint(body["audio_base64"]),
		})
		mu.Unlock()
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"accepted":true}`))
	}))
	defer server.Close()

	dir := t.TempDir()
	path := filepath.Join(dir, "call_95533.m4a")
	payload := make([]byte, 4096)
	for i := range payload {
		payload[i] = byte(i % 251)
	}
	if err := os.WriteFile(path, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	mtime := time.Unix(1760000000, 0)
	if err := os.Chtimes(path, mtime, mtime); err != nil {
		t.Fatal(err)
	}

	secret := base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdef0123456789abcdef"))
	cfg := rootConfig{
		Enabled: true, BaseURL: server.URL, DeviceID: "11111111-1111-1111-1111-111111111111", HMACSecret: secret,
	}
	for i := 0; i < 2; i++ {
		if err := uploadVoiceRecordingFile(context.Background(), cfg, server.Client(), path, ""); err != nil {
			t.Fatalf("upload %d failed: %v", i+1, err)
		}
	}

	mu.Lock()
	defer mu.Unlock()
	if len(captures) != 2 {
		t.Fatalf("captures=%d want=2", len(captures))
	}
	sum := sha256.Sum256(payload)
	wantKey := fmt.Sprintf("root-voice-%x", sum[:16])
	wantReceived := mtime.UTC().Format(time.RFC3339)
	for i, c := range captures {
		if c.headerKey != wantKey || c.bodyKey != wantKey {
			t.Fatalf("capture %d key mismatch: header=%q body=%q want=%q", i, c.headerKey, c.bodyKey, wantKey)
		}
		if c.received != wantReceived {
			t.Fatalf("capture %d received_at=%q want=%q", i, c.received, wantReceived)
		}
		if c.audio != base64.StdEncoding.EncodeToString(payload) {
			t.Fatalf("capture %d audio mismatch", i)
		}
	}
	decoded, err := hex.DecodeString(strings.TrimPrefix(captures[0].bodyKey, "root-voice-"))
	if err != nil || len(decoded) != 16 {
		t.Fatalf("expected 32 hex chars after prefix, got %q (err=%v)", captures[0].bodyKey, err)
	}
}

func TestSaveVoiceUploadStateAtomicReplacement(t *testing.T) {
	stateDir := t.TempDir()
	statePath := filepath.Join(stateDir, "voice-uploaded.json")
	big := voiceUploadState{Uploaded: map[string]int64{}}
	for i := 0; i < 250; i++ {
		big.Uploaded[fmt.Sprintf("key-%03d", i)] = int64(1000 + i)
	}
	if err := saveVoiceUploadState(statePath, big); err != nil {
		t.Fatal(err)
	}
	loaded := loadVoiceUploadState(statePath)
	if len(loaded.Uploaded) != 200 {
		t.Fatalf("expected 200 trimmed entries, got %d", len(loaded.Uploaded))
	}
	small := voiceUploadState{Uploaded: map[string]int64{"only": 42}}
	if err := saveVoiceUploadState(statePath, small); err != nil {
		t.Fatal(err)
	}
	reloaded := loadVoiceUploadState(statePath)
	if len(reloaded.Uploaded) != 1 || reloaded.Uploaded["only"] != 42 {
		t.Fatalf("unexpected replaced state: %+v", reloaded)
	}
	leftovers, err := filepath.Glob(filepath.Join(stateDir, "*.tmp"))
	if err != nil || len(leftovers) != 0 {
		t.Fatalf("leftover temp files: %v (err=%v)", leftovers, err)
	}
	leftovers, err = filepath.Glob(filepath.Join(stateDir, ".*.tmp"))
	if err != nil || len(leftovers) != 0 {
		t.Fatalf("leftover hidden temp files: %v (err=%v)", leftovers, err)
	}
}

func TestRunVoiceSyncScansWindowGraceWithoutShouldAutoAnswer(t *testing.T) {
	now := time.Now()
	expires := now.Unix() - 15
	fileModTime := time.Unix(expires-5, 0) // inside window, mtime older than 2s

	recDir := t.TempDir()
	goodPath := filepath.Join(recDir, "20261223_120000_in_95533.m4a")
	payload := make([]byte, 4096)
	if err := os.WriteFile(goodPath, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(goodPath, fileModTime, fileModTime); err != nil {
		t.Fatal(err)
	}
	oldPath := filepath.Join(recDir, "old_95533.m4a")
	if err := os.WriteFile(oldPath, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	oldTime := time.Unix(expires-2000, 0)
	if err := os.Chtimes(oldPath, oldTime, oldTime); err != nil {
		t.Fatal(err)
	}

	run := func(t *testing.T, policyJSON string) (int, int) {
		stateDir := t.TempDir()
		uploads := 0
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch {
			case strings.HasSuffix(r.URL.Path, "/voice-policy"):
				w.Header().Set("Content-Type", "application/json")
				_, _ = w.Write([]byte(policyJSON))
			case strings.HasSuffix(r.URL.Path, "/ingest/voice-call"):
				uploads++
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(http.StatusCreated)
				_, _ = w.Write([]byte(`{"accepted":true}`))
			default:
				w.WriteHeader(http.StatusNotFound)
			}
		}))
		defer server.Close()

		secret := base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdef0123456789abcdef"))
		cfg := rootConfig{
			SchemaVersion: 2, Enabled: true, Source: "root_module",
			BaseURL: server.URL, AllowInsecureLocalHTTP: true,
			DeviceID: "11111111-1111-1111-1111-111111111111", HMACSecret: secret,
			AndroidUserID: 0, InitialSyncMode: "new_only",
			PollIntervalSeconds: 3, MaxBackoffSeconds: 300, WatcherIdleSeconds: 1,
		}
		rawCfg, err := json.Marshal(cfg)
		if err != nil {
			t.Fatal(err)
		}
		configPath := filepath.Join(stateDir, "config.json")
		if err := os.WriteFile(configPath, rawCfg, 0o600); err != nil {
			t.Fatal(err)
		}
		if err := runVoiceSync(context.Background(), configPath, filepath.Join(stateDir, "run"), recDir); err != nil {
			t.Fatalf("runVoiceSync failed: %v", err)
		}
		return uploads, len(loadVoiceUploadState(filepath.Join(stateDir, "run", "voice-uploaded.json")).Uploaded)
	}

	windowPolicy := fmt.Sprintf(`{"enabled":true,"mode":"window","window_active":false,"window_expires_epoch":%d,"should_auto_answer_now":false,"max_record_seconds":60,"caller_prefixes":["95"],"allow_unknown_callers":false}`, expires)
	uploads, recorded := run(t, windowPolicy)
	if uploads != 1 || recorded != 1 {
		t.Fatalf("expected grace recording uploaded once, got uploads=%d recorded=%d", uploads, recorded)
	}

	offPolicy := fmt.Sprintf(`{"enabled":true,"mode":"off","window_active":false,"window_expires_epoch":%d,"should_auto_answer_now":false,"max_record_seconds":60}`, expires)
	uploads, _ = run(t, offPolicy)
	if uploads != 0 {
		t.Fatalf("mode=off must not upload, got %d", uploads)
	}

	disabledPolicy := fmt.Sprintf(`{"enabled":false,"mode":"window","window_active":true,"window_expires_epoch":%d,"should_auto_answer_now":true,"max_record_seconds":60}`, now.Add(time.Minute).Unix())
	uploads, _ = run(t, disabledPolicy)
	if uploads != 0 {
		t.Fatalf("enabled=false must not upload, got %d", uploads)
	}
}
