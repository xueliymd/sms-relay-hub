package main

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"time"
)

const (
	simProfilesCacheTTL      = 60 * time.Second
	simProfilesCacheFileName = "sim-cache.json"
	simProfilesCacheMaxBytes = 256 * 1024
)

type simProfilesDiskCache struct {
	CachedAtMillis int64        `json:"cached_at_millis"`
	Profiles       []simProfile `json:"profiles"`
}

func (reader *providerReader) clockNow() time.Time {
	if reader.now != nil {
		return reader.now()
	}
	return time.Now()
}

func (reader *providerReader) simCacheDir() string {
	if reader.stateDir != "" {
		return reader.stateDir
	}
	if reader.cursorPath != "" {
		return filepath.Dir(reader.cursorPath)
	}
	return ""
}

func (reader *providerReader) loadSIMProfilesCached(ctx context.Context) ([]simProfile, error) {
	now := reader.clockNow()
	if reader.simProfilesLoaded {
		if reader.simProfilesErr != nil {
			return reader.simProfilesCache, reader.simProfilesErr
		}
		age := now.Sub(reader.simProfilesCacheAt)
		if age >= 0 && age < simProfilesCacheTTL {
			return reader.simProfilesCache, nil
		}
	}

	cacheDir := reader.simCacheDir()
	if cacheDir != "" {
		if diskCache, ok := readSIMProfilesDiskCache(cacheDir, now); ok {
			reader.simProfilesCache = diskCache.Profiles
			reader.simProfilesErr = nil
			reader.simProfilesLoaded = true
			reader.simProfilesCacheAt = time.UnixMilli(diskCache.CachedAtMillis)
			return reader.simProfilesCache, nil
		}
	}

	profiles, err := reader.simProfiles.ListSIMProfiles(ctx)
	reader.simProfilesLoaded = true
	reader.simProfilesCacheAt = now
	if err != nil {
		reader.simProfilesCache = nil
		reader.simProfilesErr = err
		return nil, err
	}
	if profiles == nil {
		profiles = []simProfile{}
	}
	reader.simProfilesCache = profiles
	reader.simProfilesErr = nil
	if cacheDir != "" {
		_ = writeSIMProfilesDiskCache(cacheDir, simProfilesDiskCache{
			CachedAtMillis: now.UnixMilli(),
			Profiles:       profiles,
		})
	}
	return reader.simProfilesCache, nil
}

func readSIMProfilesDiskCache(dir string, now time.Time) (simProfilesDiskCache, bool) {
	return readSIMProfilesDiskCacheAllowStale(dir, now, 0)
}

func readSIMProfilesDiskCacheAllowStale(dir string, now time.Time, maxAge time.Duration) (simProfilesDiskCache, bool) {
	path := filepath.Join(dir, simProfilesCacheFileName)
	info, err := os.Stat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > simProfilesCacheMaxBytes {
		return simProfilesDiskCache{}, false
	}
	if runtime.GOOS != "windows" && info.Mode().Perm()&0o077 != 0 {
		return simProfilesDiskCache{}, false
	}
	file, err := os.Open(path)
	if err != nil {
		return simProfilesDiskCache{}, false
	}
	defer file.Close()
	raw, err := io.ReadAll(io.LimitReader(file, simProfilesCacheMaxBytes+1))
	if err != nil || len(raw) > simProfilesCacheMaxBytes {
		return simProfilesDiskCache{}, false
	}
	var cache simProfilesDiskCache
	if err := json.Unmarshal(raw, &cache); err != nil || cache.Profiles == nil {
		return simProfilesDiskCache{}, false
	}
	ageMillis := now.UnixMilli() - cache.CachedAtMillis
	limit := simProfilesCacheTTL
	if maxAge > limit {
		limit = maxAge
	}
	if ageMillis < 0 || ageMillis >= limit.Milliseconds() {
		return simProfilesDiskCache{}, false
	}
	return cache, true
}

func writeSIMProfilesDiskCache(dir string, cache simProfilesDiskCache) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	raw, err := json.Marshal(cache)
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	temporary, err := os.CreateTemp(dir, ".sim-cache-*.tmp")
	if err != nil {
		return err
	}
	temporaryPath := temporary.Name()
	removeTemporary := true
	defer func() {
		_ = temporary.Close()
		if removeTemporary {
			_ = os.Remove(temporaryPath)
		}
	}()
	if err := temporary.Chmod(0o600); err != nil {
		return err
	}
	if _, err := temporary.Write(raw); err != nil {
		return err
	}
	if err := temporary.Sync(); err != nil {
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	target := filepath.Join(dir, simProfilesCacheFileName)
	if err := os.Rename(temporaryPath, target); err != nil {
		return err
	}
	removeTemporary = false
	_ = os.Chmod(target, 0o600)
	return nil
}
