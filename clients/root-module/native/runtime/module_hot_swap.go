package main

import (
	"context"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type moduleHotSwapOptions struct {
	LiveDir             string
	StagedDir           string
	StateDir            string
	BaseURL             string
	ExpectedVersionCode int64
	Runner              func(context.Context, string, ...string) ([]byte, error)
	IsAlive             func(int) bool
}

type moduleHotSwapResult struct {
	ActiveNow     bool
	Swapped       bool
	WorkerRunning bool
	VersionName   string
	VersionCode   int64
	Reason        string
}

func defaultHotSwapRunner(ctx context.Context, name string, args ...string) ([]byte, error) {
	return exec.CommandContext(ctx, name, args...).CombinedOutput()
}

func defaultHotSwapIsAlive(pid int) bool {
	if pid <= 0 {
		return false
	}
	_, err := os.Stat(fmt.Sprintf("/proc/%d", pid))
	return err == nil
}

func (o *moduleHotSwapOptions) normalize() {
	if o.Runner == nil {
		o.Runner = defaultHotSwapRunner
	}
	if o.IsAlive == nil {
		o.IsAlive = defaultHotSwapIsAlive
	}
}

func readNumericPID(path string) int {
	raw, err := os.ReadFile(path)
	if err != nil {
		return 0
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(raw)))
	if err != nil || pid <= 0 {
		return 0
	}
	return pid
}

func copyRegularFileMode(src, dst string, mode os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, in)
	closeErr := out.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Chmod(dst, mode)
}

func preserveModuleUpdateJSON(oldProp, newProp string) {
	oldRaw, err := os.ReadFile(oldProp)
	if err != nil {
		return
	}
	updateLine := ""
	for _, line := range strings.Split(strings.ReplaceAll(string(oldRaw), "\r\n", "\n"), "\n") {
		if strings.HasPrefix(strings.TrimSpace(line), "updateJson=") {
			updateLine = strings.TrimSpace(line)
			break
		}
	}
	if updateLine == "" {
		return
	}
	newRaw, err := os.ReadFile(newProp)
	if err != nil {
		return
	}
	out := make([]string, 0)
	replaced := false
	for _, line := range strings.Split(strings.ReplaceAll(string(newRaw), "\r\n", "\n"), "\n") {
		if strings.HasPrefix(strings.TrimSpace(line), "updateJson=") {
			if !replaced {
				out = append(out, updateLine)
				replaced = true
			}
			continue
		}
		if strings.TrimSpace(line) != "" {
			out = append(out, line)
		}
	}
	if !replaced {
		out = append(out, updateLine)
	}
	_ = os.WriteFile(newProp, []byte(strings.Join(out, "\n")+"\n"), 0o644)
}

func ensureStagedExecutableLayout(stagedDir string) error {
	runtimeTarget := filepath.Join(stagedDir, "system", "bin", "sms-relay-runtime")
	needRuntime := true
	if info, err := os.Stat(runtimeTarget); err == nil && info.Mode().IsRegular() && info.Size() > 1024 {
		needRuntime = false
	}
	if needRuntime {
		candidates := []string{
			filepath.Join(stagedDir, "bin", "runtime-linux-arm64"),
			filepath.Join(stagedDir, "bin", "runtime-linux-arm"),
		}
		if abilist, err := exec.Command("getprop", "ro.product.cpu.abilist").CombinedOutput(); err == nil &&
			!strings.Contains(string(abilist), "arm64") {
			candidates = []string{candidates[1], candidates[0]}
		}
		copied := false
		for _, src := range candidates {
			if err := copyRegularFileMode(src, runtimeTarget, 0o755); err == nil {
				copied = true
				break
			}
		}
		if !copied {
			return fmt.Errorf("staged runtime binary missing")
		}
	}
	for _, rel := range []string{
		"service.sh",
		"action.sh",
		"customize.sh",
		"uninstall.sh",
		"system/bin/sms-relay-upload",
		"system/bin/sms-relay-wake",
		"system/bin/sms-relay-watch",
		"system/bin/sms-relay-runtime",
	} {
		p := filepath.Join(stagedDir, filepath.FromSlash(rel))
		if info, err := os.Stat(p); err == nil && info.Mode().IsRegular() {
			_ = os.Chmod(p, 0o755)
		}
	}
	return nil
}

func waitPIDsExit(opts *moduleHotSwapOptions, pids []int, timeout time.Duration) {
	deadline := time.Now().Add(timeout)
	for {
		anyAlive := false
		for _, pid := range pids {
			if pid > 0 && opts.IsAlive(pid) {
				anyAlive = true
				break
			}
		}
		if !anyAlive {
			return
		}
		if time.Now().After(deadline) {
			return
		}
		time.Sleep(200 * time.Millisecond)
	}
}

func stopModuleWorkerForHotSwap(ctx context.Context, opts *moduleHotSwapOptions) error {
	runDir := filepath.Join(opts.StateDir, "run")
	workerPID := readNumericPID(filepath.Join(runDir, "worker.pid"))
	if workerPID > 0 && opts.IsAlive(workerPID) {
		_, _ = opts.Runner(ctx, "kill", "-TERM", strconv.Itoa(workerPID))
		waitPIDsExit(opts, []int{workerPID}, 10*time.Second)
		if opts.IsAlive(workerPID) {
			_, _ = opts.Runner(ctx, "kill", "-KILL", strconv.Itoa(workerPID))
			waitPIDsExit(opts, []int{workerPID}, 3*time.Second)
		}
		if opts.IsAlive(workerPID) {
			return fmt.Errorf("old worker did not exit after SIGKILL")
		}
	}
	childPIDs := []int{
		readNumericPID(filepath.Join(runDir, "reader.pid")),
		readNumericPID(filepath.Join(runDir, "watcher.pid")),
	}
	for _, pid := range childPIDs {
		if pid > 0 && opts.IsAlive(pid) {
			_, _ = opts.Runner(ctx, "kill", "-TERM", strconv.Itoa(pid))
		}
	}
	waitPIDsExit(opts, childPIDs, 3*time.Second)
	// Previous workers interrupted during `wait` can leave unrecorded reader
	// processes behind. Sweep only this module's `read` processes for our state dir.
	readerDir := strings.ReplaceAll(filepath.Join(opts.StateDir, "reader"), "'", "")
	cleanupScript := `for d in /proc/[0-9]*; do
  [ "$d" = "/proc/$$" ] && continue
  cmd=$(tr '\000' ' ' < "$d/cmdline" 2>/dev/null || true)
  case "$cmd" in
    *sms-relay-runtime*\ read\ *--state-dir\ ` + readerDir + `*)
      pid=${d#/proc/}
      kill -TERM "$pid" 2>/dev/null || true
      ;;
  esac
done`
	serviceDir := strings.ReplaceAll(opts.LiveDir, "'", "")
	sweepScript := cleanupScript + `
for d in /proc/[0-9]*; do
  pid=${d#/proc/}
  [ "$pid" = "$$" ] && continue
  cmd=$(tr '\000' ' ' < "$d/cmdline" 2>/dev/null || true)
  case "$cmd" in
    *sh\ ` + serviceDir + `/service.sh*|*sms-relay-runtime\ daemon*) kill -TERM "$pid" 2>/dev/null || true ;;
  esac
done`
	_, _ = opts.Runner(ctx, "sh", "-c", sweepScript)
	time.Sleep(200 * time.Millisecond)
	_, _ = opts.Runner(ctx, "sh", "-c", strings.ReplaceAll(cleanupScript, "kill -TERM", "kill -KILL"))
	_ = os.Remove(filepath.Join(runDir, "worker.pid"))
	return nil
}

func moduleForwardingPaused(stateDir, liveDir string) bool {
	for _, p := range []string{
		filepath.Join(stateDir, "disabled"),
		filepath.Join(liveDir, "disable"),
	} {
		if _, err := os.Stat(p); err == nil {
			return true
		}
	}
	return false
}

func startModuleWorkerForHotSwap(ctx context.Context, opts *moduleHotSwapOptions) (bool, error) {
	if moduleForwardingPaused(opts.StateDir, opts.LiveDir) {
		return false, nil
	}
	actionPath := filepath.Join(opts.LiveDir, "action.sh")
	out, err := opts.Runner(ctx, "sh", actionPath, "start")
	if err != nil {
		return false, fmt.Errorf("start action failed: %v (%s)", err, strings.TrimSpace(string(out)))
	}
	workerPID := readNumericPID(filepath.Join(opts.StateDir, "run", "worker.pid"))
	if workerPID > 0 && opts.IsAlive(workerPID) {
		return true, nil
	}
	return false, fmt.Errorf("worker pid missing or not alive after start")
}

// atomicReplaceInDir writes a sibling temp file and renames it over dst.
// Unlike truncating an executing binary in place (which fails with ETXTBSY),
// rename updates the directory entry atomically while running processes keep
// their old inode until they exit. Directory itself is NEVER renamed, so
// directory-level mount points remain intact.
func atomicReplaceInDir(src, dst string, mode os.FileMode) error {
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(dst), ".sms-relay-sync-*")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)
	in, err := os.Open(src)
	if err != nil {
		tmp.Close()
		return err
	}
	_, copyErr := io.Copy(tmp, in)
	in.Close()
	closeErr := tmp.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	if err := os.Chmod(tmpPath, mode); err != nil {
		return err
	}
	return os.Rename(tmpPath, dst)
}

func syncStagedIntoLivePreservingInodes(stagedDir, liveDir string) error {
	if _, err := os.Stat(stagedDir); err != nil {
		return err
	}
	for _, rel := range []string{
		"module.prop", "service.sh", "action.sh", "customize.sh", "uninstall.sh",
		"config.example.json",
		"system/bin/sms-relay-upload", "system/bin/sms-relay-wake", "system/bin/sms-relay-watch",
		"system/bin/sms-relay-runtime", "bin/runtime-linux-arm64", "bin/runtime-linux-arm",
	} {
		src := filepath.Join(stagedDir, filepath.FromSlash(rel))
		info, statErr := os.Stat(src)
		if statErr != nil || !info.Mode().IsRegular() {
			continue
		}
		mode := os.FileMode(0o644)
		if strings.Contains(rel, "/bin/") || strings.HasSuffix(rel, ".sh") {
			mode = 0o755
		}
		if err := atomicReplaceInDir(src, filepath.Join(liveDir, filepath.FromSlash(rel)), mode); err != nil {
			return fmt.Errorf("in-place overwrite %s failed: %w", rel, err)
		}
	}
	return nil
}

func rebindSystemRuntimeMount(ctx context.Context, opts *moduleHotSwapOptions) {
	// Re-bind /system/bin/sms-relay-runtime to the promoted inode if a per-file
	// mount exists there (best effort; service.sh already uses module-local path).
	liveDir := strings.ReplaceAll(opts.LiveDir, "'", "")
	script := `SYS=/system/bin/sms-relay-runtime; MODR="` + liveDir + `/system/bin/sms-relay-runtime"; ` +
		`if [ -e "$SYS" ] && [ "$(stat -c %i "$SYS" 2>/dev/null)" != "$(stat -c %i "$MODR" 2>/dev/null)" ]; then umount "$SYS" 2>/dev/null || true; mount --bind "$MODR" "$SYS" 2>/dev/null || true; fi`
	_, _ = opts.Runner(ctx, "sh", "-c", script)
}

func preserveModuleUpdateJSONFrom(sourceProp, targetProp string) error {
	preserveModuleUpdateJSON(sourceProp, targetProp)
	return nil
}

func scheduleWebConsoleRestart(ctx context.Context, opts *moduleHotSwapOptions) {
	webPID := readNumericPID(filepath.Join(opts.StateDir, "run", "web.pid"))
	stateDir := strings.ReplaceAll(opts.StateDir, "'", "")
	script := "sleep 2; "
	if webPID > 0 {
		script += "kill " + strconv.Itoa(webPID) + " 2>/dev/null || true; sleep 1; "
	}
	script += `R="` + opts.LiveDir + `/system/bin/sms-relay-runtime"; ` +
		`if [ -x "$R" ]; then ` +
		`setsid "$R" web --config "` + stateDir + `/config.json" --state-dir "` + stateDir + `" --listen 127.0.0.1:35000 --service "` + opts.LiveDir + `/service.sh" </dev/null >/dev/null 2>&1 & ` +
		`echo $! > "` + stateDir + `/run/web.pid"; fi`
	go func() {
		_, _ = opts.Runner(context.Background(), "sh", "-c", script)
	}()
}

func stopLegacyUploaderDaemon(opts *moduleHotSwapOptions) {
	// uploader-daemon is detached (PPID=1); stopping it lets the next upload spawn
	// a fresh daemon from the updated runtime binary instead of the old inode.
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	script := `for d in /proc/[0-9]*; do
  pid=${d#/proc/}
  cmd=$(tr '\000' ' ' < "$d/cmdline" 2>/dev/null || true)
  case "$cmd" in
    *sms-relay-runtime*\ uploader-daemon*) kill "$pid" 2>/dev/null || true ;;
  esac
done`
	_, _ = opts.Runner(ctx, "sh", "-c", script)
}

// applyModuleStagedHotSwap promotes Magisk/KernelSU/APatch modules_update staging into
// the live module directory and restarts the worker without rebooting the device.
// State (config.json, cursors, spool) lives outside the module dir and is never touched.
func applyModuleStagedHotSwap(ctx context.Context, raw moduleHotSwapOptions) (moduleHotSwapResult, error) {
	opts := raw
	opts.normalize()
	liveProp := filepath.Join(opts.LiveDir, "module.prop")
	stagedProp := filepath.Join(opts.StagedDir, "module.prop")
	liveVer := readInstalledModuleVersion(liveProp)
	stagedVer := readInstalledModuleVersion(stagedProp)

	stagedReady := false
	if _, err := os.Stat(filepath.Join(opts.StagedDir, "service.sh")); err == nil {
		stagedReady = stagedVer.VersionCode >= opts.ExpectedVersionCode
	}
	liveReady := false
	if _, err := os.Stat(filepath.Join(opts.LiveDir, "service.sh")); err == nil {
		liveReady = liveVer.VersionCode >= opts.ExpectedVersionCode
	}

	if !stagedReady && !liveReady {
		return moduleHotSwapResult{}, fmt.Errorf(
			"module files not updated after manager CLI exit 0 (live_vc=%d staged_vc=%d expected_vc=%d)",
			liveVer.VersionCode, stagedVer.VersionCode, opts.ExpectedVersionCode,
		)
	}

	if stagedReady && (!liveReady || stagedVer.VersionCode >= liveVer.VersionCode) {
		if err := ensureStagedExecutableLayout(opts.StagedDir); err != nil {
			return moduleHotSwapResult{}, err
		}
		// Preserve manager-level flags and per-device updateJson setting.
		for _, flag := range []string{"disable", "skip_mount"} {
			src := filepath.Join(opts.LiveDir, flag)
			dst := filepath.Join(opts.StagedDir, flag)
			if info, err := os.Stat(src); err == nil && info.Mode().IsRegular() {
				if _, statErr := os.Stat(dst); os.IsNotExist(statErr) {
					_ = copyRegularFileMode(src, dst, info.Mode().Perm())
				}
			}
		}
		preserveModuleUpdateJSON(liveProp, stagedProp)
		_ = os.Remove(filepath.Join(opts.StagedDir, "update"))

		// Snapshot current live files for in-place rollback without renaming the dir.
		rollbackSnap := filepath.Join(os.TempDir(), "sms-relay-live-rollback-"+strconv.FormatInt(time.Now().UnixNano(), 10))
		_ = os.MkdirAll(rollbackSnap, 0o700)
		defer os.RemoveAll(rollbackSnap)
		for _, rel := range []string{
			"module.prop", "service.sh", "action.sh", "customize.sh", "uninstall.sh",
			"config.example.json",
			"system/bin/sms-relay-upload", "system/bin/sms-relay-wake", "system/bin/sms-relay-watch",
			"system/bin/sms-relay-runtime", "bin/runtime-linux-arm64", "bin/runtime-linux-arm",
		} {
			if srcInfo, statErr := os.Stat(filepath.Join(opts.LiveDir, filepath.FromSlash(rel))); statErr == nil && srcInfo.Mode().IsRegular() {
				_ = atomicReplaceInDir(filepath.Join(opts.LiveDir, filepath.FromSlash(rel)), filepath.Join(rollbackSnap, filepath.FromSlash(rel)), 0o755)
			}
		}

		if err := stopModuleWorkerForHotSwap(ctx, &opts); err != nil {
			_ = syncStagedIntoLivePreservingInodes(rollbackSnap, opts.LiveDir)
			return moduleHotSwapResult{}, err
		}
		stopLegacyUploaderDaemon(&opts)

		if err := syncStagedIntoLivePreservingInodes(opts.StagedDir, opts.LiveDir); err != nil {
			_ = syncStagedIntoLivePreservingInodes(rollbackSnap, opts.LiveDir)
			_, _ = startModuleWorkerForHotSwap(ctx, &opts)
			return moduleHotSwapResult{}, err
		}
		preserveModuleUpdateJSON(liveProp, filepath.Join(rollbackSnap, "module.prop"))
		// Keep updateJson from the promoted module.prop if snapshot lacked one.
		_ = preserveModuleUpdateJSONFrom(filepath.Join(opts.StagedDir, "module.prop"), liveProp)
		_ = os.RemoveAll(opts.StagedDir)
		_ = os.Remove(filepath.Join(opts.LiveDir, "update"))

		rollback := func() {
			_ = syncStagedIntoLivePreservingInodes(rollbackSnap, opts.LiveDir)
			_ = stopModuleWorkerForHotSwap(ctx, &opts)
			stopLegacyUploaderDaemon(&opts)
			_, _ = startModuleWorkerForHotSwap(ctx, &opts)
		}

		newVer := readInstalledModuleVersion(filepath.Join(opts.LiveDir, "module.prop"))
		if newVer.VersionCode < opts.ExpectedVersionCode {
			rollback()
			return moduleHotSwapResult{}, fmt.Errorf("post-swap version mismatch: got %d", newVer.VersionCode)
		}
		if opts.BaseURL != "" {
			_ = syncModuleUpdateJSON(filepath.Join(opts.LiveDir, "module.prop"), opts.BaseURL)
		}
		running, startErr := startModuleWorkerForHotSwap(ctx, &opts)
		paused := moduleForwardingPaused(opts.StateDir, opts.LiveDir)
		if startErr != nil && !paused {
			rollback()
			return moduleHotSwapResult{}, fmt.Errorf("new worker failed to start (rolled back): %v", startErr)
		}
		rebindSystemRuntimeMount(ctx, &opts)
		scheduleWebConsoleRestart(ctx, &opts)
		return moduleHotSwapResult{
			ActiveNow:     true,
			Swapped:       liveVer.VersionCode < newVer.VersionCode,
			WorkerRunning: running,
			VersionName:   newVer.Version,
			VersionCode:   newVer.VersionCode,
			Reason:        fmt.Sprintf("staged %s applied in-place without reboot (paused=%v)", newVer.Version, paused),
		}, nil
	}

	// Live directory already holds the new version (manager wrote in place).
	if err := ensureStagedExecutableLayout(opts.LiveDir); err != nil {
		return moduleHotSwapResult{}, err
	}
	_ = os.Remove(filepath.Join(opts.LiveDir, "update"))
	if opts.BaseURL != "" {
		_ = syncModuleUpdateJSON(filepath.Join(opts.LiveDir, "module.prop"), opts.BaseURL)
	}
	if err := stopModuleWorkerForHotSwap(ctx, &opts); err != nil {
		return moduleHotSwapResult{}, err
	}
	stopLegacyUploaderDaemon(&opts)
	running, startErr := startModuleWorkerForHotSwap(ctx, &opts)
	if startErr != nil && !moduleForwardingPaused(opts.StateDir, opts.LiveDir) {
		return moduleHotSwapResult{}, startErr
	}
	rebindSystemRuntimeMount(ctx, &opts)
	scheduleWebConsoleRestart(ctx, &opts)
	return moduleHotSwapResult{
		ActiveNow:     true,
		Swapped:       false,
		WorkerRunning: running,
		VersionName:   liveVer.Version,
		VersionCode:   liveVer.VersionCode,
		Reason:        "live module dir already updated; worker restarted",
	}, nil
}
