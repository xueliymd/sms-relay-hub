//go:build !windows

package main

import (
	"os/signal"
	"syscall"
)

func ignoreHangupSignal() {
	signal.Ignore(syscall.SIGHUP)
}
