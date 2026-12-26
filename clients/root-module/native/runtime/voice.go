package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	crand "crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
	"unicode"
)

const (
	voicePolicyHTTPTimeout = 8 * time.Second
	voiceUploadHTTPTimeout = 100 * time.Second
	voiceMaxAudioBytes     = 10 * 1024 * 1024
	voiceRecentScanWindow  = int64(600)
)

type remoteVoicePolicy struct {
	Enabled             bool     `json:"enabled"`
	Mode                string   `json:"mode"`
	WindowActive        bool     `json:"window_active"`
	WindowExpiresEpoch  int64    `json:"window_expires_epoch"`
	ShouldAutoAnswerNow bool     `json:"should_auto_answer_now"`
	AnswerDelaySeconds  int      `json:"answer_delay_seconds"`
	MaxRecordSeconds    int      `json:"max_record_seconds"`
	AutoHangup          bool     `json:"auto_hangup"`
	CallerPrefixes      []string `json:"caller_prefixes"`
	AllowUnknownCallers bool     `json:"allow_unknown_callers"`
}

type voiceUploadState struct {
	Uploaded map[string]int64 `json:"uploaded"`
}

var defaultVoiceRecordingDirs = []string{
	"/sdcard/BCR",
	"/sdcard/MIUI/sound_recorder/call_rec",
	"/sdcard/Sounds/CallRecord",
	"/sdcard/Recordings/Call recordings",
	"/sdcard/Recordings/Call",
	"/sdcard/Record/Call",
	"/sdcard/CallRecordings",
	"/sdcard/Music/Recordings/Call Recordings",
}

var supportedVoiceExtensions = map[string]bool{
	".wav":  true,
	".m4a":  true,
	".amr":  true,
	".aac":  true,
	".mp3":  true,
	".ogg":  true,
	".opus": true,
	".3gp":  true,
}

func (policy remoteVoicePolicy) isWindowActiveAt(nowEpoch int64) bool {
	if policy.WindowExpiresEpoch > 0 {
		return nowEpoch < policy.WindowExpiresEpoch
	}
	return policy.WindowActive
}

func normalizeVoiceCallerForMatch(value string) (string, string) {
	var compact strings.Builder
	var digits strings.Builder
	for _, r := range strings.TrimSpace(value) {
		if r == '-' || unicode.IsSpace(r) {
			continue
		}
		compact.WriteRune(r)
		if r >= '0' && r <= '9' {
			digits.WriteRune(r)
		}
	}
	return compact.String(), digits.String()
}

func (policy remoteVoicePolicy) matchesCallerAt(caller string, nowEpoch int64) bool {
	if (policy.Mode == "window" || policy.Mode == "hybrid") && policy.isWindowActiveAt(nowEpoch) {
		return true
	}
	if policy.Mode == "window" || policy.Mode == "off" {
		return false
	}
	cleaned := strings.TrimSpace(caller)
	if cleaned == "" {
		return policy.AllowUnknownCallers
	}
	if len(policy.CallerPrefixes) == 0 {
		return true
	}
	compactCaller, digitsCaller := normalizeVoiceCallerForMatch(cleaned)
	for _, prefix := range policy.CallerPrefixes {
		compactPrefix, digitsPrefix := normalizeVoiceCallerForMatch(prefix)
		if compactPrefix != "" && strings.HasPrefix(compactCaller, compactPrefix) {
			return true
		}
		if digitsPrefix != "" && strings.HasPrefix(digitsCaller, digitsPrefix) {
			return true
		}
	}
	return false
}

func (policy remoteVoicePolicy) matchesCaller(caller string) bool {
	return policy.matchesCallerAt(caller, time.Now().Unix())
}

func isVoiceWindowGraceFile(policy remoteVoicePolicy, modTimeEpoch int64, nowEpoch int64) bool {
	if policy.WindowExpiresEpoch <= 0 {
		return false
	}
	maxRecordSeconds := int64(policy.MaxRecordSeconds)
	if maxRecordSeconds < 0 {
		maxRecordSeconds = 0
	}
	expires := policy.WindowExpiresEpoch
	return modTimeEpoch >= expires-900 &&
		modTimeEpoch <= expires+maxRecordSeconds+60 &&
		nowEpoch <= expires+maxRecordSeconds+600
}

func shouldSyncVoiceFile(policy remoteVoicePolicy, modTimeEpoch int64, caller string, nowEpoch int64) bool {
	if !policy.Enabled || policy.Mode == "off" {
		return false
	}
	if isVoiceWindowGraceFile(policy, modTimeEpoch, nowEpoch) {
		return true
	}
	if modTimeEpoch > nowEpoch || nowEpoch-modTimeEpoch > voiceRecentScanWindow {
		return false
	}
	switch policy.Mode {
	case "window":
		return policy.isWindowActiveAt(nowEpoch)
	case "always", "hybrid":
		return policy.matchesCallerAt(caller, modTimeEpoch)
	default:
		return false
	}
}

func signVoiceRequest(config rootConfig, rawBody []byte) (string, string, string, error) {
	secret, err := decodeSecret(config.HMACSecret)
	if err != nil {
		return "", "", "", err
	}
	ts := fmt.Sprintf("%d", time.Now().Unix())
	nonceBytes := make([]byte, 16)
	if _, err := crand.Read(nonceBytes); err != nil {
		return "", "", "", err
	}
	nonce := hex.EncodeToString(nonceBytes)
	bodySum := sha256.Sum256(rawBody)
	canonical := fmt.Sprintf("%s\n%s\n%s", ts, nonce, hex.EncodeToString(bodySum[:]))
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(canonical))
	sig := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	return ts, nonce, sig, nil
}

func fetchRemoteVoicePolicy(ctx context.Context, config rootConfig, client *http.Client) (remoteVoicePolicy, error) {
	if client == nil {
		client = newAndroidHTTPClient(voicePolicyHTTPTimeout)
	}
	ts, nonce, sig, err := signVoiceRequest(config, nil)
	if err != nil {
		return remoteVoicePolicy{}, err
	}
	endpoint := strings.TrimRight(config.BaseURL, "/") + "/api/v1/devices/" + config.DeviceID + "/voice-policy"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return remoteVoicePolicy{}, err
	}
	req.Header.Set("X-Device-Id", config.DeviceID)
	req.Header.Set("X-Timestamp", ts)
	req.Header.Set("X-Nonce", nonce)
	req.Header.Set("X-Signature", sig)
	resp, err := client.Do(req)
	if err != nil {
		return remoteVoicePolicy{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return remoteVoicePolicy{}, fmt.Errorf("voice policy status %d", resp.StatusCode)
	}
	var policy remoteVoicePolicy
	if err := json.NewDecoder(io.LimitReader(resp.Body, 32*1024)).Decode(&policy); err != nil {
		return remoteVoicePolicy{}, err
	}
	return policy, nil
}

func uploadVoiceRecordingFile(
	ctx context.Context,
	config rootConfig,
	client *http.Client,
	filePath string,
	caller string,
) error {
	info, err := os.Stat(filePath)
	if err != nil {
		return err
	}
	if info.Size() <= 1024 || info.Size() > voiceMaxAudioBytes {
		return fmt.Errorf("audio size out of range: %d", info.Size())
	}
	audioBytes, err := os.ReadFile(filePath)
	if err != nil {
		return err
	}
	ext := strings.TrimPrefix(strings.ToLower(filepath.Ext(filePath)), ".")
	if ext == "" {
		ext = "wav"
	}
	if strings.TrimSpace(caller) == "" {
		caller = inferCallerFromFilename(filepath.Base(filePath))
	}
	audioSum := sha256.Sum256(audioBytes)
	idempotencyKey := fmt.Sprintf("root-voice-%x", audioSum[:16])
	payloadObj := map[string]any{
		"schema_version":    1,
		"client_message_id": idempotencyKey,
		"sender":            caller,
		"received_at":       info.ModTime().UTC().Format(time.RFC3339),
		"audio_format":      ext,
		"audio_filename":    filepath.Base(filePath),
		"audio_base64":      base64.StdEncoding.EncodeToString(audioBytes),
		"metadata": map[string]any{
			"capture_mode": "root_module",
		},
	}
	rawBody, err := json.Marshal(payloadObj)
	if err != nil {
		return err
	}
	ts, nonce, sig, err := signVoiceRequest(config, rawBody)
	if err != nil {
		return err
	}
	if client == nil {
		client = newAndroidHTTPClient(voiceUploadHTTPTimeout)
	}
	endpoint := strings.TrimRight(config.BaseURL, "/") + "/api/v1/ingest/voice-call"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(rawBody))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Device-Id", config.DeviceID)
	req.Header.Set("X-Timestamp", ts)
	req.Header.Set("X-Nonce", nonce)
	req.Header.Set("X-Signature", sig)
	req.Header.Set("X-Idempotency-Key", idempotencyKey)
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("voice upload status %d", resp.StatusCode)
	}
	return nil
}

func inferCallerFromFilename(name string) string {
	// Extract 4-15 digit phone-like token from BCR / ROM recording filename,
	// ignoring leading YYYYMMDD date stamps and HHMMSS timestamps.
	var tokens []string
	var current strings.Builder
	for _, r := range name {
		if r >= '0' && r <= '9' {
			current.WriteRune(r)
		} else {
			tok := current.String()
			if len(tok) >= 4 && len(tok) <= 15 {
				tokens = append(tokens, tok)
			}
			current.Reset()
		}
	}
	if tok := current.String(); len(tok) >= 4 && len(tok) <= 15 {
		tokens = append(tokens, tok)
	}
	isDateLike := func(tok string) bool {
		if len(tok) == 8 && (strings.HasPrefix(tok, "202") || strings.HasPrefix(tok, "201")) {
			return true
		}
		if len(tok) == 14 && (strings.HasPrefix(tok, "202") || strings.HasPrefix(tok, "201")) {
			return true
		}
		return false
	}
	// Scan from the end so caller numbers placed after date/time win (e.g. 20261223_120000_in_95533.m4a)
	for idx := len(tokens) - 1; idx >= 0; idx-- {
		tok := tokens[idx]
		if isDateLike(tok) {
			continue
		}
		return tok
	}
	return "未知来电"
}

func loadVoiceUploadState(statePath string) voiceUploadState {
	raw, err := os.ReadFile(statePath)
	if err != nil {
		return voiceUploadState{Uploaded: map[string]int64{}}
	}
	var state voiceUploadState
	if err := json.Unmarshal(raw, &state); err != nil || state.Uploaded == nil {
		return voiceUploadState{Uploaded: map[string]int64{}}
	}
	return state
}

func saveVoiceUploadState(statePath string, state voiceUploadState) error {
	// Keep only the most recent 200 entries to bound state file size.
	if len(state.Uploaded) > 200 {
		type entry struct {
			k string
			v int64
		}
		items := make([]entry, 0, len(state.Uploaded))
		for k, v := range state.Uploaded {
			items = append(items, entry{k: k, v: v})
		}
		sort.Slice(items, func(i, j int) bool { return items[i].v > items[j].v })
		trimmed := make(map[string]int64, 200)
		for _, item := range items[:200] {
			trimmed[item.k] = item.v
		}
		state.Uploaded = trimmed
	}
	raw, err := json.MarshalIndent(state, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(statePath), 0o700); err != nil {
		return err
	}
	dir := filepath.Dir(statePath)
	temporary, err := os.CreateTemp(dir, ".voice-uploaded-*.tmp")
	if err != nil {
		return err
	}
	temporaryPath := temporary.Name()
	removeTemporary := true
	defer func() {
		_ = temporary.Close()
		if removeTemporary {
			_ = os.Remove(temporaryPath)
		}
	}()
	if err := temporary.Chmod(0o600); err != nil {
		return err
	}
	if _, err := temporary.Write(raw); err != nil {
		return err
	}
	if err := temporary.Sync(); err != nil {
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	if err := atomicReplaceFile(temporaryPath, statePath); err != nil {
		return err
	}
	removeTemporary = false
	return nil
}

// atomicReplaceFile prefers rename(2)-style replacement and falls back to a
// backed-up swap on platforms where Rename cannot overwrite an existing file.
func atomicReplaceFile(temporaryPath, targetPath string) error {
	renameErr := os.Rename(temporaryPath, targetPath)
	if renameErr == nil {
		return nil
	}
	if _, err := os.Stat(targetPath); err != nil {
		return renameErr
	}
	backup, err := os.CreateTemp(filepath.Dir(targetPath), ".replace-backup-*.tmp")
	if err != nil {
		return renameErr
	}
	backupPath := backup.Name()
	if closeErr := backup.Close(); closeErr != nil {
		_ = os.Remove(backupPath)
		return renameErr
	}
	if err := os.Remove(backupPath); err != nil {
		return renameErr
	}
	if err := os.Rename(targetPath, backupPath); err != nil {
		return renameErr
	}
	if err := os.Rename(temporaryPath, targetPath); err != nil {
		_ = os.Rename(backupPath, targetPath)
		return err
	}
	_ = os.Remove(backupPath)
	return nil
}

func scanAndUploadVoiceRecordings(
	ctx context.Context,
	config rootConfig,
	stateDir string,
	dirs []string,
	client *http.Client,
	now time.Time,
) int {
	if len(dirs) == 0 {
		dirs = defaultVoiceRecordingDirs
	}
	statePath := filepath.Join(stateDir, "voice-uploaded.json")
	state := loadVoiceUploadState(statePath)
	cutoff := now.Add(-10 * time.Minute)
	uploadedCount := 0

	for _, dir := range dirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, entry := range entries {
			if entry.IsDir() {
				continue
			}
			ext := strings.ToLower(filepath.Ext(entry.Name()))
			if !supportedVoiceExtensions[ext] {
				continue
			}
			fullPath := filepath.Join(dir, entry.Name())
			info, err := entry.Info()
			if err != nil || info.Size() <= 1024 || info.Size() > voiceMaxAudioBytes {
				continue
			}
			// Skip files still being written (modified within last 2 seconds) or older than 10 minutes
			if info.ModTime().Before(cutoff) || now.Sub(info.ModTime()) < 2*time.Second {
				continue
			}
			key := fmt.Sprintf("%s|%d|%d", fullPath, info.Size(), info.ModTime().Unix())
			if _, done := state.Uploaded[key]; done {
				continue
			}
			caller := inferCallerFromFilename(entry.Name())
			if err := uploadVoiceRecordingFile(ctx, config, client, fullPath, caller); err == nil {
				state.Uploaded[key] = now.Unix()
				uploadedCount++
			}
		}
	}
	if uploadedCount > 0 {
		_ = saveVoiceUploadState(statePath, state)
	}
	return uploadedCount
}

func runVoiceSync(ctx context.Context, configPath string, stateDir string, customDir string) error {
	config, err := loadConfig(configPath)
	if err != nil {
		return err
	}
	if !config.Enabled {
		return nil
	}
	policy, err := fetchRemoteVoicePolicy(ctx, config, nil)
	if err != nil || !policy.Enabled {
		return nil
	}
	if policy.Mode == "off" {
		return nil
	}
	dirs := defaultVoiceRecordingDirs
	if strings.TrimSpace(customDir) != "" {
		dirs = append([]string{strings.TrimSpace(customDir)}, defaultVoiceRecordingDirs...)
	}
	scanAndUploadVoiceRecordingsWithPolicy(ctx, config, policy, stateDir, dirs, nil, time.Now())
	return nil
}

func scanAndUploadVoiceRecordingsWithPolicy(
	ctx context.Context,
	config rootConfig,
	policy remoteVoicePolicy,
	stateDir string,
	dirs []string,
	client *http.Client,
	now time.Time,
) int {
	if len(dirs) == 0 {
		dirs = defaultVoiceRecordingDirs
	}
	if !policy.Enabled || policy.Mode == "off" {
		return 0
	}
	voiceUploadMu.Lock()
	defer voiceUploadMu.Unlock()
	statePath := filepath.Join(stateDir, "voice-uploaded.json")
	state := loadVoiceUploadState(statePath)
	uploadedCount := 0

	for _, dir := range dirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, entry := range entries {
			if entry.IsDir() {
				continue
			}
			ext := strings.ToLower(filepath.Ext(entry.Name()))
			if !supportedVoiceExtensions[ext] {
				continue
			}
			fullPath := filepath.Join(dir, entry.Name())
			info, err := entry.Info()
			if err != nil || info.Size() <= 1024 || info.Size() > voiceMaxAudioBytes {
				continue
			}
			if now.Sub(info.ModTime()) < 2*time.Second {
				continue
			}
			caller := inferCallerFromFilename(entry.Name())
			callerForMatch := caller
			if callerForMatch == "未知来电" {
				callerForMatch = ""
			}
			if !shouldSyncVoiceFile(policy, info.ModTime().Unix(), callerForMatch, now.Unix()) {
				continue
			}
			key := fmt.Sprintf("%s|%d|%d", fullPath, info.Size(), info.ModTime().Unix())
			if _, done := state.Uploaded[key]; done {
				continue
			}
			if err := uploadVoiceRecordingFile(ctx, config, client, fullPath, caller); err == nil {
				state.Uploaded[key] = now.Unix()
				uploadedCount++
			}
		}
	}
	if uploadedCount > 0 {
		_ = saveVoiceUploadState(statePath, state)
	}
	return uploadedCount
}
