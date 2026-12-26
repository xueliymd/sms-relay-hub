package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeHotSwapModuleTree(t *testing.T, dir, version string, vc int) {
	t.Helper()
	for _, sub := range []string{"bin", filepath.Join("system", "bin")} {
		if err := os.MkdirAll(filepath.Join(dir, sub), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(dir, "module.prop"), []byte(fmt.Sprintf("id=sms-relay-root\nversion=%s\nversionCode=%d\n", version, vc)), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "service.sh"), []byte("#!/system/bin/sh\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "action.sh"), []byte("#!/system/bin/sh\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	binary := strings.Repeat("arm64-binary-", 200) + version
	if err := os.WriteFile(filepath.Join(dir, "bin", "runtime-linux-arm64"), []byte(binary), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "system", "bin", "sms-relay-runtime"), []byte(binary), 0o755); err != nil {
		t.Fatal(err)
	}
}

func TestModuleHotSwapPromotesStagedAndRestartsWorkerWithoutReboot(t *testing.T) {
	root := t.TempDir()
	modulesRoot := filepath.Join(root, "modules")
	updateRoot := filepath.Join(root, "modules_update")
	liveDir := filepath.Join(modulesRoot, "sms-relay-root")
	stagedDir := filepath.Join(updateRoot, "sms-relay-root")
	stateDir := filepath.Join(root, "state")
	if err := os.MkdirAll(filepath.Join(stateDir, "run"), 0o700); err != nil {
		t.Fatal(err)
	}
	writeHotSwapModuleTree(t, liveDir, "0.3.17", 29)
	writeHotSwapModuleTree(t, stagedDir, "0.3.20", 32)
	// updateJson on live dir must survive the swap.
	oldProp := "id=sms-relay-root\nversion=0.3.17\nversionCode=29\nupdateJson=https://old.example/update.json\n"
	_ = os.WriteFile(filepath.Join(liveDir, "module.prop"), []byte(oldProp), 0o644)
	// Staged update marker from manager should be cleared.
	_ = os.WriteFile(filepath.Join(liveDir, "update"), nil, 0o644)
	// Old worker (pid 4242) still recorded.
	_ = os.WriteFile(filepath.Join(stateDir, "run", "worker.pid"), []byte("4242\n"), 0o600)

	alive := map[int]bool{4242: true}
	var actions []string
	runner := func(_ context.Context, name string, args ...string) ([]byte, error) {
		joined := name + " " + strings.Join(args, " ")
		actions = append(actions, joined)
		if name == "kill" {
			// Both TERM and KILL mark our fake old worker dead.
			alive[4242] = false
			return nil, nil
		}
		if name == "sh" && strings.HasSuffix(args[0], "action.sh") {
			if _, err := os.Stat(filepath.Join(liveDir, "action.sh")); err != nil {
				return nil, err
			}
			// Simulate action.sh start writing a fresh live worker pid 7777.
			_ = os.WriteFile(filepath.Join(stateDir, "run", "worker.pid"), []byte("7777\n"), 0o600)
			alive[7777] = true
			return []byte("enabled\n"), nil
		}
		return nil, nil
	}

	res, err := applyModuleStagedHotSwap(context.Background(), moduleHotSwapOptions{
		LiveDir:             liveDir,
		StagedDir:           stagedDir,
		StateDir:            stateDir,
		ExpectedVersionCode: 32,
		Runner:              runner,
		IsAlive:             func(pid int) bool { return alive[pid] },
	})
	if err != nil {
		t.Fatal(err)
	}
	if !res.ActiveNow || !res.Swapped || !res.WorkerRunning || res.VersionCode != 32 {
		t.Fatalf("unexpected hot swap result: %+v", res)
	}
	if _, err := os.Stat(stagedDir); !os.IsNotExist(err) {
		t.Fatalf("staged dir should be consumed after in-place sync, err=%v", err)
	}
	if _, err := os.Stat(filepath.Join(liveDir, "update")); !os.IsNotExist(err) {
		t.Fatal("update marker must not remain in live dir")
	}
	raw, _ := os.ReadFile(filepath.Join(liveDir, "module.prop"))
	if !strings.Contains(string(raw), "versionCode=32") || !strings.Contains(string(raw), "updateJson=https://old.example/update.json") {
		t.Fatalf("live module.prop lost version or updateJson: %s", raw)
	}
	entries, _ := filepath.Glob(filepath.Join(modulesRoot, "sms-relay-root.bak-hot-*"))
	if len(entries) != 0 {
		t.Fatalf("backup dirs should be cleaned after success: %v", entries)
	}
	joinedActions := strings.Join(actions, "\n")
	if !strings.Contains(joinedActions, "kill -TERM 4242") || !strings.Contains(joinedActions, "action.sh start") {
		t.Fatalf("expected stop old and start new worker, got:\n%s", joinedActions)
	}
}

func TestModuleHotSwapRespectsPausedMarkerAndKeepsDisabled(t *testing.T) {
	root := t.TempDir()
	liveDir := filepath.Join(root, "modules", "sms-relay-root")
	stagedDir := filepath.Join(root, "modules_update", "sms-relay-root")
	stateDir := filepath.Join(root, "state")
	_ = os.MkdirAll(filepath.Join(stateDir, "run"), 0o700)
	writeHotSwapModuleTree(t, liveDir, "0.3.19", 31)
	writeHotSwapModuleTree(t, stagedDir, "0.3.20", 32)
	_ = os.WriteFile(filepath.Join(stateDir, "disabled"), nil, 0o600)

	startCalled := false
	runner := func(_ context.Context, name string, args ...string) ([]byte, error) {
		if name == "sh" && len(args) >= 2 && args[1] == "start" {
			startCalled = true
		}
		return nil, nil
	}
	res, err := applyModuleStagedHotSwap(context.Background(), moduleHotSwapOptions{
		LiveDir:             liveDir,
		StagedDir:           stagedDir,
		StateDir:            stateDir,
		ExpectedVersionCode: 32,
		Runner:              runner,
		IsAlive:             func(int) bool { return false },
	})
	if err != nil {
		t.Fatal(err)
	}
	if !res.ActiveNow || res.WorkerRunning || startCalled {
		t.Fatalf("paused module must be updated on disk but not started: res=%+v startCalled=%v", res, startCalled)
	}
	if _, err := os.Stat(filepath.Join(stateDir, "disabled")); err != nil {
		t.Fatal("pause marker must be preserved")
	}
}

func TestModuleHotSwapRollsBackWhenNewWorkerFailsToStart(t *testing.T) {
	root := t.TempDir()
	liveDir := filepath.Join(root, "modules", "sms-relay-root")
	stagedDir := filepath.Join(root, "modules_update", "sms-relay-root")
	stateDir := filepath.Join(root, "state")
	_ = os.MkdirAll(filepath.Join(stateDir, "run"), 0o700)
	writeHotSwapModuleTree(t, liveDir, "0.3.19", 31)
	writeHotSwapModuleTree(t, stagedDir, "0.3.20", 32)

	runner := func(_ context.Context, name string, args ...string) ([]byte, error) {
		if name == "sh" && len(args) >= 2 && args[1] == "start" {
			raw, _ := os.ReadFile(filepath.Join(liveDir, "module.prop"))
			if strings.Contains(string(raw), "versionCode=32") {
				return []byte("start_pending"), fmt.Errorf("exit status 1")
			}
			return []byte("enabled"), nil
		}
		return nil, nil
	}
	_, err := applyModuleStagedHotSwap(context.Background(), moduleHotSwapOptions{
		LiveDir:             liveDir,
		StagedDir:           stagedDir,
		StateDir:            stateDir,
		ExpectedVersionCode: 32,
		Runner:              runner,
		IsAlive:             func(int) bool { return false },
	})
	if err == nil || !strings.Contains(err.Error(), "rolled back") {
		t.Fatalf("expected rollback error, got %v", err)
	}
	ver := readInstalledModuleVersion(filepath.Join(liveDir, "module.prop"))
	if ver.VersionCode != 31 {
		t.Fatalf("old module should be restored after rollback, got vc=%d", ver.VersionCode)
	}
}

func TestModuleHotSwapRefusesWhenNeitherLiveNorStagedUpdated(t *testing.T) {
	root := t.TempDir()
	liveDir := filepath.Join(root, "modules", "sms-relay-root")
	stagedDir := filepath.Join(root, "modules_update", "sms-relay-root")
	writeHotSwapModuleTree(t, liveDir, "0.3.17", 29)

	_, err := applyModuleStagedHotSwap(context.Background(), moduleHotSwapOptions{
		LiveDir:             liveDir,
		StagedDir:           stagedDir,
		StateDir:            filepath.Join(root, "state"),
		ExpectedVersionCode: 32,
		Runner:              func(context.Context, string, ...string) ([]byte, error) { return nil, nil },
		IsAlive:             func(int) bool { return false },
	})
	if err == nil || !strings.Contains(err.Error(), "module files not updated") {
		t.Fatalf("expected version mismatch refusal, got %v", err)
	}
}
func TestAtomicReplaceInDirKeepsDirectoryInodeAndUpdatesRunningBinaryPath(t *testing.T) {
	dir := t.TempDir()
	dst := filepath.Join(dir, "runtime")
	src := filepath.Join(dir, "src")
	if err := os.WriteFile(dst, []byte("old-inode-content"), 0o755); err != nil {
		t.Fatal(err)
	}
	before, err := os.Stat(dst)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(src, []byte("new-binary-content"), 0o644); err != nil {
		t.Fatal(err)
	}
	dirBefore, _ := os.Stat(dir)
	if err := atomicReplaceInDir(src, dst, 0o755); err != nil {
		t.Fatal(err)
	}
	dirAfter, _ := os.Stat(dir)
	after, err := os.Stat(dst)
	_ = before
	if err != nil || after.Size() != int64(len("new-binary-content")) {
		t.Fatalf("binary path was not replaced atomically: after=%v err=%v", after, err)
	}
	if !os.SameFile(dirBefore, dirAfter) {
		t.Fatal("directory inode must stay unchanged")
	}
	raw, _ := os.ReadFile(dst)
	if string(raw) != "new-binary-content" {
		t.Fatalf("content=%q", raw)
	}
}
