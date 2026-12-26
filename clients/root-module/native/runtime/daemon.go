package main

import (
	"bytes"
	"context"
	crand "crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

// Pure-Go resident daemon replacing the shell polling loop.
// Idle blocks on kernel inotify events / timer; no sleep-poll loops, no fork/exec
// per wakeup, and never writes kernel power lock files.

var errAlreadyRunning = errors.New("already_running")

const (
	daemonCommandInterval = 20 * time.Second
	daemonVoiceInterval   = 5 * time.Minute
	daemonIdleFallback    = 10 * time.Minute
)

type daemonOptions struct {
	configPath     string
	stateDir       string
	serviceMark    string
	httpClient     *http.Client
	disableInotify bool
}

type daemonRunner struct {
	opts      daemonOptions
	runDir    string
	spoolDir  string
	lastCmd   time.Time
	lastVoice time.Time
}

func parseDaemonOptions(args []string) (daemonOptions, error) {
	opts := daemonOptions{
		configPath: "/data/adb/sms-relay/config.json",
		stateDir:   "/data/adb/sms-relay",
	}
	for i := 0; i < len(args); i++ {
		if i+1 >= len(args) {
			return opts, fmt.Errorf("missing daemon option value")
		}
		flag, val := args[i], args[i+1]
		i++
		switch flag {
		case "--config":
			opts.configPath = val
		case "--state-dir":
			opts.stateDir = val
		case "--service-marker":
			opts.serviceMark = val
		default:
			return opts, fmt.Errorf("unknown daemon option: %s", flag)
		}
	}
	if opts.httpClient == nil {
		opts.httpClient = newAndroidHTTPClient(15 * time.Second)
	}
	return opts, nil
}

func runDaemon(ctx context.Context, opts daemonOptions) error {
	if opts.httpClient == nil {
		opts.httpClient = newAndroidHTTPClient(15 * time.Second)
	}
	stateDir := opts.stateDir
	runDir := filepath.Join(stateDir, "run")
	spoolDir := filepath.Join(stateDir, "spool")
	for _, dir := range []string{stateDir, runDir, spoolDir, filepath.Join(stateDir, "reader")} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return err
		}
	}
	lockPath := os.Getenv("SMS_RELAY_LOCK_FILE")
	if lockPath == "" {
		lockPath = "/data/adb/sms-relay.worker.lock"
		if !strings.HasPrefix(stateDir, "/data/adb/sms-relay") {
			lockPath = filepath.Join(stateDir, "daemon.lock")
		}
	}
	lockFile, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	defer lockFile.Close()
	if err := lockDaemonFile(lockFile); err != nil {
		return errAlreadyRunning
	}

	pidPath := filepath.Join(runDir, "worker.pid")
	if err := os.WriteFile(pidPath, []byte(strconv.Itoa(os.Getpid())+"\n"), 0o600); err != nil {
		return err
	}
	defer func() {
		if raw, readErr := os.ReadFile(pidPath); readErr == nil && strings.TrimSpace(string(raw)) == strconv.Itoa(os.Getpid()) {
			_ = os.Remove(pidPath)
		}
	}()

	d := &daemonRunner{opts: opts, runDir: runDir, spoolDir: spoolDir}
	if _, statErr := os.Stat(filepath.Join(stateDir, "disabled")); statErr == nil {
		d.writeStatus("disabled", "")
		return nil
	}
	d.writeStatus("running", "")

	ctxCancel, cancel := context.WithCancel(ctx)
	defer cancel()
	wakeCh := make(chan struct{}, 16)
	sigCh := make(chan os.Signal, 16)
	signal.Notify(sigCh, daemonSigUSR1, daemonSigTERM, daemonSigINT, daemonSigHUP)
	defer signal.Stop(sigCh)

	go func() {
		for {
			select {
			case <-ctxCancel.Done():
				return
			case s := <-sigCh:
				switch s {
				case daemonSigTERM, daemonSigINT:
					d.writeStatus("disabled", "stopped")
					cancel()
					return
				case daemonSigUSR1:
					if _, statErr := os.Stat(filepath.Join(stateDir, "disabled")); statErr == nil {
						d.writeStatus("disabled", "")
						cancel()
						return
					}
					select {
					case wakeCh <- struct{}{}:
					default:
					}
				default:
					select {
					case wakeCh <- struct{}{}:
					default:
					}
				}
			}
		}
	}()

	if !opts.disableInotify {
		if fd := initTelephonyInotify(ctxCancel); fd >= 0 {
			defer closeDaemonFd(fd)
			go watchInotifyEvents(ctxCancel, fd, wakeCh)
		}
	}

	// Root auto-answer + instant recording upload runs independently of SMS loop.
	go watchRootAutoAnswer(ctxCancel, opts.configPath, stateDir)

	d.cycle(ctxCancel)

	idleTimer := time.NewTimer(daemonIdleFallback)
	defer idleTimer.Stop()
	for {
		select {
		case <-ctxCancel.Done():
			return nil
		case <-wakeCh:
			if !idleTimer.Stop() {
				select {
				case <-idleTimer.C:
				default:
				}
			}
			select {
			case <-time.After(120 * time.Millisecond):
			case <-ctxCancel.Done():
				return nil
			}
			for {
				select {
				case <-wakeCh:
				default:
					goto drained
				}
			}
		drained:
			d.cycle(ctxCancel)
			idleTimer.Reset(daemonIdleFallback)
		case <-idleTimer.C:
			if _, statErr := os.Stat(filepath.Join(stateDir, "disabled")); statErr == nil {
				d.writeStatus("disabled", "")
				return nil
			}
			d.cycle(ctxCancel)
			idleTimer.Reset(daemonIdleFallback)
		}
	}
}

func (d *daemonRunner) writeStatus(state, detail string) {
	now := time.Now().UTC().Format("2006-01-02T15:04:05Z")
	content := fmt.Sprintf("{\"state\":\"%s\",\"detail\":\"%s\",\"updated_at\":\"%s\"}\n", state, detail, now)
	tmp := filepath.Join(d.runDir, ".status."+strconv.Itoa(os.Getpid()))
	if err := os.WriteFile(tmp, []byte(content), 0o600); err == nil {
		_ = os.Rename(tmp, filepath.Join(d.runDir, "status.json"))
	}
}

func (d *daemonRunner) cycle(ctx context.Context) {
	if _, err := os.Stat(filepath.Join(d.opts.stateDir, "disabled")); err == nil {
		d.writeStatus("disabled", "")
		return
	}
	cfg, err := loadConfig(d.opts.configPath)
	if err != nil || !cfg.Enabled {
		d.writeStatus("not_configured", "disabled_or_invalid")
		return
	}

	// Priority 1: read new SMS and upload immediately (never blocked by remote
	// command or voice housekeeping).
	opts := readOptions{
		configPath: d.opts.configPath,
		stateDir:   filepath.Join(d.opts.stateDir, "reader"),
		spoolDir:   d.spoolDir,
		userID:     cfg.AndroidUserID,
	}
	_ = runProviderRead(ctx, opts)
	uploadFailed := d.drainSpool(ctx)
	if uploadFailed {
		d.writeStatus("upload_failed", "retry_pending")
	} else {
		d.writeStatus("running", "")
	}

	// Priority 2: housekeeping runs AFTER SMS forwarding completes.
	now := time.Now()
	if now.Sub(d.lastCmd) >= daemonCommandInterval {
		d.lastCmd = now
		_ = runDeviceCommands(ctx, d.opts.configPath)
	}
	if now.Sub(d.lastVoice) >= daemonVoiceInterval {
		d.lastVoice = now
		_ = runVoiceSync(ctx, d.opts.configPath, d.runDir, "")
	}
}

func (d *daemonRunner) drainSpool(ctx context.Context) bool {
	entries, err := os.ReadDir(d.spoolDir)
	if err != nil {
		return false
	}
	var files []string
	for _, entry := range entries {
		if entry.IsDir() || strings.HasPrefix(entry.Name(), ".") || !strings.HasSuffix(entry.Name(), ".json") {
			continue
		}
		files = append(files, entry.Name())
	}
	sort.Strings(files)
	anyFailed := false
	for _, name := range files {
		select {
		case <-ctx.Done():
			return true
		default:
		}
		full := filepath.Join(d.spoolDir, name)
		key := strings.TrimSuffix(name, ".json")
		status, upErr := d.uploadOne(ctx, full, key)
		if upErr == nil && status >= 200 && status < 300 {
			_ = os.Remove(full)
			d.writeStatus("uploaded", strconv.Itoa(status))
			continue
		}
		if status == 409 || status == 422 {
			qdir := filepath.Join(d.opts.stateDir, "quarantine", "http_"+strconv.Itoa(status)+"_terminal")
			_ = os.MkdirAll(qdir, 0o700)
			if mvErr := os.Rename(full, filepath.Join(qdir, name)); mvErr != nil {
				_ = os.Remove(full)
			}
			continue
		}
		anyFailed = true
		_ = os.WriteFile(filepath.Join(d.runDir, "last_upload_error"), []byte(fmt.Sprintf("http_status=%d err=%v\n", status, upErr)), 0o600)
		break
	}
	return anyFailed
}

func (d *daemonRunner) uploadOne(ctx context.Context, bodyPath, idemKey string) (int, error) {
	cfg, err := loadConfig(d.opts.configPath)
	if err != nil || !cfg.Enabled {
		return 0, fmt.Errorf("config invalid")
	}
	body, err := os.ReadFile(bodyPath)
	if err != nil || len(body) == 0 || len(body) > 16384 {
		return 0, fmt.Errorf("body invalid")
	}
	if cfg.TransportMode == "ws" || cfg.TransportMode == "mqtt" {
		ts := strconv.FormatInt(time.Now().Unix(), 10)
		nonceRaw := make([]byte, 16)
		_, _ = crand.Read(nonceRaw)
		status, tErr := uploadTransport(ctx, d.opts.configPath, bodyPath, ts, hex.EncodeToString(nonceRaw), idemKey, cfg.TransportMode)
		if tErr == nil && status >= 200 && status < 300 {
			return status, nil
		}
		if !cfg.FallbackToHTTP {
			return status, tErr
		}
	}
	ts := strconv.FormatInt(time.Now().Unix(), 10)
	nonceRaw := make([]byte, 16)
	_, _ = crand.Read(nonceRaw)
	nonce := hex.EncodeToString(nonceRaw)
	secret, err := decodeSecret(cfg.HMACSecret)
	if err != nil {
		return 0, err
	}
	signature := sign(secret, ts, nonce, body)
	endpoint := strings.TrimRight(cfg.BaseURL, "/") + "/api/v1/ingest/messages"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Device-Id", cfg.DeviceID)
	req.Header.Set("X-Timestamp", ts)
	req.Header.Set("X-Nonce", nonce)
	req.Header.Set("X-Signature", signature)
	req.Header.Set("X-Idempotency-Key", idemKey)
	resp, err := d.opts.httpClient.Do(req)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	return resp.StatusCode, nil
}

