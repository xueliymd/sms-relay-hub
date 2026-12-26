//go:build linux

package main

import (
	"errors"
	"context"
	"bytes"
	"encoding/binary"
	"os"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/unix"
)

func lockDaemonFile(f *os.File) error {
	if err := unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB); err != nil {
		return errors.New("already_running")
	}
	return nil
}

func closeDaemonFd(fd int) { _ = unix.Close(fd) }

func initTelephonyInotify(ctx context.Context) int {
	fd, err := syscall.InotifyInit1(syscall.IN_NONBLOCK | syscall.IN_CLOEXEC)
	if err != nil {
		return -1
	}
	mask := uint32(syscall.IN_CLOSE_WRITE | syscall.IN_MOVED_TO | syscall.IN_MODIFY)
	for _, dir := range []string{
		"/data/user/0/com.android.providers.telephony/databases",
		"/data/data/com.android.providers.telephony/databases",
		"/data/user_de/0/com.android.providers.telephony/databases",
	} {
		if st, statErr := os.Stat(dir); statErr == nil && st.IsDir() {
			_, _ = syscall.InotifyAddWatch(fd, dir, mask)
		}
		for _, sub := range []string{"mmssms.db", "mmssms.db-wal"} {
			p := filepath.Join(dir, sub)
			if _, statErr := os.Stat(p); statErr == nil {
				_, _ = syscall.InotifyAddWatch(fd, p, mask)
			}
		}
	}
	return fd
}

func watchInotifyEvents(ctx context.Context, fd int, wakeCh chan<- struct{}) {
	buf := make([]byte, 64*1024)
	for {
		select {
		case <-ctx.Done():
			return
		default:
		}
		n, err := syscall.Read(fd, buf)
		if err == syscall.EAGAIN || err == syscall.EINTR {
			// Block briefly using poll so CPU is not spinning on nonblocking fd.
			var fds [1]unix.PollFd
			fds[0].Fd = int32(fd)
			fds[0].Events = unix.POLLIN
			_, perr := unix.Poll(fds[:], 2000)
			if perr == syscall.EINTR {
				continue
			}
			if perr != nil {
				return
			}
			continue
		}
		if err != nil || n <= 0 {
			return
		}
		// Parse at least the inotify_event headers to verify mask bits match DB files.
		offset := 0
		hit := false
		for offset+16 <= n {
			mask := binary.LittleEndian.Uint32(buf[offset+4:])
			length := int(binary.LittleEndian.Uint32(buf[offset+12:]))
			if length < 0 || offset+16+length > n {
				break
			}
			if mask&(syscall.IN_CLOSE_WRITE|syscall.IN_MOVED_TO|syscall.IN_MODIFY) != 0 {
				rawName := buf[offset+16 : offset+16+length]
				name := string(bytes.TrimRight(rawName, "\x00"))
				// Watch on mmssms.db directory receives events for unrelated files
				// (settings, journals, etc.). Only SMS database changes wake the loop.
				if name == "" || name == "mmssms.db" || name == "mmssms.db-wal" || name == "mmssms.db-shm" {
					hit = true
				}
			}
			offset += 16 + length
		}
		if hit {
			select {
			case wakeCh <- struct{}{}:
			default:
			}
		}
	}
}

const (
	daemonSigUSR1 = syscall.SIGUSR1
	daemonSigTERM = syscall.SIGTERM
	daemonSigINT  = syscall.SIGINT
	daemonSigHUP  = syscall.SIGHUP
)
