//go:build !windows

package main

import (
	"os"
	"syscall"
)

func startDetachedUploader(stateDir, configPath string) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	devNull, err := os.OpenFile(os.DevNull, os.O_RDWR, 0)
	if err != nil {
		return err
	}
	defer devNull.Close()

	args := []string{exe, "uploader-daemon", "--state-dir", stateDir}
	if configPath != "" {
		args = append(args, "--config", configPath)
	}
	proc, err := os.StartProcess(exe, args, &os.ProcAttr{
		Env:   os.Environ(),
		Files: []*os.File{devNull, devNull, devNull},
		Sys:   &syscall.SysProcAttr{Setsid: true},
	})
	if err != nil {
		return err
	}
	return proc.Release()
}
