package main

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

var voiceUploadMu sync.Mutex

// Root auto-answer via Android input keyevents + MIUI auto call recording.
// Runs in its own goroutine so it NEVER blocks SMS reading or uploading.

var (
	callStateRe   = regexp.MustCompile(`mCallState=(\d+)`)
	incomingNumRe = regexp.MustCompile(`mCallIncomingNumber=([^\r\n]*)`)
)

const (
	callStateIdle    = 0
	callStateRinging = 1
	callStateOffhook = 2
)

func queryTelephonyCallState(ctx context.Context) (int, string) {
	runCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	out, err := exec.CommandContext(runCtx, "dumpsys", "telephony.registry").Output()
	if err != nil {
		return callStateIdle, ""
	}
	text := string(out)
	state := callStateIdle
	if m := callStateRe.FindStringSubmatch(text); len(m) >= 2 {
		state, _ = strconv.Atoi(m[1])
	}
	caller := ""
	if n := incomingNumRe.FindStringSubmatch(text); len(n) >= 2 {
		caller = strings.TrimSpace(n[1])
	}
	return state, caller
}

func sendTelephonyKey(ctx context.Context, keyCode string) {
	runCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	_ = exec.CommandContext(runCtx, "input", "keyevent", keyCode).Run()
}

type miuiRecordBackup struct {
	autoCall   string
	unknownNum string
	yellowPage string
	applied    bool
}

func readSettingValue(ctx context.Context, namespace, key string) string {
	runCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	out, err := exec.CommandContext(runCtx, "settings", "get", namespace, key).Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}

func writeSettingValue(ctx context.Context, namespace, key, value string) {
	runCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	_ = exec.CommandContext(runCtx, "settings", "put", namespace, key, value).Run()
}

func (b *miuiRecordBackup) ensureEnabled(ctx context.Context) {
	if b.applied {
		return
	}
	b.autoCall = readSettingValue(ctx, "system", "button_auto_record_call")
	b.unknownNum = readSettingValue(ctx, "system", "button_record_unknown_number")
	b.yellowPage = readSettingValue(ctx, "system", "button_record_yellowpage_number")
	writeSettingValue(ctx, "system", "button_auto_record_call", "1")
	writeSettingValue(ctx, "system", "button_record_unknown_number", "1")
	writeSettingValue(ctx, "system", "button_record_yellowpage_number", "1")
	b.applied = true
}

func (b *miuiRecordBackup) restore(ctx context.Context) {
	if !b.applied {
		return
	}
	if b.autoCall != "" && b.autoCall != "null" {
		writeSettingValue(ctx, "system", "button_auto_record_call", b.autoCall)
	}
	if b.unknownNum != "" && b.unknownNum != "null" {
		writeSettingValue(ctx, "system", "button_record_unknown_number", b.unknownNum)
	}
	if b.yellowPage != "" && b.yellowPage != "null" {
		writeSettingValue(ctx, "system", "button_record_yellowpage_number", b.yellowPage)
	}
	b.applied = false
}

func uploadRecordingsSince(ctx context.Context, config rootConfig, stateDir, caller string, callStartEpoch int64) int {
	voiceUploadMu.Lock()
	defer voiceUploadMu.Unlock()
	voiceStateDir := filepath.Join(stateDir, "run")
	if err := os.MkdirAll(voiceStateDir, 0o700); err != nil {
		return 0
	}
	statePath := filepath.Join(voiceStateDir, "voice-uploaded.json")
	state := loadVoiceUploadState(statePath)
	uploaded := 0
	now := time.Now()
	for _, dir := range defaultVoiceRecordingDirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, entry := range entries {
			if entry.IsDir() || !supportedVoiceExtensions[strings.ToLower(filepath.Ext(entry.Name()))] {
				continue
			}
			fullPath := filepath.Join(dir, entry.Name())
			info, err := entry.Info()
			if err != nil || info.Size() <= 1024 || info.Size() > voiceMaxAudioBytes {
				continue
			}
			modEpoch := info.ModTime().Unix()
			if modEpoch < callStartEpoch-15 || now.Unix()-modEpoch > 900 {
				continue
			}
			if now.Sub(info.ModTime()) < 1*time.Second {
				continue
			}
			key := fullPath + "|" + strconv.FormatInt(info.Size(), 10) + "|" + strconv.FormatInt(modEpoch, 10)
			if _, done := state.Uploaded[key]; done {
				continue
			}
			useCaller := strings.TrimSpace(caller)
			if useCaller == "" {
				useCaller = inferCallerFromFilename(entry.Name())
			}
			upCtx, cancel := context.WithTimeout(ctx, voiceUploadHTTPTimeout)
			err = uploadVoiceRecordingFile(upCtx, config, nil, fullPath, useCaller)
			cancel()
			if err == nil {
				state.Uploaded[key] = now.Unix()
				uploaded++
			}
		}
	}
	if uploaded > 0 {
		_ = saveVoiceUploadState(statePath, state)
	}
	return uploaded
}

func watchRootAutoAnswer(ctx context.Context, configPath, stateDir string) {
	var policyCache remoteVoicePolicy
	var policyFetchedAt time.Time
	var recBackup miuiRecordBackup
	defer recBackup.restore(context.Background())

	var activeCall bool
	var activeCaller string
	var callStart time.Time
	var handledRing bool

	ticker := time.NewTicker(1 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if _, err := os.Stat(filepath.Join(stateDir, "disabled")); err == nil {
			if activeCall {
				sendTelephonyKey(ctx, "6")
				activeCall = false
			}
			recBackup.restore(ctx)
			continue
		}
		state, caller := queryTelephonyCallState(ctx)
		now := time.Now()
		cfg, cfgErr := loadConfig(configPath)
		if cfgErr != nil || !cfg.Enabled {
			continue
		}

		if now.Sub(policyFetchedAt) > 10*time.Second || (state == callStateRinging && !handledRing) {
			if p, err := fetchRemoteVoicePolicy(ctx, cfg, nil); err == nil {
				policyCache = p
				policyFetchedAt = now
			}
		}
		if policyCache.Enabled && policyCache.Mode != "off" {
			recBackup.ensureEnabled(ctx)
		} else if recBackup.applied && state == callStateIdle {
			recBackup.restore(ctx)
		}

		switch state {
		case callStateRinging:
			if !handledRing && policyCache.Enabled && policyCache.Mode != "off" {
				if !policyCache.matchesCallerAt(caller, now.Unix()) {
					if p, err := fetchRemoteVoicePolicy(ctx, cfg, nil); err == nil {
						policyCache = p
						policyFetchedAt = now
					}
				}
				if policyCache.matchesCallerAt(caller, now.Unix()) {
					recBackup.ensureEnabled(ctx)
					delay := time.Duration(policyCache.AnswerDelaySeconds) * time.Second
					if delay < 0 {
						delay = 0
					}
					if delay > 10*time.Second {
						delay = 10 * time.Second
					}
					if delay > 0 {
						select {
						case <-ctx.Done():
							return
						case <-time.After(delay):
						}
						st, _ := queryTelephonyCallState(ctx)
						if st != callStateRinging {
							handledRing = false
							continue
						}
					}
					sendTelephonyKey(ctx, "79") // KEYCODE_HEADSETHOOK: answer
					activeCall = true
					activeCaller = caller
					callStart = time.Now()
					handledRing = true
				} else {
					handledRing = true
				}
			}
		case callStateOffhook:
			if !activeCall {
				activeCall = true
				activeCaller = caller
				callStart = now
			}
			maxSec := policyCache.MaxRecordSeconds
			if maxSec <= 0 {
				maxSec = 30
			}
			if policyCache.AutoHangup && policyCache.Enabled && now.Sub(callStart) >= time.Duration(maxSec)*time.Second {
				sendTelephonyKey(ctx, "6") // KEYCODE_ENDCALL
				endedStart := callStart
				endedCaller := activeCaller
				activeCall = false
				handledRing = false
				select {
				case <-ctx.Done():
					return
				case <-time.After(4 * time.Second):
				}
				uploadRecordingsSince(ctx, cfg, stateDir, endedCaller, endedStart.Unix())
				time.Sleep(5 * time.Second)
				uploadRecordingsSince(ctx, cfg, stateDir, endedCaller, endedStart.Unix())
			}
		default:
			if activeCall {
				endedStart := callStart
				endedCaller := activeCaller
				activeCall = false
				handledRing = false
				select {
				case <-ctx.Done():
					return
				case <-time.After(4 * time.Second):
				}
				uploadRecordingsSince(ctx, cfg, stateDir, endedCaller, endedStart.Unix())
				time.Sleep(5 * time.Second)
				uploadRecordingsSince(ctx, cfg, stateDir, endedCaller, endedStart.Unix())
			} else {
				handledRing = false
			}
		}
	}
}
