//go:build windows

package main

import (
	"context"
	"os/exec"
	"time"
)

const defaultExternalCommandTimeout = 6 * time.Second

func runExternalCommandWithTimeout(ctx context.Context, name string, args ...string) ([]byte, error) {
	runCtx := ctx
	cancel := func() {}
	if _, hasDeadline := ctx.Deadline(); !hasDeadline {
		runCtx, cancel = context.WithTimeout(ctx, defaultExternalCommandTimeout)
	}
	defer cancel()
	cmd := exec.CommandContext(runCtx, name, args...)
	cmd.WaitDelay = 2 * time.Second
	return cmd.Output()
}
