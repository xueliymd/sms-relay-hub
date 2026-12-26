package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/eclipse/paho.mqtt.golang/packets"
	"nhooyr.io/websocket"
)

func writePersistentTestConfig(
	t *testing.T,
	dir, baseURL, mode, brokerURL string,
) string {
	t.Helper()
	secretBytes := make([]byte, 32)
	for index := range secretBytes {
		secretBytes[index] = byte(index + 1)
	}
	config := rootConfig{
		SchemaVersion:          2,
		Enabled:                true,
		BaseURL:                baseURL,
		AllowInsecureLocalHTTP: true,
		TransportMode:          mode,
		FallbackToHTTP:         true,
		MQTTBrokerURL:          brokerURL,
		DeviceID:               "11111111-2222-4333-8444-555555555555",
		HMACSecret:             base64.RawURLEncoding.EncodeToString(secretBytes),
		Source:                 "root_module",
		AndroidUserID:          0,
		InitialSyncMode:        "new_only",
		PollIntervalSeconds:    3,
		MaxBackoffSeconds:      60,
	}
	raw, err := json.Marshal(config)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "config.json")
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func writePersistentBody(t *testing.T, dir, content string) string {
	t.Helper()
	path := filepath.Join(dir, "body.json")
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestPersistentHTTPUploadReusesConnectionAndReturnsAllHTTPStatuses(t *testing.T) {
	statuses := []int{201, 409, 422, 500}
	var statusIndex atomic.Int32
	var newConns atomic.Int32
	var mu sync.Mutex
	type seenRequest struct {
		signature string
		deviceID  string
		key       string
		body      string
	}
	seen := make([]seenRequest, 0, len(statuses))

	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/ingest/messages" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		raw, _ := io.ReadAll(r.Body)
		mu.Lock()
		seen = append(seen, seenRequest{
			signature: r.Header.Get("X-Signature"),
			deviceID:  r.Header.Get("X-Device-Id"),
			key:       r.Header.Get("X-Idempotency-Key"),
			body:      string(raw),
		})
		mu.Unlock()
		index := int(statusIndex.Add(1)) - 1
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(statuses[index])
		_, _ = w.Write([]byte(`{"accepted":true}`))
	}))
	server.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			newConns.Add(1)
		}
	}
	server.Start()
	defer server.Close()

	dir := t.TempDir()
	configPath := writePersistentTestConfig(t, dir, server.URL, "http", "")
	bodyText := `{"source":"root_module","client_message_id":"x"}`
	bodyPath := writePersistentBody(t, dir, bodyText)
	uploader := newPersistentUploader()
	defer uploader.Close()

	for index, wantStatus := range statuses {
		key := fmt.Sprintf("msg-%d", index)
		signature := fmt.Sprintf("sig-%d", index)
		status, err := uploader.Upload(context.Background(), uploaderRequest{
			ConfigPath: configPath, Transport: "http", Endpoint: server.URL + "/api/v1/ingest/messages",
			Timestamp: "1786883696", Nonce: fmt.Sprintf("nonce-%d", index), Signature: signature,
			IdempotencyKey: key, BodyFile: bodyPath,
		})
		if err != nil || status != wantStatus {
			t.Fatalf("index=%d status=%d err=%v want=%d", index, status, err, wantStatus)
		}
	}
	if newConns.Load() != 1 {
		t.Fatalf("HTTP TCP connections=%d want=1", newConns.Load())
	}
	mu.Lock()
	defer mu.Unlock()
	for index, request := range seen {
		if request.signature != fmt.Sprintf("sig-%d", index) || request.body != bodyText ||
			request.key != fmt.Sprintf("msg-%d", index) ||
			request.deviceID != "11111111-2222-4333-8444-555555555555" {
			t.Fatalf("request %d mismatch: %+v", index, request)
		}
	}
}

func TestUploaderDaemonUnixSocketLifecycleAndResponses(t *testing.T) {
	shortRoot, err := os.MkdirTemp("", "smsu-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(shortRoot)

	var healthHits atomic.Int32
	var statusIndex atomic.Int32
	statuses := []int{201, 409}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/health":
			healthHits.Add(1)
			w.WriteHeader(http.StatusOK)
		case "/api/v1/ingest/messages":
			index := int(statusIndex.Add(1)) - 1
			w.WriteHeader(statuses[index])
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer server.Close()

	stateDir := filepath.Join(shortRoot, "state")
	configPath := writePersistentTestConfig(t, shortRoot, server.URL, "http", "")
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		t.Fatal(err)
	}
	bodyPath := writePersistentBody(t, shortRoot, `{"source":"root_module"}`)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- serveUploaderDaemon(ctx, uploaderDaemonConfig{
			stateDir: stateDir, configPath: configPath,
			idleTimeout: 30 * time.Second, healthInterval: 60 * time.Millisecond, pingInterval: 60 * time.Millisecond,
		})
	}()

	socketPath := filepath.Join(stateDir, "run", "uploader.sock")
	deadline := time.Now().Add(3 * time.Second)
	for {
		conn, dialErr := net.DialTimeout("unix", socketPath, 50*time.Millisecond)
		if dialErr == nil {
			_ = conn.Close()
			break
		}
		if time.Now().After(deadline) {
			cancel()
			t.Fatalf("socket did not appear: %v", dialErr)
		}
		time.Sleep(10 * time.Millisecond)
	}
	if runtime.GOOS != "windows" {
		info, err := os.Stat(socketPath)
		if err != nil || info.Mode().Perm() != 0o600 {
			t.Fatalf("socket mode info=%v err=%v", info, err)
		}
	}

	send := func(req uploaderRequest) (int, error) {
		conn, err := dialPersistentUploader(socketPath, stateDir, configPath, 300*time.Millisecond)
		if err != nil {
			return 0, err
		}
		defer conn.Close()
		return exchangePersistentUploader(conn, req, 2*time.Second)
	}
	baseReq := uploaderRequest{
		ConfigPath: configPath, Transport: "http", Endpoint: server.URL + "/api/v1/ingest/messages",
		Timestamp: "1786883696", Nonce: "nonce-1", Signature: "sig-1", IdempotencyKey: "key-1", BodyFile: bodyPath,
	}
	if status, err := send(baseReq); err != nil || status != 201 {
		t.Fatalf("first status=%d err=%v", status, err)
	}
	baseReq.IdempotencyKey = "key-2"
	if status, err := send(baseReq); err != nil || status != 409 {
		t.Fatalf("second status=%d err=%v (non-2xx must still be a successful protocol result)", status, err)
	}
	badReq := baseReq
	badReq.BodyFile = filepath.Join(shortRoot, "missing-body.json")
	if _, err := send(badReq); err == nil {
		t.Fatal("missing status response should make client exchange fail")
	}

	healthDeadline := time.Now().Add(2 * time.Second)
	for healthHits.Load() == 0 && time.Now().Before(healthDeadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if healthHits.Load() == 0 {
		t.Fatal("background health keepalive did not run")
	}

	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("daemon exit err=%v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("daemon did not exit after cancel")
	}
	if _, err := os.Stat(socketPath); !os.IsNotExist(err) {
		t.Fatalf("socket file was not cleaned up: err=%v", err)
	}
}

func TestPersistentWebSocketReuseKeepAliveReconnectAndAckStatus(t *testing.T) {
	var dials atomic.Int32
	var sigMu sync.Mutex
	lastSignature := ""
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/ws/ingest" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		dials.Add(1)
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
		if err != nil {
			return
		}
		defer conn.Close(websocket.StatusNormalClosure, "test done")
		ctx := r.Context()
		if err := conn.Write(ctx, websocket.MessageText, []byte(`{"type":"ready"}`)); err != nil {
			return
		}
		for {
			_, raw, err := conn.Read(ctx)
			if err != nil {
				return
			}
			var message struct {
				Type           string `json:"type"`
				IdempotencyKey string `json:"idempotency_key"`
				Signature      string `json:"signature"`
			}
			if err := json.Unmarshal(raw, &message); err != nil {
				return
			}
			if message.Type == "ping" {
				if err := conn.Write(ctx, websocket.MessageText, []byte(`{"type":"pong"}`)); err != nil {
					return
				}
				continue
			}
			sigMu.Lock()
			lastSignature = message.Signature
			sigMu.Unlock()
			if message.IdempotencyKey == "reject" {
				_ = conn.Write(ctx, websocket.MessageText, []byte(`{"type":"error","accepted":false,"status_code":409,"code":"idempotency_conflict"}`))
				continue
			}
			_ = conn.Write(ctx, websocket.MessageText, []byte(`{"type":"accepted","accepted":true,"status_code":201,"duplicate":false}`))
			if message.IdempotencyKey == "close-after" {
				return
			}
		}
	}))
	defer server.Close()

	dir := t.TempDir()
	configPath := writePersistentTestConfig(t, dir, server.URL, "ws", "")
	bodyPath := writePersistentBody(t, dir, `{"source":"root_module","client_message_id":"ws"}`)
	uploader := newPersistentUploader()
	defer uploader.Close()

	send := func(key string) (int, error) {
		return uploader.Upload(context.Background(), uploaderRequest{
			ConfigPath: configPath, Transport: "ws", Endpoint: server.URL,
			Timestamp: "1786883696", Nonce: "nonce-" + key, Signature: "sig-ws-passthrough",
			IdempotencyKey: key, BodyFile: bodyPath,
		})
	}

	if status, err := send("one"); err != nil || status != 201 {
		t.Fatalf("first status=%d err=%v", status, err)
	}
	if status, err := send("two"); err != nil || status != 201 {
		t.Fatalf("second status=%d err=%v", status, err)
	}
	if dials.Load() != 1 {
		t.Fatalf("WS dials=%d want=1", dials.Load())
	}
	sigMu.Lock()
	gotSig := lastSignature
	sigMu.Unlock()
	if gotSig != "sig-ws-passthrough" {
		t.Fatalf("WS envelope signature=%q", gotSig)
	}

	uploader.keepAliveWebSocket(context.Background())
	if status, err := send("after-ping"); err != nil || status != 201 || dials.Load() != 1 {
		t.Fatalf("after ping status=%d err=%v dials=%d", status, err, dials.Load())
	}

	if status, err := send("close-after"); err != nil || status != 201 {
		t.Fatalf("close-after status=%d err=%v", status, err)
	}
	if status, err := send("after-close"); err != nil || status != 201 {
		t.Fatalf("after-close status=%d err=%v", status, err)
	}
	if dials.Load() != 2 {
		t.Fatalf("WS reconnect dials=%d want=2", dials.Load())
	}
	if status, err := send("reject"); err != nil || status != 409 {
		t.Fatalf("reject status=%d err=%v", status, err)
	}
	if dials.Load() != 2 {
		t.Fatalf("valid 409 ack triggered reconnect dials=%d", dials.Load())
	}
}

func TestPersistentMQTTReusesClientConnection(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var connCount atomic.Int32
	var connsMu sync.Mutex
	conns := make(map[net.Conn]bool)
	var handlerWG sync.WaitGroup
	var acceptWG sync.WaitGroup
	acceptWG.Add(1)
	go func() {
		defer acceptWG.Done()
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			connCount.Add(1)
			connsMu.Lock()
			conns[conn] = true
			connsMu.Unlock()
			handlerWG.Add(1)
			go func(c net.Conn) {
				defer handlerWG.Done()
				defer func() {
					_ = c.Close()
					connsMu.Lock()
					delete(conns, c)
					connsMu.Unlock()
				}()
				_ = c.SetDeadline(time.Now().Add(10 * time.Second))
				for {
					packet, err := packets.ReadPacket(c)
					if err != nil {
						return
					}
					switch typed := packet.(type) {
					case *packets.ConnectPacket:
						ack := packets.NewControlPacket(packets.Connack).(*packets.ConnackPacket)
						ack.ReturnCode = packets.Accepted
						if err := ack.Write(c); err != nil {
							return
						}
					case *packets.PublishPacket:
						ack := packets.NewControlPacket(packets.Puback).(*packets.PubackPacket)
						ack.MessageID = typed.MessageID
						if err := ack.Write(c); err != nil {
							return
						}
					case *packets.PingreqPacket:
						pong := packets.NewControlPacket(packets.Pingresp)
						if err := pong.Write(c); err != nil {
							return
						}
					case *packets.DisconnectPacket:
						return
					}
				}
			}(conn)
		}
	}()
	defer func() {
		_ = listener.Close()
		acceptWG.Wait()
		connsMu.Lock()
		for conn := range conns {
			_ = conn.Close()
		}
		connsMu.Unlock()
		handlerWG.Wait()
	}()

	brokerURL := "mqtt://" + listener.Addr().String()
	baseURL := "http://127.0.0.1:39300"
	dir := t.TempDir()
	configPath := writePersistentTestConfig(t, dir, baseURL, "mqtt", brokerURL)
	bodyPath := writePersistentBody(t, dir, `{"source":"root_module","client_message_id":"mqtt"}`)
	uploader := newPersistentUploader()

	for _, key := range []string{"mqtt-1", "mqtt-2"} {
		status, err := uploader.Upload(context.Background(), uploaderRequest{
			ConfigPath: configPath, Transport: "mqtt", Timestamp: "1786883696",
			Nonce: "nonce-" + key, Signature: "sig-" + key, IdempotencyKey: key, BodyFile: bodyPath,
		})
		if err != nil || status != 201 {
			t.Fatalf("MQTT upload key=%s status=%d err=%v", key, status, err)
		}
	}
	uploader.Close()
	if connCount.Load() != 1 {
		t.Fatalf("MQTT connections=%d want=1", connCount.Load())
	}
}

func TestPersistentUploadWindowsExitContractAndIdleExit(t *testing.T) {
	if runtime.GOOS == "windows" {
		if code := runPersistentUpload(nil); code != 2 {
			t.Fatalf("Windows persistent-upload exit=%d want=2", code)
		}
	}

	shortRoot, err := os.MkdirTemp("", "sms-idle-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(shortRoot)
	ctx := context.Background()
	done := make(chan error, 1)
	go func() {
		done <- serveUploaderDaemon(ctx, uploaderDaemonConfig{
			stateDir:    filepath.Join(shortRoot, "state"),
			idleTimeout: 80 * time.Millisecond, healthInterval: time.Hour, pingInterval: time.Hour,
		})
	}()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("idle daemon err=%v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("idle daemon did not exit")
	}
	if _, err := os.Stat(filepath.Join(shortRoot, "state", "run", "uploader.sock")); !os.IsNotExist(err) {
		t.Fatalf("idle daemon left socket: %v", err)
	}
}

func TestPersistentWebSocketURLVariants(t *testing.T) {
	got, err := persistentWebSocketURL("wss://relay.example/base/ws", "")
	if err != nil || got != "wss://relay.example/base/ws" {
		t.Fatalf("ws URL=%q err=%v", got, err)
	}
	got, err = persistentWebSocketURL("https://relay.example/api/", "")
	if err != nil || got != "wss://relay.example/api/api/v1/ws/ingest" {
		t.Fatalf("converted URL=%q err=%v", got, err)
	}
	if _, err := persistentWebSocketURL("ftp://relay.example", ""); err == nil {
		t.Fatal("unsupported scheme accepted")
	}
}
