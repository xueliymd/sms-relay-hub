package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

var (
	defaultFallbackDNSServers = []string{
		"223.5.5.5:53",
		"119.29.29.29:53",
		"8.8.8.8:53",
		"1.1.1.1:53",
	}
	androidDNSCacheMu    sync.Mutex
	androidDNSCacheAt    time.Time
	androidDNSCacheAddrs []string

	androidRootCAsOnce sync.Once
	androidRootCAs     *x509.CertPool

	androidHTTPTransportOnce sync.Once
	androidHTTPTransport     *http.Transport
)

var androidDNSPropertyPattern = regexp.MustCompile(`^\s*\[([^\]]+)\]\s*:\s*\[([^\]]*)\]\s*$`)

type dnsIPCacheEntry struct {
	ips       []string
	expiresAt time.Time
}

type dnsIPCache struct {
	mu      sync.Mutex
	ttl     time.Duration
	entries map[string]dnsIPCacheEntry
	lookup  func(context.Context, string) ([]string, error)
}

var androidDialIPCache = newDNSIPCache(60*time.Second, func(ctx context.Context, host string) ([]string, error) {
	addrs, err := net.DefaultResolver.LookupIPAddr(ctx, host)
	if err != nil {
		return nil, err
	}
	ips := make([]string, 0, len(addrs))
	for _, addr := range addrs {
		if addr.IP != nil {
			ips = append(ips, addr.IP.String())
		}
	}
	return ips, nil
})

func newDNSIPCache(ttl time.Duration, lookup func(context.Context, string) ([]string, error)) *dnsIPCache {
	return &dnsIPCache{
		ttl:     ttl,
		entries: make(map[string]dnsIPCacheEntry),
		lookup:  lookup,
	}
}

func (cache *dnsIPCache) cached(host string, now time.Time) ([]string, bool) {
	cache.mu.Lock()
	defer cache.mu.Unlock()
	entry, ok := cache.entries[host]
	if !ok || len(entry.ips) == 0 || !now.Before(entry.expiresAt) {
		return nil, false
	}
	return append([]string(nil), entry.ips...), true
}

func (cache *dnsIPCache) invalidate(host string) {
	cache.mu.Lock()
	delete(cache.entries, host)
	cache.mu.Unlock()
}

func (cache *dnsIPCache) resolve(ctx context.Context, host string) ([]string, error) {
	ips, err := cache.lookup(ctx, host)
	if err != nil {
		return nil, err
	}
	cleaned := make([]string, 0, len(ips))
	for _, raw := range ips {
		if ip := net.ParseIP(strings.TrimSpace(raw)); ip != nil {
			cleaned = append(cleaned, ip.String())
		}
	}
	if len(cleaned) == 0 {
		return nil, fmt.Errorf("DNS lookup returned no usable IP for %s", host)
	}
	cache.mu.Lock()
	cache.entries[host] = dnsIPCacheEntry{
		ips:       append([]string(nil), cleaned...),
		expiresAt: time.Now().Add(cache.ttl),
	}
	cache.mu.Unlock()
	return cleaned, nil
}

func dialWithResolvedIPs(ctx context.Context, dialer *net.Dialer, network, port string, ips []string) (net.Conn, error) {
	var lastErr error
	limit := len(ips)
	if limit > 4 {
		limit = 4
	}
	for index := 0; index < limit; index++ {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		dialCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
		conn, err := dialer.DialContext(dialCtx, network, net.JoinHostPort(ips[index], port))
		cancel()
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("no IP candidates to dial")
	}
	return nil, lastErr
}

func dialAndroidNetwork(ctx context.Context, network, address string) (net.Conn, error) {
	dialer := &net.Dialer{
		Timeout:   10 * time.Second,
		KeepAlive: 30 * time.Second,
		Resolver:  net.DefaultResolver,
	}
	host, port, err := net.SplitHostPort(address)
	if err != nil || net.ParseIP(host) != nil {
		return dialer.DialContext(ctx, network, address)
	}
	if ips, ok := androidDialIPCache.cached(host, time.Now()); ok {
		if conn, dialErr := dialWithResolvedIPs(ctx, dialer, network, port, ips); dialErr == nil {
			return conn, nil
		}
		androidDialIPCache.invalidate(host)
	}
	ips, err := androidDialIPCache.resolve(ctx, host)
	if err != nil {
		return nil, err
	}
	conn, dialErr := dialWithResolvedIPs(ctx, dialer, network, port, ips)
	if dialErr != nil {
		androidDialIPCache.invalidate(host)
	}
	return conn, dialErr
}

func init() {
	// Static Go binaries (CGO_ENABLED=0) on Android cannot read /etc/resolv.conf
	// because Android does not ship one; net.DefaultResolver then falls back to
	// [::1]:53 and fails with connection refused. Install a custom fallback
	// resolver when /etc/resolv.conf is absent.
	if _, err := os.Stat("/etc/resolv.conf"); err != nil {
		net.DefaultResolver = newAndroidResolver()
	}
}

func newAndroidResolver() *net.Resolver {
	return &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			servers := resolveAndroidDNSServers()
			dialer := &net.Dialer{Timeout: 3 * time.Second}
			var lastErr error
			for _, server := range servers {
				conn, err := dialer.DialContext(ctx, "udp", server)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			if lastErr != nil {
				return nil, lastErr
			}
			return dialer.DialContext(ctx, network, address)
		},
	}
}

func resolveAndroidDNSServers() []string {
	androidDNSCacheMu.Lock()
	defer androidDNSCacheMu.Unlock()
	if len(androidDNSCacheAddrs) > 0 && time.Since(androidDNSCacheAt) < 10*time.Minute {
		cached := append([]string(nil), androidDNSCacheAddrs...)
		return cached
	}

	servers := make([]string, 0, 8)
	if out, err := exec.Command("/system/bin/getprop").Output(); err == nil {
		servers = parseAndroidDNSProperties(out)
	}
	if len(servers) == 0 {
		servers = append(servers, defaultFallbackDNSServers...)
	}

	androidDNSCacheAddrs = append([]string(nil), servers...)
	androidDNSCacheAt = time.Now()
	return servers
}

func parseAndroidDNSProperties(raw []byte) []string {
	properties := make(map[string]string, 4)
	for _, line := range strings.Split(string(raw), "\n") {
		matches := androidDNSPropertyPattern.FindStringSubmatch(strings.TrimSuffix(line, "\r"))
		if len(matches) != 3 {
			continue
		}
		switch matches[1] {
		case "net.dns1", "net.dns2", "net.dns3", "net.dns4":
			properties[matches[1]] = matches[2]
		}
	}
	keys := make([]string, 0, len(properties))
	for key := range properties {
		keys = append(keys, key)
	}
	sort.Strings(keys)

	seen := make(map[string]bool)
	servers := make([]string, 0, len(keys))
	addServer := func(raw string) {
		host := strings.TrimSpace(raw)
		if host == "" {
			return
		}
		if ip := net.ParseIP(host); ip != nil {
			if ip.IsLoopback() || ip.IsUnspecified() {
				return
			}
			addr := net.JoinHostPort(ip.String(), "53")
			if !seen[addr] {
				seen[addr] = true
				servers = append(servers, addr)
			}
		}
	}
	for _, key := range keys {
		addServer(properties[key])
	}
	return servers
}

func loadAndroidRootCAs() *x509.CertPool {
	androidRootCAsOnce.Do(func() {
		pool, err := x509.SystemCertPool()
		if err != nil || pool == nil {
			pool = x509.NewCertPool()
		}
		certDirs := []string{
			"/apex/com.android.conscrypt/cacerts",
			"/system/etc/security/cacerts",
			"/data/misc/user/0/cacerts-added",
		}
		for _, dir := range certDirs {
			entries, err := os.ReadDir(dir)
			if err != nil {
				continue
			}
			for _, entry := range entries {
				if entry.IsDir() {
					continue
				}
				raw, err := os.ReadFile(filepath.Join(dir, entry.Name()))
				if err != nil || len(raw) == 0 {
					continue
				}
				pool.AppendCertsFromPEM(raw)
			}
		}
		androidRootCAs = pool
	})
	return androidRootCAs
}

func newAndroidTLSConfig(serverName string) *tls.Config {
	cfg := &tls.Config{
		MinVersion:         tls.VersionTLS12,
		RootCAs:            loadAndroidRootCAs(),
		ClientSessionCache: tls.NewLRUClientSessionCache(32),
	}
	if serverName != "" {
		cfg.ServerName = serverName
	}
	return cfg
}

func newAndroidHTTPTransport() *http.Transport {
	androidHTTPTransportOnce.Do(func() {
		androidHTTPTransport = &http.Transport{
			Proxy:                 http.ProxyFromEnvironment,
			DialContext:           dialAndroidNetwork,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          32,
			MaxIdleConnsPerHost:   16,
			IdleConnTimeout:       10 * time.Minute,
			TLSHandshakeTimeout:   10 * time.Second,
			ExpectContinueTimeout: 1 * time.Second,
			TLSClientConfig:       newAndroidTLSConfig(""),
		}
	})
	return androidHTTPTransport
}

func newAndroidHTTPClient(timeout time.Duration) *http.Client {
	return &http.Client{
		Timeout:   timeout,
		Transport: newAndroidHTTPTransport(),
	}
}
