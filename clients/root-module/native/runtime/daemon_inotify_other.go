//go:build !linux

package main

import (
	"context"
	"os"
	"syscall"
)

func initTelephonyInotify(ctx context.Context) int { return -1 }
func lockDaemonFile(f *os.File) error              { return nil }
func closeDaemonFd(fd int)                         {}

const (
	daemonSigUSR1 = syscall.Signal(10)
	daemonSigTERM = syscall.SIGTERM
	daemonSigINT  = syscall.SIGINT
	daemonSigHUP  = syscall.Signal(1)
)

func watchInotifyEvents(ctx context.Context, fd int, wakeCh chan<- struct{}) {}
