package main

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestExternalCommandTimeoutBoundsHungChild(t *testing.T) {
	dir := t.TempDir()
	helper := filepath.Join(dir, "hang-helper.sh")
	if err := os.WriteFile(helper, []byte("#!/bin/sh\nsleep 30\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	if os.PathSeparator == '\\' {
		t.Skip("shell script helper only runs on POSIX hosts")
	}
	start := time.Now()
	_, err := runExternalCommandWithTimeout(context.Background(), "/bin/sh", helper)
	if err == nil {
		t.Fatal("expected timeout error")
	}
	if elapsed := time.Since(start); elapsed > 12*time.Second {
		t.Fatalf("command timeout took too long: %v", elapsed)
	}
}

func TestProviderScanBacklogGuardAdvancesCursorWithoutSpooling(t *testing.T) {
	spool := t.TempDir()
	cursorPath := filepath.Join(t.TempDir(), "provider.cursor")
	if err := writeProviderCursor(cursorPath, providerCursor{ReceivedAtMillis: 1786863717000, RowID: 100}); err != nil {
		t.Fatal(err)
	}
	ids := make([]int64, 0, 60)
	for id := int64(101); id <= 160; id++ {
		ids = append(ids, id)
	}
	runner := &fakeFieldRunner{listIDs: ids}
	reader := providerReader{
		runner: runner, fields: runner, cursorPath: cursorPath,
		now: func() time.Time { return time.UnixMilli(1787200000000) },
	}
	if err := reader.scan(context.Background(), spool, "new_only"); err != nil {
		t.Fatal(err)
	}
	got, err := readProviderCursor(cursorPath)
	if err != nil {
		t.Fatal(err)
	}
	if got.ReceivedAtMillis != 1787200000000 || got.RowID != 160 {
		t.Fatalf("cursor not advanced safely: %+v", got)
	}
	entries, err := os.ReadDir(spool)
	if err != nil || len(entries) != 0 {
		t.Fatalf("backlog should not be replayed: entries=%d err=%v", len(entries), err)
	}
}
