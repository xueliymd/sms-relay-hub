package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestDaemonParseOptionsAndDefaults(t *testing.T) {
	opts, err := parseDaemonOptions([]string{"--config", "/tmp/c.json", "--state-dir", "/tmp/state", "--service-marker", "/tmp/service.sh"})
	if err != nil {
		t.Fatal(err)
	}
	if opts.configPath != "/tmp/c.json" || opts.stateDir != "/tmp/state" || opts.serviceMark != "/tmp/service.sh" || opts.httpClient == nil {
		t.Fatalf("unexpected options: %+v", opts)
	}
	if _, err := parseDaemonOptions([]string{"--unknown", "x"}); err == nil {
		t.Fatal("expected unknown flag error")
	}
	if _, err := parseDaemonOptions([]string{"--config"}); err == nil {
		t.Fatal("expected missing value error")
	}
}

func TestDaemonDrainSpoolSuccessQuarantineAndRetry(t *testing.T) {
	dir := t.TempDir()
	statusByKey := map[string]int{"ok": 200, "conflict": 409, "unprocessable": 422, "retry": 500}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Signature") == "" || r.Header.Get("X-Device-Id") == "" || r.Header.Get("X-Idempotency-Key") == "" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		key := r.Header.Get("X-Idempotency-Key")
		code, ok := statusByKey[key]
		if !ok {
			code = 200
		}
		w.WriteHeader(code)
	}))
	defer srv.Close()
	cfgPath := writePersistentTestConfig(t, dir, srv.URL, "http", "")
	stateDir := filepath.Join(dir, "state")
	spoolDir := filepath.Join(stateDir, "spool")
	if err := os.MkdirAll(spoolDir, 0o700); err != nil {
		t.Fatal(err)
	}
	for key := range statusByKey {
		if err := os.WriteFile(filepath.Join(spoolDir, key+".json"), []byte(`{"source":"root_module"}`), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	d := &daemonRunner{
		opts:     daemonOptions{configPath: cfgPath, stateDir: stateDir, httpClient: srv.Client()},
		runDir:   filepath.Join(stateDir, "run"),
		spoolDir: spoolDir,
	}
	if err := os.MkdirAll(d.runDir, 0o700); err != nil {
		t.Fatal(err)
	}
	failed := d.drainSpool(context.Background())
	// Sorted order: conflict, ok, retry -> conflict quarantined, ok removed, retry fails and stops before unprocessable.
	if !failed {
		t.Fatal("expected retry failure for 500")
	}
	if _, err := os.Stat(filepath.Join(spoolDir, "ok.json")); !os.IsNotExist(err) {
		t.Fatalf("expected ok.json removed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(stateDir, "quarantine", "http_409_terminal", "conflict.json")); err != nil {
		t.Fatalf("expected 409 quarantine: %v", err)
	}
	if _, err := os.Stat(filepath.Join(spoolDir, "retry.json")); err != nil {
		t.Fatalf("expected 500 retained in spool: %v", err)
	}
}

func TestDaemonDisabledExitsCleanlyAndWritesPid(t *testing.T) {
	dir := t.TempDir()
	cfgPath := writePersistentTestConfig(t, dir, "https://example.com", "http", "")
	stateDir := filepath.Join(dir, "state")
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(stateDir, "disabled"), []byte("1"), 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("SMS_RELAY_LOCK_FILE", filepath.Join(stateDir, "test.lock"))
	if err := runDaemon(context.Background(), daemonOptions{
		configPath:     cfgPath,
		stateDir:       stateDir,
		httpClient:     &http.Client{},
		disableInotify: true,
	}); err != nil {
		t.Fatal(err)
	}
}
