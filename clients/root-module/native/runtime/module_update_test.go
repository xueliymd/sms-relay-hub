package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func TestModuleUpdateCheckDownloadVerifyAndInstall(t *testing.T) {
	tmp := t.TempDir()
	propPath := filepath.Join(tmp, "module.prop")
	if err := os.WriteFile(propPath, []byte("id=sms-relay-root\nversion=0.3.11\nversionCode=23\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	fakeZip := []byte("PK\x03\x04fake-root-module-zip-payload-0.3.13")
	sum := sha256.Sum256(fakeZip)
	expectedSHA := hex.EncodeToString(sum[:])

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/releases/root/latest":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"update_available": true,
				"release": map[string]any{
					"version_code": 25,
					"version_name": "0.3.13",
					"published_at": "2026-12-23T08:00:00Z",
					"notes":        "Root module auto update",
					"size_bytes":   len(fakeZip),
					"sha256":       expectedSHA,
					"download_url": "/assets/releases/root/25/sms-relay-root-module-0.3.13.zip",
				},
			})
		case "/assets/releases/root/25/sms-relay-root-module-0.3.13.zip":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(fakeZip)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	if err := syncModuleUpdateJSON(propPath, srv.URL); err != nil {
		t.Fatal(err)
	}
	propRaw, _ := os.ReadFile(propPath)
	if !strings.Contains(string(propRaw), "updateJson="+srv.URL+"/api/v1/releases/root/update.json") {
		t.Fatalf("expected updateJson in module.prop, got: %s", string(propRaw))
	}

	check, err := checkRootModuleUpdate(context.Background(), srv.URL, propPath, srv.Client())
	if err != nil {
		t.Fatal(err)
	}
	if !check.UpdateAvailable || check.CurrentVersionCode != 23 || check.Release == nil || check.Release.VersionName != "0.3.13" {
		t.Fatalf("unexpected check result: %+v", check)
	}

	var flashedPath string
	installRes, err := downloadAndInstallRootModuleUpdate(
		context.Background(),
		srv.URL,
		tmp,
		propPath,
		srv.Client(),
		func(_ context.Context, zipPath string) (string, error) {
			flashedPath = zipPath
			return "ksud", nil
		},
	)
	if err != nil {
		t.Fatal(err)
	}
	if !installRes.Installed || installRes.Installer != "ksud" || flashedPath == "" {
		t.Fatalf("expected ksud install, got %+v", installRes)
	}
	if _, err := os.Stat(flashedPath); err != nil {
		t.Fatalf("downloaded zip missing: %v", err)
	}
}

type recordedFlashCall struct {
	bin  string
	args []string
}

func TestModuleFlashCandidateCoverage(t *testing.T) {
	zipPath := "/data/local/tmp/update.zip"
	byName := map[string][]string{}
	for _, c := range moduleFlashCandidates(zipPath) {
		if _, exists := byName[c.name]; exists {
			t.Fatalf("duplicate candidate %q", c.name)
		}
		byName[c.name] = c.args
	}
	want := map[string][]string{
		"/data/adb/apd":           {"module", "install", zipPath},
		"/data/adb/ap/bin/apd":    {"module", "install", zipPath},
		"apd":                     {"module", "install", zipPath},
		"/data/adb/ksud":          {"module", "install", zipPath},
		"/data/adb/ksu/bin/ksud":  {"module", "install", zipPath},
		"ksud":                    {"module", "install", zipPath},
		"magisk":                  {"--install-module", zipPath},
		"/data/adb/magisk/magisk": {"--install-module", zipPath},
		"/sbin/magisk":            {"--install-module", zipPath},
		"/debug_ramdisk/magisk":   {"--install-module", zipPath},
	}
	for name, wantArgs := range want {
		gotArgs, ok := byName[name]
		if !ok || !reflect.DeepEqual(gotArgs, wantArgs) {
			t.Fatalf("candidate %q args=%v want=%v (present=%v)", name, gotArgs, wantArgs, ok)
		}
	}
}

func TestDefaultFlashModuleZipTriesNextCandidateOnFailure(t *testing.T) {
	zipPath := "/data/local/tmp/module with spaces.zip"
	existingFile := filepath.Join(t.TempDir(), "cli")
	if err := os.WriteFile(existingFile, []byte("binary"), 0o700); err != nil {
		t.Fatal(err)
	}
	fileInfo, err := os.Stat(existingFile)
	if err != nil {
		t.Fatal(err)
	}

	var calls []recordedFlashCall
	installer, err := defaultFlashModuleZipWithDeps(context.Background(), zipPath, moduleFlashDeps{
		stat: func(path string) (os.FileInfo, error) {
			switch path {
			case "/data/adb/apd", "/data/adb/ksud":
				return fileInfo, nil
			default:
				return nil, os.ErrNotExist
			}
		},
		lookPath: func(name string) (string, error) {
			return "", errors.New("not in PATH")
		},
		run: func(_ context.Context, bin string, args ...string) ([]byte, error) {
			calls = append(calls, recordedFlashCall{bin: bin, args: append([]string(nil), args...)})
			if bin == "/data/adb/apd" {
				return []byte("apatch install rejected"), errors.New("exit status 1")
			}
			if bin == "/data/adb/ksud" {
				return []byte("installed"), nil
			}
			return nil, errors.New("unexpected binary " + bin)
		},
	})
	if err != nil || installer != "ksud" {
		t.Fatalf("expected fallback to ksud success, installer=%q err=%v", installer, err)
	}
	if len(calls) != 2 ||
		calls[0].bin != "/data/adb/apd" ||
		!reflect.DeepEqual(calls[0].args, []string{"module", "install", zipPath}) ||
		calls[1].bin != "/data/adb/ksud" ||
		!reflect.DeepEqual(calls[1].args, []string{"module", "install", zipPath}) {
		t.Fatalf("unexpected calls: %+v", calls)
	}
}

func TestDefaultFlashModuleZipExplicitAPatchAndMagiskPaths(t *testing.T) {
	zipPath := "/data/local/tmp/m.zip"
	existingFile := filepath.Join(t.TempDir(), "cli")
	if err := os.WriteFile(existingFile, []byte("binary"), 0o700); err != nil {
		t.Fatal(err)
	}
	fileInfo, err := os.Stat(existingFile)
	if err != nil {
		t.Fatal(err)
	}

	t.Run("apatch_apd_args", func(t *testing.T) {
		var calls []recordedFlashCall
		installer, err := defaultFlashModuleZipWithDeps(context.Background(), zipPath, moduleFlashDeps{
			stat: func(path string) (os.FileInfo, error) {
				if path == "/data/adb/apd" {
					return fileInfo, nil
				}
				return nil, os.ErrNotExist
			},
			lookPath: func(string) (string, error) { return "", errors.New("PATH empty") },
			run: func(_ context.Context, bin string, args ...string) ([]byte, error) {
				calls = append(calls, recordedFlashCall{bin: bin, args: append([]string(nil), args...)})
				return []byte("ok"), nil
			},
		})
		if err != nil || installer != "apd" || len(calls) != 1 {
			t.Fatalf("installer=%q err=%v calls=%+v", installer, err, calls)
		}
		if calls[0].bin != "/data/adb/apd" || !reflect.DeepEqual(calls[0].args, []string{"module", "install", zipPath}) {
			t.Fatalf("unexpected apd invocation: %+v", calls[0])
		}
	})

	t.Run("magisk_explicit_path_when_not_in_path", func(t *testing.T) {
		var calls []recordedFlashCall
		installer, err := defaultFlashModuleZipWithDeps(context.Background(), zipPath, moduleFlashDeps{
			stat: func(path string) (os.FileInfo, error) {
				if path == "/data/adb/magisk/magisk" {
					return fileInfo, nil
				}
				return nil, os.ErrNotExist
			},
			lookPath: func(name string) (string, error) {
				return "", errors.New("magisk not in PATH")
			},
			run: func(_ context.Context, bin string, args ...string) ([]byte, error) {
				calls = append(calls, recordedFlashCall{bin: bin, args: append([]string(nil), args...)})
				return []byte("ok"), nil
			},
		})
		if err != nil || installer != "magisk" || len(calls) != 1 {
			t.Fatalf("installer=%q err=%v calls=%+v", installer, err, calls)
		}
		if calls[0].bin != "/data/adb/magisk/magisk" || !reflect.DeepEqual(calls[0].args, []string{"--install-module", zipPath}) {
			t.Fatalf("unexpected magisk invocation: %+v", calls[0])
		}
	})

	t.Run("all_candidates_fail_returns_aggregate_error", func(t *testing.T) {
		calls := 0
		installer, err := defaultFlashModuleZipWithDeps(context.Background(), zipPath, moduleFlashDeps{
			stat: func(path string) (os.FileInfo, error) {
				if path == "/data/adb/apd" || path == "/data/adb/ksud" {
					return fileInfo, nil
				}
				return nil, os.ErrNotExist
			},
			lookPath: func(string) (string, error) { return "", errors.New("not found") },
			run: func(context.Context, string, ...string) ([]byte, error) {
				calls++
				return []byte("failure-output"), errors.New("exit status 11")
			},
		})
		if err == nil || installer != "" || calls != 2 {
			t.Fatalf("expected aggregate failure after 2 attempts, calls=%d installer=%q err=%v", calls, installer, err)
		}
		if !strings.Contains(err.Error(), "all_module_flash_candidates_failed") ||
			!strings.Contains(err.Error(), "/data/adb/apd") ||
			!strings.Contains(err.Error(), "/data/adb/ksud") ||
			!strings.Contains(err.Error(), "failure-output") {
			t.Fatalf("aggregate error missing details: %v", err)
		}
	})
}

func TestLookPathWithAndroidDirsSkipsDirectoriesAndUsesPATH(t *testing.T) {
	dir1 := t.TempDir()
	dir2 := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir1, "magisk"), 0o755); err != nil {
		t.Fatal(err)
	}
	wantBin := filepath.Join(dir2, "magisk")
	if err := os.WriteFile(wantBin, []byte("fake magisk"), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir1+string(os.PathListSeparator)+dir2)
	got, err := lookPathWithAndroidDirs("magisk")
	if err != nil || got != wantBin {
		t.Fatalf("lookPathWithAndroidDirs got=%q err=%v want=%q", got, err, wantBin)
	}
	t.Setenv("PATH", t.TempDir())
	if got, err := lookPathWithAndroidDirs("definitely-missing-root-cli"); err == nil {
		t.Fatalf("expected missing lookup error, got %q", got)
	}
}

func newModuleUpdateFixtureServer(t *testing.T, fakeZip []byte, advertisedSize int64) *httptest.Server {
	t.Helper()
	sum := sha256.Sum256(fakeZip)
	expectedSHA := hex.EncodeToString(sum[:])
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/releases/root/latest":
			_ = json.NewEncoder(w).Encode(map[string]any{
				"update_available": true,
				"release": map[string]any{
					"version_code": 25,
					"version_name": "0.3.13",
					"size_bytes":   advertisedSize,
					"sha256":       expectedSHA,
					"download_url": "/assets/releases/root/25/module.zip",
				},
			})
		case "/assets/releases/root/25/module.zip":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(fakeZip)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
}

func TestModuleUpdateSizeMismatchCleansTmpAndSkipsFlash(t *testing.T) {
	fakeZip := []byte("PK\x03\x04size-mismatch-fixture")
	srv := newModuleUpdateFixtureServer(t, fakeZip, int64(len(fakeZip))+10)
	defer srv.Close()
	stateDir := t.TempDir()
	flashed := false
	res, err := downloadAndInstallRootModuleUpdate(
		context.Background(), srv.URL, stateDir, "", srv.Client(),
		func(context.Context, string) (string, error) {
			flashed = true
			return "apd", nil
		},
	)
	if err == nil || !strings.Contains(err.Error(), "download_size_mismatch") {
		t.Fatalf("expected download_size_mismatch error, got res=%+v err=%v", res, err)
	}
	if flashed || res.Installed {
		t.Fatal("flasher must not run when size mismatches")
	}
	entries, readErr := os.ReadDir(filepath.Join(stateDir, "updates"))
	if readErr != nil {
		t.Fatal(readErr)
	}
	if len(entries) != 0 {
		t.Fatalf("expected empty updates dir after size mismatch, got %v", entries)
	}
}

func TestModuleUpdateFlashFailureReturnsErrorAndKeepsManualZip(t *testing.T) {
	fakeZip := []byte("PK\x03\x04flash-failure-fixture")
	srv := newModuleUpdateFixtureServer(t, fakeZip, int64(len(fakeZip)))
	defer srv.Close()
	stateDir := t.TempDir()

	res, err := downloadAndInstallRootModuleUpdate(
		context.Background(), srv.URL, stateDir, "", srv.Client(),
		func(context.Context, string) (string, error) {
			return "apd", errors.New("manager CLI rejected install (exit 12)")
		},
	)
	if err == nil {
		t.Fatalf("expected non-nil error on flash failure, got res=%+v", res)
	}
	if res.Installed || !strings.Contains(err.Error(), "manager CLI rejected install") || !strings.Contains(err.Error(), res.DownloadedPath) {
		t.Fatalf("error must include flash reason and manual zip path: res=%+v err=%v", res, err)
	}
	if !strings.Contains(res.Message, res.DownloadedPath) || res.Error != err.Error() {
		t.Fatalf("result message/error incomplete: %+v", res)
	}
	if _, statErr := os.Stat(res.DownloadedPath); statErr != nil {
		t.Fatalf("downloaded zip must be kept for manual flash: %v", statErr)
	}
}

func TestWebConsoleModuleUpdateInstallFailureIsNotSilentSuccess(t *testing.T) {
	stateDir := t.TempDir()
	configPath := filepath.Join(stateDir, "config.json")
	cfg := writeWebConsoleTestConfig(t, configPath)
	cfg.BaseURL = "https://relay.example"
	if err := writeConfigAtomic(configPath, cfg); err != nil {
		t.Fatal(err)
	}
	handler := newWebConsoleHandler(configPath, stateDir, "session-token", "127.0.0.1:35000")

	manualZip := filepath.Join(stateDir, "updates", "sms-relay-root-module-0.3.13.zip")
	failureMessage := "已下载并校验（保存在 " + manualZip + "），请手动刷入"
	handler.installModuleUpdate = func(context.Context, string, string) (moduleUpdateInstallResult, error) {
		msg := "module_flash_failed: boom；" + failureMessage
		return moduleUpdateInstallResult{
			Installed:      false,
			DownloadedPath: manualZip,
			VersionName:    "0.3.13",
			Message:        failureMessage,
			Error:          msg,
		}, errors.New(msg)
	}

	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, authorizedConsoleRequest(http.MethodPost, "/api/module-update/install", "session-token", nil))
	if rec.Code != http.StatusBadGateway {
		t.Fatalf("status=%d want=%d body=%s", rec.Code, http.StatusBadGateway, rec.Body.String())
	}
	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	errText, _ := body["error"].(string)
	if body["installed"] != false || !strings.Contains(errText, "boom") || !strings.Contains(errText, manualZip) {
		t.Fatalf("unexpected failure JSON: %v", body)
	}
	if body["downloaded_path"] != manualZip {
		t.Fatalf("downloaded_path missing in failure JSON: %v", body)
	}

	handler.installModuleUpdate = func(context.Context, string, string) (moduleUpdateInstallResult, error) {
		return moduleUpdateInstallResult{Installed: true, Installer: "apd", DownloadedPath: manualZip, Message: "ok"}, nil
	}
	recOK := httptest.NewRecorder()
	handler.ServeHTTP(recOK, authorizedConsoleRequest(http.MethodPost, "/api/module-update/install", "session-token", nil))
	if recOK.Code != http.StatusOK || !strings.Contains(recOK.Body.String(), `"installed":true`) {
		t.Fatalf("expected 200 installed=true, got status=%d body=%s", recOK.Code, recOK.Body.String())
	}
}
