//go:build windows

package main

import "fmt"

func startDetachedUploader(stateDir, configPath string) error {
	return fmt.Errorf("persistent uploader unsupported on windows")
}
