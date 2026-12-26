package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const (
	defaultModulePropPath   = "/data/adb/modules/sms-relay-root/module.prop"
	moduleUpdateMaxZipBytes = 64 * 1024 * 1024
)

type installedModuleVersion struct {
	Version     string `json:"version"`
	VersionCode int64  `json:"version_code"`
}

type remoteRootRelease struct {
	VersionCode int64  `json:"version_code"`
	VersionName string `json:"version_name"`
	PublishedAt string `json:"published_at"`
	Notes       string `json:"notes"`
	SizeBytes   int64  `json:"size_bytes"`
	SHA256      string `json:"sha256"`
	DownloadURL string `json:"download_url"`
}

type moduleUpdateCheckResult struct {
	CurrentVersion     string             `json:"current_version"`
	CurrentVersionCode int64              `json:"current_version_code"`
	UpdateAvailable    bool               `json:"update_available"`
	Release            *remoteRootRelease `json:"release,omitempty"`
}

type moduleUpdateInstallResult struct {
	Installed      bool   `json:"installed"`
	ActiveNow      bool   `json:"active_now"`
	RebootRequired bool   `json:"reboot_required"`
	Installer      string `json:"installer,omitempty"`
	DownloadedPath string `json:"downloaded_path"`
	VersionName    string `json:"version_name"`
	VersionCode    int64  `json:"version_code"`
	SHA256         string `json:"sha256"`
	Message        string `json:"message"`
	Error          string `json:"error,omitempty"`
}

func readInstalledModuleVersion(propPath string) installedModuleVersion {
	if propPath == "" {
		propPath = defaultModulePropPath
	}
	raw, err := os.ReadFile(propPath)
	if err != nil {
		return installedModuleVersion{Version: "unknown", VersionCode: 0}
	}
	result := installedModuleVersion{Version: "unknown", VersionCode: 0}
	for _, line := range strings.Split(string(raw), "\n") {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "version=") {
			result.Version = strings.TrimSpace(strings.TrimPrefix(line, "version="))
		} else if strings.HasPrefix(line, "versionCode=") {
			if parsed, err := strconv.ParseInt(strings.TrimSpace(strings.TrimPrefix(line, "versionCode=")), 10, 64); err == nil {
				result.VersionCode = parsed
			}
		}
	}
	return result
}

// syncModuleUpdateJSON writes/updates updateJson= inside module.prop so Magisk,
// KernelSU, and APatch managers natively display one-tap module updates.
func syncModuleUpdateJSON(propPath string, baseURL string) error {
	if propPath == "" {
		propPath = defaultModulePropPath
	}
	trimmed := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if trimmed == "" {
		return nil
	}
	raw, err := os.ReadFile(propPath)
	if err != nil {
		return err
	}
	updateLine := "updateJson=" + trimmed + "/api/v1/releases/root/update.json"
	lines := strings.Split(strings.ReplaceAll(string(raw), "\r\n", "\n"), "\n")
	replaced := false
	out := make([]string, 0, len(lines)+1)
	for _, line := range lines {
		if strings.HasPrefix(strings.TrimSpace(line), "updateJson=") {
			out = append(out, updateLine)
			replaced = true
		} else if line != "" {
			out = append(out, line)
		}
	}
	if !replaced {
		out = append(out, updateLine)
	}
	return os.WriteFile(propPath, []byte(strings.Join(out, "\n")+"\n"), 0o644)
}

func checkRootModuleUpdate(
	ctx context.Context,
	baseURL string,
	propPath string,
	client *http.Client,
) (moduleUpdateCheckResult, error) {
	trimmed := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if trimmed == "" {
		return moduleUpdateCheckResult{}, fmt.Errorf("base_url_missing")
	}
	installed := readInstalledModuleVersion(propPath)
	if client == nil {
		client = newAndroidHTTPClient(15 * time.Second)
	}
	endpoint := fmt.Sprintf("%s/api/v1/releases/root/latest?channel=stable&current_version_code=%d", trimmed, installed.VersionCode)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return moduleUpdateCheckResult{}, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return moduleUpdateCheckResult{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return moduleUpdateCheckResult{}, fmt.Errorf("update_check_http_%d", resp.StatusCode)
	}
	var payload struct {
		UpdateAvailable bool               `json:"update_available"`
		Release         *remoteRootRelease `json:"release"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 32*1024)).Decode(&payload); err != nil {
		return moduleUpdateCheckResult{}, err
	}
	return moduleUpdateCheckResult{
		CurrentVersion:     installed.Version,
		CurrentVersionCode: installed.VersionCode,
		UpdateAvailable:    payload.UpdateAvailable,
		Release:            payload.Release,
	}, nil
}

type moduleFlashRunner func(ctx context.Context, zipPath string) (string, error)

type moduleFlashCandidate struct {
	name string
	args []string
}

type resolvedModuleFlashCandidate struct {
	label string
	bin   string
	args  []string
}

type moduleFlashDeps struct {
	stat     func(string) (os.FileInfo, error)
	lookPath func(string) (string, error)
	run      func(context.Context, string, ...string) ([]byte, error)
}

var androidModuleCLISearchDirs = []string{
	"/data/adb/ap/bin",
	"/data/adb/ksu/bin",
	"/data/adb/magisk",
	"/sbin",
	"/debug_ramdisk",
	"/system/bin",
}

func moduleFlashCandidates(zipPath string) []moduleFlashCandidate {
	apArgs := []string{"module", "install", zipPath}
	ksuArgs := []string{"module", "install", zipPath}
	magiskArgs := []string{"--install-module", zipPath}
	return []moduleFlashCandidate{
		{"/data/adb/apd", apArgs},
		{"/data/adb/ap/bin/apd", apArgs},
		{"apd", apArgs},
		{"/data/adb/ksud", ksuArgs},
		{"/data/adb/ksu/bin/ksud", ksuArgs},
		{"ksud", ksuArgs},
		{"magisk", magiskArgs},
		{"/data/adb/magisk/magisk", magiskArgs},
		{"/sbin/magisk", magiskArgs},
		{"/debug_ramdisk/magisk", magiskArgs},
	}
}

func lookPathWithAndroidDirs(file string) (string, error) {
	dirs := filepath.SplitList(os.Getenv("PATH"))
	dirs = append(dirs, androidModuleCLISearchDirs...)
	return lookPathInDirs(file, dirs)
}

func lookPathInDirs(file string, dirs []string) (string, error) {
	for _, dir := range dirs {
		if strings.TrimSpace(dir) == "" {
			continue
		}
		candidate := filepath.Join(dir, file)
		info, err := os.Stat(candidate)
		if err == nil && info != nil && !info.IsDir() {
			return candidate, nil
		}
	}
	return "", fmt.Errorf("executable %q not found in PATH or Android root CLI directories", file)
}

func isExplicitModuleCLIPath(name string) bool {
	return strings.HasPrefix(name, "/") ||
		strings.Contains(name, "/") ||
		strings.Contains(name, `\`) ||
		filepath.IsAbs(name)
}

func resolveModuleFlashCandidates(candidates []moduleFlashCandidate, deps moduleFlashDeps) []resolvedModuleFlashCandidate {
	if deps.stat == nil {
		deps.stat = os.Stat
	}
	if deps.lookPath == nil {
		deps.lookPath = lookPathWithAndroidDirs
	}
	resolved := make([]resolvedModuleFlashCandidate, 0, len(candidates))
	for _, candidate := range candidates {
		bin := ""
		if isExplicitModuleCLIPath(candidate.name) {
			info, err := deps.stat(candidate.name)
			if err != nil || info == nil || info.IsDir() {
				continue
			}
			bin = candidate.name
		} else {
			found, err := deps.lookPath(candidate.name)
			if err != nil || found == "" {
				continue
			}
			bin = found
		}
		resolved = append(resolved, resolvedModuleFlashCandidate{
			label: candidate.name,
			bin:   bin,
			args:  append([]string(nil), candidate.args...),
		})
	}
	return resolved
}

func runModuleFlashCandidates(
	ctx context.Context,
	candidates []resolvedModuleFlashCandidate,
	runner func(context.Context, string, ...string) ([]byte, error),
) (string, error) {
	failures := make([]string, 0, len(candidates))
	for _, candidate := range candidates {
		if err := ctx.Err(); err != nil {
			return "", fmt.Errorf("module_flash_canceled: %w", err)
		}
		output, err := runner(ctx, candidate.bin, candidate.args...)
		if err == nil {
			return filepath.Base(candidate.bin), nil
		}
		detailRunes := []rune(strings.TrimSpace(string(output)))
		if len(detailRunes) > 200 {
			detailRunes = detailRunes[len(detailRunes)-200:]
		}
		detail := strings.TrimSpace(string(detailRunes))
		entry := fmt.Sprintf("%s: %v", candidate.label, err)
		if detail != "" {
			entry += " (" + detail + ")"
		}
		failures = append(failures, entry)
	}
	if len(failures) == 0 {
		return "", fmt.Errorf("no_manager_cli_found")
	}
	return "", fmt.Errorf("all_module_flash_candidates_failed: %s", strings.Join(failures, "; "))
}

func defaultFlashModuleZip(ctx context.Context, zipPath string) (string, error) {
	return defaultFlashModuleZipWithDeps(ctx, zipPath, moduleFlashDeps{})
}

func defaultFlashModuleZipWithDeps(ctx context.Context, zipPath string, deps moduleFlashDeps) (string, error) {
	runner := deps.run
	if runner == nil {
		runner = func(runCtx context.Context, bin string, args ...string) ([]byte, error) {
			return exec.CommandContext(runCtx, bin, args...).CombinedOutput()
		}
	}
	candidates := resolveModuleFlashCandidates(moduleFlashCandidates(zipPath), deps)
	return runModuleFlashCandidates(ctx, candidates, runner)
}

func downloadAndInstallRootModuleUpdate(
	ctx context.Context,
	baseURL string,
	stateDir string,
	propPath string,
	client *http.Client,
	flasher moduleFlashRunner,
) (moduleUpdateInstallResult, error) {
	check, err := checkRootModuleUpdate(ctx, baseURL, propPath, client)
	if err != nil {
		return moduleUpdateInstallResult{}, err
	}
	if check.Release == nil {
		return moduleUpdateInstallResult{}, fmt.Errorf("release_not_found")
	}
	rel := check.Release
	trimmedBase := strings.TrimRight(strings.TrimSpace(baseURL), "/")
	downloadURL := rel.DownloadURL
	if !strings.HasPrefix(downloadURL, "http://") && !strings.HasPrefix(downloadURL, "https://") {
		downloadURL = trimmedBase + "/" + strings.TrimLeft(downloadURL, "/")
	}
	if client == nil {
		client = newAndroidHTTPClient(60 * time.Second)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, downloadURL, nil)
	if err != nil {
		return moduleUpdateInstallResult{}, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return moduleUpdateInstallResult{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return moduleUpdateInstallResult{}, fmt.Errorf("download_http_%d", resp.StatusCode)
	}

	updatesDir := filepath.Join(stateDir, "updates")
	if err := os.MkdirAll(updatesDir, 0o700); err != nil {
		return moduleUpdateInstallResult{}, err
	}
	safeVer := strings.Map(func(r rune) rune {
		if (r >= '0' && r <= '9') || (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || r == '.' || r == '-' || r == '_' {
			return r
		}
		return '_'
	}, rel.VersionName)
	if safeVer == "" {
		safeVer = strconv.FormatInt(rel.VersionCode, 10)
	}
	targetPath := filepath.Join(updatesDir, "sms-relay-root-module-"+safeVer+".zip")
	tmpPath := targetPath + ".tmp"

	outFile, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return moduleUpdateInstallResult{}, err
	}
	hasher := sha256.New()
	written, copyErr := io.Copy(io.MultiWriter(outFile, hasher), io.LimitReader(resp.Body, moduleUpdateMaxZipBytes+1))
	closeErr := outFile.Close()
	if copyErr != nil || closeErr != nil || written <= 0 || written > moduleUpdateMaxZipBytes {
		_ = os.Remove(tmpPath)
		return moduleUpdateInstallResult{}, fmt.Errorf("download_write_failed")
	}
	if rel.SizeBytes > 0 && written != rel.SizeBytes {
		_ = os.Remove(tmpPath)
		return moduleUpdateInstallResult{}, fmt.Errorf("download_size_mismatch: expected=%d actual=%d", rel.SizeBytes, written)
	}
	actualHash := strings.ToLower(hex.EncodeToString(hasher.Sum(nil)))
	expectedHash := strings.ToLower(strings.TrimSpace(rel.SHA256))
	if expectedHash == "" || actualHash != expectedHash {
		_ = os.Remove(tmpPath)
		return moduleUpdateInstallResult{}, fmt.Errorf("sha256_mismatch")
	}
	if err := atomicReplaceFile(tmpPath, targetPath); err != nil {
		_ = os.Remove(tmpPath)
		return moduleUpdateInstallResult{}, err
	}

	if flasher == nil {
		flasher = defaultFlashModuleZip
	}
	installerName, flashErr := flasher(ctx, targetPath)
	if flashErr == nil {
		if runtime.GOOS == "android" {
			liveProp := propPath
			if liveProp == "" {
				liveProp = defaultModulePropPath
			}
			liveDir := filepath.Dir(liveProp)
			modulesRoot := filepath.Dir(liveDir)
			stagedDir := filepath.Join(filepath.Dir(modulesRoot), "modules_update", filepath.Base(liveDir))
			hotRes, hotErr := applyModuleStagedHotSwap(ctx, moduleHotSwapOptions{
				LiveDir:             liveDir,
				StagedDir:           stagedDir,
				StateDir:            stateDir,
				BaseURL:             trimmedBase,
				ExpectedVersionCode: rel.VersionCode,
			})
			if hotErr == nil {
				msg := fmt.Sprintf("已通过 %s 刷入并热切换生效 %s（转发服务已自动重启，无需重启手机）", installerName, rel.VersionName)
				if !hotRes.WorkerRunning {
					msg = fmt.Sprintf("已通过 %s 热切换模块文件到 %s（转发当前处于暂停状态，未自动启动）", installerName, rel.VersionName)
				}
				return moduleUpdateInstallResult{
					Installed:      true,
					ActiveNow:      true,
					RebootRequired: false,
					Installer:      installerName,
					DownloadedPath: targetPath,
					VersionName:    rel.VersionName,
					VersionCode:    rel.VersionCode,
					SHA256:         actualHash,
					Message:        msg,
				}, nil
			}
			return moduleUpdateInstallResult{
				Installed:      true,
				ActiveNow:      false,
				RebootRequired: true,
				Installer:      installerName,
				DownloadedPath: targetPath,
				VersionName:    rel.VersionName,
				VersionCode:    rel.VersionCode,
				SHA256:         actualHash,
				Message: fmt.Sprintf("管理器 CLI 已刷入 %s，但未完成免重启热切换（%v）。更新已排入下次重启生效；也可在管理器中手动确认模块已启用。",
					rel.VersionName, hotErr),
			}, nil
		}
		return moduleUpdateInstallResult{
			Installed:      true,
			RebootRequired: true,
			Installer:      installerName,
			DownloadedPath: targetPath,
			VersionName:    rel.VersionName,
			VersionCode:    rel.VersionCode,
			SHA256:         actualHash,
			Message:        fmt.Sprintf("已通过 %s 刷入 %s，重启手机后生效", installerName, rel.VersionName),
		}, nil
	}
	manualHint := fmt.Sprintf("已下载并校验 %s（保存在 %s），请在 Magisk/KernelSU/APatch 中选择该 ZIP 手动刷入", rel.VersionName, targetPath)
	errMessage := fmt.Sprintf("module_flash_failed: %v；%s", flashErr, manualHint)
	return moduleUpdateInstallResult{
		Installed:      false,
		Installer:      installerName,
		DownloadedPath: targetPath,
		VersionName:    rel.VersionName,
		VersionCode:    rel.VersionCode,
		SHA256:         actualHash,
		Message:        manualHint,
		Error:          errMessage,
	}, errors.New(errMessage)
}
