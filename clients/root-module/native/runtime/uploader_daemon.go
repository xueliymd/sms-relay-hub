package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/eclipse/paho.mqtt.golang"
	"nhooyr.io/websocket"
)

const (
	persistentUploadStartupTimeout     = 800 * time.Millisecond
	persistentUploadConnectRetrySleep  = 30 * time.Millisecond
	persistentUploadResponseTimeout    = 12 * time.Second
	uploaderSocketMaxLineBytes         = 64 * 1024
	uploaderIdleTimeoutDefault         = 15 * time.Minute
	uploaderHealthIntervalDefault      = 45 * time.Second
	uploaderWSKeepAliveIntervalDefault = 30 * time.Second
)

type uploaderRequest struct {
	Endpoint       string `json:"endpoint,omitempty"`
	Transport      string `json:"transport,omitempty"`
	ConfigPath     string `json:"config,omitempty"`
	Timestamp      string `json:"timestamp"`
	Nonce          string `json:"nonce"`
	Signature      string `json:"signature"`
	IdempotencyKey string `json:"idempotency_key"`
	BodyFile       string `json:"body_file"`
}

type uploaderResponse struct {
	Status int    `json:"status,omitempty"`
	Error  string `json:"error,omitempty"`
}

type uploaderDaemonConfig struct {
	stateDir       string
	configPath     string
	idleTimeout    time.Duration
	healthInterval time.Duration
	pingInterval   time.Duration
}

type persistentUploader struct {
	httpClient   *http.Client
	wsHTTPClient *http.Client

	wsMu       sync.Mutex
	wsConn     *websocket.Conn
	wsEndpoint string

	mqttMu     sync.Mutex
	mqttClient mqtt.Client
	mqttKey    string

	baseURLMu sync.RWMutex
	baseURL   string

	healthRunning atomic.Bool
}

func newPersistentUploader() *persistentUploader {
	return &persistentUploader{
		httpClient:   newAndroidHTTPClient(transportUploadTimeout),
		wsHTTPClient: &http.Client{Transport: newAndroidHTTPTransport()},
	}
}

func (u *persistentUploader) Close() {
	u.wsMu.Lock()
	u.closeWebSocketLocked()
	u.wsMu.Unlock()

	u.mqttMu.Lock()
	if u.mqttClient != nil {
		u.mqttClient.Disconnect(100)
		u.mqttClient = nil
	}
	u.mqttKey = ""
	u.mqttMu.Unlock()
}

func (u *persistentUploader) setBaseURL(base string) {
	if strings.TrimSpace(base) == "" {
		return
	}
	u.baseURLMu.Lock()
	u.baseURL = base
	u.baseURLMu.Unlock()
}

func (u *persistentUploader) getBaseURL() string {
	u.baseURLMu.RLock()
	defer u.baseURLMu.RUnlock()
	return u.baseURL
}

func parseUploaderFlags(args []string, allowed ...string) (map[string]string, error) {
	allowedSet := make(map[string]bool, len(allowed))
	for _, name := range allowed {
		allowedSet[name] = true
	}
	values := make(map[string]string, len(allowed))
	for len(args) > 0 {
		if len(args) < 2 || !allowedSet[args[0]] {
			return nil, fmt.Errorf("invalid uploader argument")
		}
		if _, exists := values[args[0]]; exists {
			return nil, fmt.Errorf("duplicate uploader argument")
		}
		values[args[0]] = args[1]
		args = args[2:]
	}
	return values, nil
}

func runPersistentUpload(args []string) int {
	if runtime.GOOS == "windows" {
		return 2
	}
	values, err := parseUploaderFlags(
		args,
		"--state-dir", "--config", "--endpoint", "--transport", "--timestamp", "--nonce",
		"--signature", "--idempotency-key", "--body-file",
	)
	if err != nil {
		return 2
	}
	stateDir := strings.TrimSpace(values["--state-dir"])
	if stateDir == "" {
		stateDir = strings.TrimSpace(os.Getenv("SMS_RELAY_STATE_DIR"))
	}
	if stateDir == "" {
		return 2
	}
	stateDir = filepath.Clean(stateDir)
	configPath := values["--config"]
	if configPath == "" {
		configPath = filepath.Join(stateDir, "config.json")
	}
	req := uploaderRequest{
		Endpoint:       values["--endpoint"],
		Transport:      values["--transport"],
		ConfigPath:     configPath,
		Timestamp:      values["--timestamp"],
		Nonce:          values["--nonce"],
		Signature:      values["--signature"],
		IdempotencyKey: values["--idempotency-key"],
		BodyFile:       values["--body-file"],
	}
	if req.Timestamp == "" || req.Nonce == "" || req.Signature == "" ||
		req.IdempotencyKey == "" || req.BodyFile == "" {
		return 2
	}

	socketPath := filepath.Join(stateDir, "run", "uploader.sock")
	conn, err := dialPersistentUploader(socketPath, stateDir, configPath, persistentUploadStartupTimeout)
	if err != nil {
		return 2
	}
	defer conn.Close()
	status, err := exchangePersistentUploader(conn, req, persistentUploadResponseTimeout)
	if err != nil || status < 100 || status > 599 {
		return 2
	}
	fmt.Println(status)
	return 0
}

func dialPersistentUploader(socketPath, stateDir, configPath string, startupTimeout time.Duration) (net.Conn, error) {
	if startupTimeout <= 0 {
		startupTimeout = persistentUploadStartupTimeout
	}
	deadline := time.Now().Add(startupTimeout)
	conn, err := net.DialTimeout("unix", socketPath, minDuration(150*time.Millisecond, startupTimeout))
	if err == nil {
		return conn, nil
	}
	_ = startDetachedUploader(stateDir, configPath)

	for time.Now().Before(deadline) {
		remaining := time.Until(deadline)
		sleepFor := minDuration(persistentUploadConnectRetrySleep, remaining)
		if sleepFor > 0 {
			time.Sleep(sleepFor)
		}
		if time.Now().After(deadline) {
			break
		}
		remaining = time.Until(deadline)
		dialTimeout := minDuration(150*time.Millisecond, remaining)
		if dialTimeout < 20*time.Millisecond {
			dialTimeout = 20 * time.Millisecond
		}
		conn, err = net.DialTimeout("unix", socketPath, dialTimeout)
		if err == nil {
			return conn, nil
		}
	}
	return nil, fmt.Errorf("persistent uploader socket unavailable")
}

func exchangePersistentUploader(conn net.Conn, req uploaderRequest, timeout time.Duration) (int, error) {
	if timeout <= 0 {
		timeout = persistentUploadResponseTimeout
	}
	if err := conn.SetDeadline(time.Now().Add(timeout)); err != nil {
		return 0, err
	}
	payload, err := json.Marshal(req)
	if err != nil {
		return 0, err
	}
	payload = append(payload, '\n')
	for written := 0; written < len(payload); {
		count, writeErr := conn.Write(payload[written:])
		if writeErr != nil {
			return 0, writeErr
		}
		written += count
	}
	line, err := readUploaderLine(conn)
	if err != nil {
		return 0, err
	}
	var resp uploaderResponse
	if err := json.Unmarshal(line, &resp); err != nil {
		return 0, err
	}
	if resp.Status < 100 || resp.Status > 599 {
		return 0, fmt.Errorf("uploader response missing HTTP status")
	}
	return resp.Status, nil
}

func readUploaderLine(reader io.Reader) ([]byte, error) {
	buffered, ok := reader.(*bufio.Reader)
	if !ok {
		buffered = bufio.NewReaderSize(reader, 4096)
	}
	line := make([]byte, 0, 256)
	for {
		fragment, err := buffered.ReadSlice('\n')
		if len(line)+len(fragment) > uploaderSocketMaxLineBytes {
			return nil, fmt.Errorf("uploader line too large")
		}
		line = append(line, fragment...)
		if err == nil {
			return bytes.TrimSpace(line), nil
		}
		if errors.Is(err, io.EOF) && len(line) > 0 {
			return bytes.TrimSpace(line), nil
		}
		if err != nil {
			return nil, err
		}
	}
}

func minDuration(a, b time.Duration) time.Duration {
	if a < b {
		return a
	}
	return b
}

func runUploaderDaemon(parent context.Context, args []string) error {
	values, err := parseUploaderFlags(args, "--state-dir", "--config")
	if err != nil {
		return err
	}
	stateDir := strings.TrimSpace(values["--state-dir"])
	if stateDir == "" {
		stateDir = strings.TrimSpace(os.Getenv("SMS_RELAY_STATE_DIR"))
	}
	if stateDir == "" {
		return fmt.Errorf("state dir required")
	}
	stateDir = filepath.Clean(stateDir)
	configPath := values["--config"]
	if configPath == "" {
		configPath = filepath.Join(stateDir, "config.json")
	}
	runDir := filepath.Join(stateDir, "run")
	if err := os.MkdirAll(runDir, 0o700); err != nil {
		return err
	}
	_ = os.Chmod(runDir, 0o700)

	ignoreHangupSignal()
	lockFile, acquired, err := acquireUploaderDaemonLock(runDir)
	if err != nil {
		return err
	}
	if !acquired {
		return nil
	}
	defer lockFile.Close()

	ctx, stop := signal.NotifyContext(parent, os.Interrupt, syscall.SIGTERM)
	defer stop()
	return serveUploaderDaemon(ctx, uploaderDaemonConfig{
		stateDir:       stateDir,
		configPath:     configPath,
		idleTimeout:    uploaderIdleTimeoutDefault,
		healthInterval: uploaderHealthIntervalDefault,
		pingInterval:   uploaderWSKeepAliveIntervalDefault,
	})
}

func serveUploaderDaemon(ctx context.Context, cfg uploaderDaemonConfig) error {
	runDir := filepath.Join(cfg.stateDir, "run")
	if err := os.MkdirAll(runDir, 0o700); err != nil {
		return err
	}
	socketPath := filepath.Join(runDir, "uploader.sock")
	if probe, err := net.DialTimeout("unix", socketPath, 150*time.Millisecond); err == nil {
		probe.Close()
		return nil
	}
	if err := os.Remove(socketPath); err != nil && !os.IsNotExist(err) {
		return err
	}
	listener, err := net.Listen("unix", socketPath)
	if err != nil {
		return err
	}
	if err := os.Chmod(socketPath, 0o600); err != nil {
		listener.Close()
		_ = os.Remove(socketPath)
		return err
	}
	defer func() {
		_ = listener.Close()
		_ = os.Remove(socketPath)
	}()
	return serveUploaderListener(ctx, listener, cfg)
}

func serveUploaderListener(ctx context.Context, listener net.Listener, cfg uploaderDaemonConfig) error {
	if cfg.idleTimeout <= 0 {
		cfg.idleTimeout = uploaderIdleTimeoutDefault
	}
	if cfg.healthInterval <= 0 {
		cfg.healthInterval = uploaderHealthIntervalDefault
	}
	if cfg.pingInterval <= 0 {
		cfg.pingInterval = uploaderWSKeepAliveIntervalDefault
	}
	serverCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	uploader := newPersistentUploader()
	defer uploader.Close()

	var lastActivityNanos atomic.Int64
	lastActivityNanos.Store(time.Now().UnixNano())
	var activeHandlers atomic.Int32
	var maintenanceWG sync.WaitGroup
	var handlersWG sync.WaitGroup
	var openConns sync.Map

	touch := func() { lastActivityNanos.Store(time.Now().UnixNano()) }

	maintenanceWG.Add(1)
	go func() {
		defer maintenanceWG.Done()
		<-serverCtx.Done()
		_ = listener.Close()
	}()

	maintenanceWG.Add(1)
	go func() {
		defer maintenanceWG.Done()
		ticker := time.NewTicker(cfg.healthInterval)
		defer ticker.Stop()
		for {
			select {
			case <-serverCtx.Done():
				return
			case <-ticker.C:
				uploader.keepAliveHTTP(serverCtx, cfg.configPath)
			}
		}
	}()

	maintenanceWG.Add(1)
	go func() {
		defer maintenanceWG.Done()
		ticker := time.NewTicker(cfg.pingInterval)
		defer ticker.Stop()
		for {
			select {
			case <-serverCtx.Done():
				return
			case <-ticker.C:
				uploader.keepAliveWebSocket(serverCtx)
			}
		}
	}()

	idleCheckInterval := minDuration(cfg.idleTimeout/5, 15*time.Second)
	if idleCheckInterval < 10*time.Millisecond {
		idleCheckInterval = 10 * time.Millisecond
	}
	maintenanceWG.Add(1)
	go func() {
		defer maintenanceWG.Done()
		ticker := time.NewTicker(idleCheckInterval)
		defer ticker.Stop()
		for {
			select {
			case <-serverCtx.Done():
				return
			case now := <-ticker.C:
				last := time.Unix(0, lastActivityNanos.Load())
				if activeHandlers.Load() == 0 && now.Sub(last) >= cfg.idleTimeout {
					cancel()
					_ = listener.Close()
					return
				}
			}
		}
	}()

	defer func() {
		cancel()
		openConns.Range(func(key, _ any) bool {
			_ = key.(net.Conn).Close()
			return true
		})
		maintenanceWG.Wait()
		handlersWG.Wait()
	}()

	for {
		conn, err := listener.Accept()
		if err != nil {
			if serverCtx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		touch()
		activeHandlers.Add(1)
		handlersWG.Add(1)
		openConns.Store(conn, struct{}{})
		go func() {
			defer func() {
				openConns.Delete(conn)
				_ = conn.Close()
				activeHandlers.Add(-1)
				touch()
				handlersWG.Done()
			}()
			handleUploaderConnection(serverCtx, conn, uploader, cfg, touch)
		}()
	}
}

func handleUploaderConnection(
	serverCtx context.Context,
	conn net.Conn,
	uploader *persistentUploader,
	cfg uploaderDaemonConfig,
	touch func(),
) {
	_ = conn.SetReadDeadline(time.Now().Add(persistentUploadResponseTimeout))
	line, err := readUploaderLine(conn)
	if err != nil || len(line) == 0 {
		writeUploaderResponse(conn, uploaderResponse{Error: "invalid_request"})
		return
	}
	var req uploaderRequest
	if err := json.Unmarshal(line, &req); err != nil {
		writeUploaderResponse(conn, uploaderResponse{Error: "invalid_request"})
		return
	}
	if req.ConfigPath == "" {
		req.ConfigPath = cfg.configPath
	}
	touch()
	reqCtx, cancel := context.WithTimeout(serverCtx, 11*time.Second)
	status, uploadErr := uploader.Upload(reqCtx, req)
	cancel()
	touch()
	if uploadErr != nil || status < 100 || status > 599 {
		writeUploaderResponse(conn, uploaderResponse{Error: "upload_failed"})
		return
	}
	writeUploaderResponse(conn, uploaderResponse{Status: status})
}

func writeUploaderResponse(conn net.Conn, resp uploaderResponse) {
	payload, err := json.Marshal(resp)
	if err != nil {
		return
	}
	payload = append(payload, '\n')
	_ = conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
	_, _ = conn.Write(payload)
}

func (u *persistentUploader) Upload(ctx context.Context, req uploaderRequest) (int, error) {
	config := rootConfig{}
	if strings.TrimSpace(req.ConfigPath) != "" {
		loaded, err := loadConfig(req.ConfigPath)
		if err != nil {
			return 0, err
		}
		config = loaded
		u.setBaseURL(config.BaseURL)
	}
	mode := strings.TrimSpace(req.Transport)
	if mode == "" {
		mode = config.TransportMode
	}
	if mode == "" {
		mode = "http"
	}
	if !validPersistentTokenField(req.Timestamp, 32) ||
		!validPersistentTokenField(req.Nonce, 256) ||
		!validPersistentTokenField(req.Signature, 512) ||
		!validPersistentTokenField(req.IdempotencyKey, 200) ||
		req.BodyFile == "" {
		return 0, fmt.Errorf("invalid upload fields")
	}
	body, err := readUploaderBody(req.BodyFile)
	if err != nil {
		return 0, err
	}
	switch mode {
	case "http":
		return uploadPersistentHTTP(ctx, u.httpClient, config, req, body)
	case "ws":
		endpoint, err := persistentWebSocketURL(req.Endpoint, config.BaseURL)
		if err != nil {
			return 0, err
		}
		envelope := persistentTransportEnvelope(config, req, body)
		return u.uploadPersistentWebSocket(ctx, endpoint, envelope)
	case "mqtt":
		envelope := persistentTransportEnvelope(config, req, body)
		return u.uploadPersistentMQTT(ctx, config, envelope)
	default:
		return 0, fmt.Errorf("unsupported persistent transport")
	}
}

func validPersistentTokenField(value string, maxBytes int) bool {
	if value == "" || len(value) > maxBytes {
		return false
	}
	for index := 0; index < len(value); index++ {
		if value[index] <= 0x20 || value[index] >= 0x7f {
			return false
		}
	}
	return true
}

func readUploaderBody(path string) ([]byte, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	body, err := io.ReadAll(io.LimitReader(file, transportRawBodyMaxBytes+1))
	if err != nil || len(body) == 0 || len(body) > transportRawBodyMaxBytes {
		return nil, fmt.Errorf("invalid body snapshot")
	}
	return body, nil
}

func persistentTransportEnvelope(config rootConfig, req uploaderRequest, body []byte) transportEnvelope {
	return transportEnvelope{
		SchemaVersion:  "1",
		DeviceID:       config.DeviceID,
		Timestamp:      req.Timestamp,
		Nonce:          req.Nonce,
		Signature:      req.Signature,
		IdempotencyKey: req.IdempotencyKey,
		PayloadB64:     base64.RawURLEncoding.EncodeToString(body),
	}
}

func uploadPersistentHTTP(
	ctx context.Context,
	client *http.Client,
	config rootConfig,
	req uploaderRequest,
	body []byte,
) (int, error) {
	endpoint := strings.TrimSpace(req.Endpoint)
	if endpoint == "" {
		if strings.TrimSpace(config.BaseURL) == "" {
			return 0, fmt.Errorf("missing endpoint")
		}
		endpoint = strings.TrimRight(config.BaseURL, "/") + "/api/v1/ingest/messages"
	}
	parsed, err := url.Parse(endpoint)
	if err != nil || parsed.Host == "" || parsed.User != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") {
		return 0, fmt.Errorf("invalid HTTP endpoint")
	}
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("X-Device-Id", config.DeviceID)
	httpReq.Header.Set("X-Timestamp", req.Timestamp)
	httpReq.Header.Set("X-Nonce", req.Nonce)
	httpReq.Header.Set("X-Signature", req.Signature)
	httpReq.Header.Set("X-Idempotency-Key", req.IdempotencyKey)
	resp, err := client.Do(httpReq)
	if err != nil {
		return 0, err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64*1024))
	_ = resp.Body.Close()
	return resp.StatusCode, nil
}

func persistentWebSocketURL(endpointOverride, baseURL string) (string, error) {
	raw := strings.TrimSpace(endpointOverride)
	if raw == "" {
		raw = strings.TrimSpace(baseURL)
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Host == "" || parsed.User != nil {
		return "", fmt.Errorf("invalid websocket endpoint")
	}
	if parsed.Scheme == "ws" || parsed.Scheme == "wss" {
		if parsed.RawQuery != "" || parsed.Fragment != "" {
			return "", fmt.Errorf("invalid websocket endpoint query")
		}
		return parsed.String(), nil
	}
	return transportWebSocketURL(raw)
}

func (u *persistentUploader) uploadPersistentWebSocket(
	parent context.Context,
	endpoint string,
	envelope transportEnvelope,
) (int, error) {
	u.wsMu.Lock()
	defer u.wsMu.Unlock()

	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		if parent.Err() != nil {
			return 0, parent.Err()
		}
		status, err := u.uploadWebSocketAttemptLocked(parent, endpoint, envelope, attempt > 0)
		if err == nil {
			return status, nil
		}
		lastErr = err
		u.closeWebSocketLocked()
	}
	return 0, lastErr
}

func (u *persistentUploader) uploadWebSocketAttemptLocked(
	parent context.Context,
	endpoint string,
	envelope transportEnvelope,
	forceNew bool,
) (int, error) {
	if forceNew || (u.wsConn != nil && u.wsEndpoint != endpoint) {
		u.closeWebSocketLocked()
	}
	ctx, cancel := context.WithTimeout(parent, 5*time.Second)
	defer cancel()

	if u.wsConn == nil {
		conn, _, err := websocket.Dial(ctx, endpoint, &websocket.DialOptions{
			CompressionMode: websocket.CompressionDisabled,
			HTTPClient:      u.wsHTTPClient,
		})
		if err != nil {
			return 0, err
		}
		u.wsConn = conn
		u.wsEndpoint = endpoint
		if _, readyRaw, err := conn.Read(ctx); err != nil {
			return 0, err
		} else {
			var ready struct {
				Type string `json:"type"`
			}
			if err := json.Unmarshal(readyRaw, &ready); err != nil || ready.Type != "ready" {
				return 0, fmt.Errorf("websocket ready frame invalid")
			}
		}
	}

	frame, err := marshalTransportFrame(envelope)
	if err != nil {
		return 0, err
	}
	if err := u.wsConn.Write(ctx, websocket.MessageText, frame); err != nil {
		return 0, err
	}
	for frames := 0; frames < 16; frames++ {
		_, rawAck, err := u.wsConn.Read(ctx)
		if err != nil {
			return 0, err
		}
		var ack struct {
			Type       string `json:"type"`
			Accepted   bool   `json:"accepted"`
			Duplicate  bool   `json:"duplicate"`
			StatusCode int    `json:"status_code"`
		}
		if err := json.Unmarshal(rawAck, &ack); err != nil {
			return 0, err
		}
		switch ack.Type {
		case "pong":
			continue
		case "ping":
			if err := u.wsConn.Write(ctx, websocket.MessageText, []byte(`{"type":"pong"}`)); err != nil {
				return 0, err
			}
			continue
		}
		status := ack.StatusCode
		if status == 0 && ack.Accepted {
			if ack.Duplicate {
				status = 200
			} else {
				status = 201
			}
		}
		if status < 100 || status > 599 {
			return 0, fmt.Errorf("websocket ack status invalid")
		}
		return status, nil
	}
	return 0, fmt.Errorf("websocket ack not received")
}

func (u *persistentUploader) closeWebSocketLocked() {
	if u.wsConn != nil {
		_ = u.wsConn.Close(websocket.StatusNormalClosure, "uploader closing")
		u.wsConn = nil
	}
	u.wsEndpoint = ""
}

func (u *persistentUploader) keepAliveWebSocket(parent context.Context) {
	u.wsMu.Lock()
	defer u.wsMu.Unlock()
	if u.wsConn == nil {
		return
	}
	ctx, cancel := context.WithTimeout(parent, 5*time.Second)
	defer cancel()
	if err := u.wsConn.Write(ctx, websocket.MessageText, []byte(`{"type":"ping"}`)); err != nil {
		u.closeWebSocketLocked()
		return
	}
	for frames := 0; frames < 8; frames++ {
		_, raw, err := u.wsConn.Read(ctx)
		if err != nil {
			u.closeWebSocketLocked()
			return
		}
		var frame struct {
			Type string `json:"type"`
		}
		if err := json.Unmarshal(raw, &frame); err != nil {
			u.closeWebSocketLocked()
			return
		}
		if frame.Type == "pong" {
			return
		}
	}
	u.closeWebSocketLocked()
}

func (u *persistentUploader) uploadPersistentMQTT(
	parent context.Context,
	config rootConfig,
	envelope transportEnvelope,
) (int, error) {
	if err := validateMQTTBrokerURL(config.MQTTBrokerURL); err != nil {
		return 0, err
	}
	payload, err := json.Marshal(envelope)
	if err != nil {
		return 0, err
	}
	u.mqttMu.Lock()
	defer u.mqttMu.Unlock()

	key := config.MQTTBrokerURL + "\x00" + resolvedMQTTTopic(config) + "\x00" + config.MQTTUsername + "\x00" + config.MQTTPassword
	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		if parent.Err() != nil {
			return 0, parent.Err()
		}
		client, err := u.mqttClientLocked(parent, config, key)
		if err != nil {
			lastErr = err
			continue
		}
		token := client.Publish(resolvedMQTTTopic(config), 1, false, payload)
		wait := minDuration(5*time.Second, timeUntilContextDeadline(parent, 5*time.Second))
		if wait <= 0 || !token.WaitTimeout(wait) {
			lastErr = fmt.Errorf("MQTT publish timeout")
		} else if err := token.Error(); err != nil {
			lastErr = err
		} else {
			return 201, nil
		}
		if u.mqttClient != nil {
			u.mqttClient.Disconnect(100)
			u.mqttClient = nil
		}
		u.mqttKey = ""
	}
	return 0, lastErr
}

func timeUntilContextDeadline(ctx context.Context, fallback time.Duration) time.Duration {
	if deadline, ok := ctx.Deadline(); ok {
		return time.Until(deadline)
	}
	return fallback
}

func (u *persistentUploader) mqttClientLocked(ctx context.Context, config rootConfig, key string) (mqtt.Client, error) {
	if u.mqttClient != nil && u.mqttKey == key && u.mqttClient.IsConnectionOpen() {
		return u.mqttClient, nil
	}
	if u.mqttClient != nil {
		u.mqttClient.Disconnect(100)
		u.mqttClient = nil
	}
	u.mqttKey = ""

	parsed, err := url.Parse(strings.TrimSpace(config.MQTTBrokerURL))
	if err != nil {
		return nil, err
	}
	broker := parsed.String()
	secure := parsed.Scheme == "mqtts" || parsed.Scheme == "wss"
	switch parsed.Scheme {
	case "mqtt":
		broker = "tcp://" + parsed.Host
	case "mqtts":
		broker = "ssl://" + parsed.Host
	}
	clientID := "sms-relay-root-" + strings.ReplaceAll(config.DeviceID, "-", "") + "-p"
	options := mqtt.NewClientOptions().
		AddBroker(broker).
		SetClientID(clientID).
		SetCleanSession(true).
		SetKeepAlive(30 * time.Second).
		SetConnectTimeout(5 * time.Second).
		SetAutoReconnect(false)
	if config.MQTTUsername != "" {
		options.SetUsername(config.MQTTUsername)
		options.SetPassword(config.MQTTPassword)
	}
	if secure {
		options.SetTLSConfig(newAndroidTLSConfig(parsed.Hostname()))
	}
	client := mqtt.NewClient(options)
	connect := client.Connect()
	wait := minDuration(5*time.Second, timeUntilContextDeadline(ctx, 5*time.Second))
	if wait <= 0 || !connect.WaitTimeout(wait) {
		client.Disconnect(0)
		return nil, fmt.Errorf("MQTT connect timeout")
	}
	if err := connect.Error(); err != nil {
		client.Disconnect(0)
		return nil, err
	}
	u.mqttClient = client
	u.mqttKey = key
	return client, nil
}

func (u *persistentUploader) keepAliveHTTP(parent context.Context, defaultConfigPath string) {
	if !u.healthRunning.CompareAndSwap(false, true) {
		return
	}
	defer u.healthRunning.Store(false)

	base := u.getBaseURL()
	if base == "" && defaultConfigPath != "" {
		if config, err := loadConfig(defaultConfigPath); err == nil {
			base = config.BaseURL
		}
	}
	if strings.TrimSpace(base) == "" {
		return
	}
	healthURL := strings.TrimRight(base, "/") + "/api/v1/health"
	ctx, cancel := context.WithTimeout(parent, 10*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, healthURL, nil)
	if err != nil {
		return
	}
	resp, err := u.httpClient.Do(req)
	if err != nil {
		return
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
	_ = resp.Body.Close()
}
