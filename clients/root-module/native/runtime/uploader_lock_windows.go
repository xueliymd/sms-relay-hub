//go:build windows

package main

import (
	"os"
	"path/filepath"
)

func acquireUploaderDaemonLock(runDir string) (*os.File, bool, error) {
	file, err := os.OpenFile(filepath.Join(runDir, "uploader.lock"), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, false, err
	}
	return file, true, nil
}
