package main

import (
	"bytes"
	"context"
	"crypto/rand"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
	"unicode"

	"github.com/google/uuid"
)

//go:embed static/jsqr.js
var jsQRScript string

const webConsoleCSP = "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

func renderWebConsoleHTML() string {
	return strings.Replace(webConsoleHTML, "</body>", "<script>\n"+jsQRScript+"\n</script>\n<script>\n"+webConsoleQRPatchScript+"\n</script>\n</body>", 1)
}

const (
	webConsoleAddress     = "127.0.0.1:35000"
	webConsoleIdleTimeout = 10 * time.Minute
	webTokenHeader        = "X-SMS-Relay-Token"
)

type webOptions struct {
	configPath    string
	stateDir      string
	listenAddress string
	servicePath   string
}

type webConfigView struct {
	Enabled                bool   `json:"enabled"`
	BaseURL                string `json:"base_url"`
	AllowInsecureLocalHTTP bool   `json:"allow_insecure_local_http"`
	TransportMode          string `json:"transport_mode"`
	FallbackToHTTP         bool   `json:"fallback_to_http"`
	MQTTBrokerURL          string `json:"mqtt_broker_url"`
	MQTTTopic              string `json:"mqtt_topic"`
	MQTTUsername           string `json:"mqtt_username"`
	HasMQTTPassword        bool   `json:"has_mqtt_password"`
	DeviceID               string `json:"device_id"`
	AndroidUserID          int    `json:"android_user_id"`
	PollIntervalSeconds    int    `json:"poll_interval_seconds"`
	MaxBackoffSeconds      int    `json:"max_backoff_seconds"`
	WatcherIdleSeconds     int    `json:"watcher_idle_seconds"`
	SMSDatabasePath        string `json:"sms_database_path"`
	HasHMACSecret          bool   `json:"has_hmac_secret"`
	AllowQueryBattery      bool   `json:"allow_query_battery"`
	AllowQueryRecentSMS    bool   `json:"allow_query_recent_sms"`
	AllowTriggerUpload     bool   `json:"allow_trigger_upload"`
}

type webStatusView struct {
	State           string   `json:"state"`
	Detail          string   `json:"detail"`
	PendingCount    int      `json:"pending_count"`
	UpdatedAt       string   `json:"updated_at"`
	DatabasePath    string   `json:"database_path,omitempty"`
	DatabaseSource  string   `json:"database_source,omitempty"`
	DatabaseMaxID   int64    `json:"database_max_id,omitempty"`
	DatabaseColumns []string `json:"database_columns,omitempty"`
	DatabaseError   string   `json:"database_error,omitempty"`
	ReaderMode      string   `json:"reader_mode,omitempty"`
	DatabaseCursor  int64    `json:"database_cursor,omitempty"`
	DatabaseUpdated string   `json:"database_updated_at,omitempty"`
}

type webConfigUpdate struct {
	Enabled                bool   `json:"enabled"`
	BaseURL                string `json:"base_url"`
	AllowInsecureLocalHTTP bool   `json:"allow_insecure_local_http"`
	TransportMode          string `json:"transport_mode"`
	FallbackToHTTP         *bool  `json:"fallback_to_http"`
	MQTTBrokerURL          string `json:"mqtt_broker_url"`
	MQTTTopic              string `json:"mqtt_topic"`
	MQTTUsername           string `json:"mqtt_username"`
	MQTTPassword           string `json:"mqtt_password"`
	DeviceID               string `json:"device_id"`
	AndroidUserID          int    `json:"android_user_id"`
	PollIntervalSeconds    int    `json:"poll_interval_seconds"`
	MaxBackoffSeconds      int    `json:"max_backoff_seconds"`
	WatcherIdleSeconds     int    `json:"watcher_idle_seconds"`
	SMSDatabasePath        string `json:"sms_database_path"`
	ReplaceHMACSecret      bool   `json:"replace_hmac_secret"`
	HMACSecret             string `json:"hmac_secret"`
	AllowQueryBattery      bool   `json:"allow_query_battery"`
	AllowQueryRecentSMS    bool   `json:"allow_query_recent_sms"`
	AllowTriggerUpload     bool   `json:"allow_trigger_upload"`
}

type webDatabaseRequest struct {
	Path          string `json:"path"`
	AndroidUserID int    `json:"android_user_id"`
}

type webDatabaseView struct {
	Valid     bool     `json:"valid"`
	Path      string   `json:"path,omitempty"`
	Source    string   `json:"source,omitempty"`
	ErrorCode string   `json:"error_code,omitempty"`
	MaxID     int64    `json:"max_id,omitempty"`
	Rows      int64    `json:"rows,omitempty"`
	Columns   []string `json:"columns,omitempty"`
}

type enrollmentQRPayload struct {
	Version   int    `json:"v"`
	Type      string `json:"type"`
	URL       string `json:"url"`
	DeviceID  string `json:"device_id"`
	Token     string `json:"token"`
	ExpiresAt string `json:"expires_at"`
}

type enrollmentRequest struct {
	QRText string `json:"qr_text"`
}

type enrollmentCredential struct {
	DeviceID   string `json:"device_id"`
	DeviceName string `json:"device_name"`
	ClientType string `json:"client_type"`
	AuthKind   string `json:"auth_kind"`
	HMACSecret string `json:"hmac_secret"`
}

type webConsoleHandler struct {
	configPath          string
	stateDir            string
	token               string
	expectedHost        string
	lastActive          atomic.Int64
	workerRunning       func() bool
	startService        func() error
	databaseProbe       func(context.Context, int, string) webDatabaseView
	enrollmentClient    func(context.Context, enrollmentQRPayload) (enrollmentCredential, error)
	installModuleUpdate func(context.Context, string, string) (moduleUpdateInstallResult, error)
	rcsProbe            func(context.Context) rcsProbeReport
}

func newWebConsoleHandler(configPath, stateDir, token, expectedHost string) *webConsoleHandler {
	handler := &webConsoleHandler{
		configPath:   configPath,
		stateDir:     stateDir,
		token:        token,
		expectedHost: expectedHost,
	}
	handler.workerRunning = func() bool { return workerProcessRunning(stateDir) }
	handler.databaseProbe = probeWebDatabase
	handler.enrollmentClient = exchangeEnrollment
	handler.installModuleUpdate = func(ctx context.Context, baseURL, stateDir string) (moduleUpdateInstallResult, error) {
		return downloadAndInstallRootModuleUpdate(ctx, baseURL, stateDir, "", nil, nil)
	}
	handler.rcsProbe = runRootRCSProbe
	handler.touch()
	return handler
}

func (handler *webConsoleHandler) touch() {
	handler.lastActive.Store(time.Now().UnixNano())
}

func (handler *webConsoleHandler) lastActivity() time.Time {
	return time.Unix(0, handler.lastActive.Load())
}

func (handler *webConsoleHandler) ServeHTTP(response http.ResponseWriter, request *http.Request) {
	response.Header().Set("Cache-Control", "no-store")
	response.Header().Set("X-Content-Type-Options", "nosniff")
	response.Header().Set("Content-Security-Policy", webConsoleCSP)

	if request.URL.Path == "/" {
		if request.Host != handler.expectedHost || request.Method != http.MethodGet {
			http.Error(response, "request_rejected", http.StatusForbidden)
			return
		}
		handler.touch()
		response.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = io.WriteString(response, renderWebConsoleHTML())
		return
	}

	if request.Header.Get(webTokenHeader) != handler.token {
		http.Error(response, "authentication_required", http.StatusUnauthorized)
		return
	}
	if request.Host != handler.expectedHost {
		http.Error(response, "request_rejected", http.StatusForbidden)
		return
	}
	handler.touch()

	switch request.URL.Path {
	case "/api/config":
		handler.handleConfig(response, request)
	case "/api/status":
		handler.handleStatus(response, request)
	case "/api/database/validate":
		handler.handleDatabaseValidate(response, request)
	case "/api/database/redetect":
		handler.handleDatabaseRedetect(response, request)
	case "/api/enrollment":
		handler.handleEnrollment(response, request)
	case "/api/module-update/check":
		handler.handleModuleUpdateCheck(response, request)
	case "/api/module-update/install":
		handler.handleModuleUpdateInstall(response, request)
	case "/api/rcs-probe":
		handler.handleRCSProbe(response, request)
	case "/api/heartbeat":
		if request.Method != http.MethodPost {
			http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
			return
		}
		response.WriteHeader(http.StatusNoContent)
	default:
		http.NotFound(response, request)
	}
}

func (handler *webConsoleHandler) handleStatus(response http.ResponseWriter, request *http.Request) {
	if request.Method != http.MethodGet {
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
		return
	}
	view := webStatusView{State: "unknown"}
	if _, err := os.Stat(handler.configPath); errors.Is(err, os.ErrNotExist) {
		view.State = "not_configured"
	} else if _, err := os.Stat(filepath.Join(handler.stateDir, "disabled")); err == nil {
		view.State = "disabled"
	} else if handler.workerRunning != nil && !handler.workerRunning() {
		view.State = "worker_stopped"
	} else if status, err := readRuntimeStatus(handler.stateDir); err == nil {
		view.State = status.State
		view.Detail = status.Detail
		view.UpdatedAt = status.UpdatedAt
	}
	view.PendingCount = countPendingMessages(handler.stateDir)
	if diagnostic, err := readReaderDiagnostic(handler.stateDir); err == nil {
		view.DatabasePath = diagnostic.Path
		view.DatabaseSource = diagnostic.Source
		view.DatabaseMaxID = diagnostic.MaxID
		view.DatabaseColumns = diagnostic.Columns
		view.DatabaseError = diagnostic.ErrorCode
		view.ReaderMode = diagnostic.Mode
		view.DatabaseCursor = diagnostic.Cursor
		view.DatabaseUpdated = diagnostic.UpdatedAt
	}
	writeWebJSON(response, http.StatusOK, view)
}

func probeWebDatabase(ctx context.Context, userID int, databasePath string) webDatabaseView {
	if userID < 0 {
		return webDatabaseView{ErrorCode: "android_user_invalid"}
	}
	source := "manual"
	paths := []string{strings.TrimSpace(databasePath)}
	if paths[0] == "" {
		source = "automatic"
		paths = discoverSQLiteDatabases(userID)
	}
	if len(paths) == 0 {
		return webDatabaseView{Source: source, ErrorCode: "database_not_found"}
	}
	info, err := validateSQLiteDatabase(ctx, paths[0])
	if err != nil {
		return webDatabaseView{Path: paths[0], Source: source, ErrorCode: databaseErrorCode(err)}
	}
	return webDatabaseView{Valid: true, Path: info.Path, Source: source, MaxID: info.MaxID, Rows: info.Rows, Columns: info.Columns}
}

func databaseErrorCode(err error) string {
	if errors.Is(err, os.ErrNotExist) {
		return "database_not_found"
	}
	if errors.Is(err, os.ErrPermission) {
		return "database_permission_denied"
	}
	message := strings.ToLower(err.Error())
	switch {
	case strings.Contains(message, "required column"):
		return "sms_columns_missing"
	case strings.Contains(message, "invalid sms database path"), strings.Contains(message, "outside telephonyprovider"):
		return "database_path_invalid"
	default:
		return "database_open_failed"
	}
}

func (handler *webConsoleHandler) decodeDatabaseRequest(response http.ResponseWriter, request *http.Request) (webDatabaseRequest, bool) {
	if request.Method != http.MethodPost {
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
		return webDatabaseRequest{}, false
	}
	expectedOrigin := "http://" + handler.expectedHost
	if origin := request.Header.Get("Origin"); origin != "" && origin != expectedOrigin {
		writeWebJSON(response, http.StatusForbidden, map[string]string{"error": "request_rejected"})
		return webDatabaseRequest{}, false
	}
	if !strings.HasPrefix(request.Header.Get("Content-Type"), "application/json") {
		writeWebJSON(response, http.StatusUnsupportedMediaType, map[string]string{"error": "json_required"})
		return webDatabaseRequest{}, false
	}
	decoder := json.NewDecoder(io.LimitReader(request.Body, 4097))
	decoder.DisallowUnknownFields()
	var value webDatabaseRequest
	if err := decoder.Decode(&value); err != nil || decoder.Decode(&struct{}{}) != io.EOF {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "config_invalid"})
		return webDatabaseRequest{}, false
	}
	value.Path = strings.TrimSpace(value.Path)
	return value, true
}

func parseEnrollmentQR(raw string, now time.Time) (enrollmentQRPayload, error) {
	if strings.TrimSpace(raw) == "" || len(raw) > 4096 {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment QR text")
	}
	decoder := json.NewDecoder(strings.NewReader(raw))
	decoder.DisallowUnknownFields()
	var payload enrollmentQRPayload
	if err := decoder.Decode(&payload); err != nil {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment QR text")
	}
	if err := decoder.Decode(&struct{}{}); err != io.EOF {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment QR text")
	}
	if payload.Version != 1 || payload.Type != "sms-relay-enroll" {
		return enrollmentQRPayload{}, fmt.Errorf("unsupported enrollment QR")
	}
	parsedURL, err := url.Parse(strings.TrimSpace(payload.URL))
	if err != nil || parsedURL.Host == "" || parsedURL.User != nil || parsedURL.RawQuery != "" || parsedURL.Fragment != "" {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment URL")
	}
	if parsedURL.Scheme != "http" && parsedURL.Scheme != "https" {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment URL")
	}
	deviceID, err := uuid.Parse(strings.TrimSpace(payload.DeviceID))
	if err != nil {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment device")
	}
	token := strings.TrimSpace(payload.Token)
	if len(token) < 32 || len(token) > 256 || strings.IndexFunc(token, unicode.IsSpace) >= 0 {
		return enrollmentQRPayload{}, fmt.Errorf("invalid enrollment token")
	}
	expiresAt, err := time.Parse(time.RFC3339, strings.TrimSpace(payload.ExpiresAt))
	if err != nil || !expiresAt.After(now) {
		return enrollmentQRPayload{}, fmt.Errorf("enrollment QR expired")
	}
	payload.URL = strings.TrimRight(parsedURL.String(), "/")
	payload.DeviceID = deviceID.String()
	payload.Token = token
	payload.ExpiresAt = expiresAt.UTC().Format(time.RFC3339)
	return payload, nil
}

func exchangeEnrollment(ctx context.Context, payload enrollmentQRPayload) (enrollmentCredential, error) {
	body, err := json.Marshal(map[string]string{
		"device_id":            payload.DeviceID,
		"enrollment_token":     payload.Token,
		"expected_client_type": "root_module",
	})
	if err != nil {
		return enrollmentCredential{}, err
	}
	request, err := http.NewRequestWithContext(
		ctx,
		http.MethodPost,
		strings.TrimRight(payload.URL, "/")+"/api/v1/enrollment/consume",
		bytes.NewReader(body),
	)
	if err != nil {
		return enrollmentCredential{}, err
	}
	request.Header.Set("Accept", "application/json")
	request.Header.Set("Content-Type", "application/json")
	client := newAndroidHTTPClient(15 * time.Second)
	client.CheckRedirect = func(_ *http.Request, _ []*http.Request) error {
		return http.ErrUseLastResponse
	}
	response, err := client.Do(request)
	if err != nil {
		return enrollmentCredential{}, err
	}
	defer response.Body.Close()
	rawResponse, err := io.ReadAll(io.LimitReader(response.Body, 16*1024+1))
	if err != nil || len(rawResponse) > 16*1024 {
		return enrollmentCredential{}, fmt.Errorf("enrollment response unavailable")
	}
	if response.StatusCode < http.StatusOK || response.StatusCode >= http.StatusMultipleChoices {
		if response.StatusCode == http.StatusConflict && strings.Contains(string(rawResponse), "device_client_type_mismatch") {
			return enrollmentCredential{}, fmt.Errorf("status_409_mismatch: enrollment exchange returned %d", response.StatusCode)
		}
		if response.StatusCode == http.StatusBadRequest {
			return enrollmentCredential{}, fmt.Errorf("status_400_rejected: enrollment exchange returned %d", response.StatusCode)
		}
		if response.StatusCode == http.StatusGone {
			return enrollmentCredential{}, fmt.Errorf("status_410_expired: enrollment exchange returned %d", response.StatusCode)
		}
		return enrollmentCredential{}, fmt.Errorf("enrollment exchange returned %d", response.StatusCode)
	}
	decoder := json.NewDecoder(bytes.NewReader(rawResponse))
	decoder.DisallowUnknownFields()
	var credential enrollmentCredential
	if err := decoder.Decode(&credential); err != nil || decoder.Decode(&struct{}{}) != io.EOF {
		return enrollmentCredential{}, fmt.Errorf("invalid enrollment response")
	}
	deviceID, err := uuid.Parse(strings.TrimSpace(credential.DeviceID))
	if err != nil || deviceID.String() != payload.DeviceID || credential.ClientType != "root_module" || credential.AuthKind != "hmac" {
		return enrollmentCredential{}, fmt.Errorf("enrollment credential mismatch")
	}
	secret, err := normalizeHMACSecret(credential.HMACSecret)
	if err != nil {
		return enrollmentCredential{}, fmt.Errorf("invalid enrollment credential")
	}
	credential.DeviceID = deviceID.String()
	credential.HMACSecret = secret
	return credential, nil
}

func (handler *webConsoleHandler) handleEnrollment(response http.ResponseWriter, request *http.Request) {
	if request.Method != http.MethodPost {
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
		return
	}
	expectedOrigin := "http://" + handler.expectedHost
	if origin := request.Header.Get("Origin"); origin != "" && origin != expectedOrigin {
		writeWebJSON(response, http.StatusForbidden, map[string]string{"error": "request_rejected"})
		return
	}
	if !strings.HasPrefix(request.Header.Get("Content-Type"), "application/json") {
		writeWebJSON(response, http.StatusUnsupportedMediaType, map[string]string{"error": "json_required"})
		return
	}
	decoder := json.NewDecoder(io.LimitReader(request.Body, 4097))
	decoder.DisallowUnknownFields()
	var enrollment enrollmentRequest
	if err := decoder.Decode(&enrollment); err != nil || decoder.Decode(&struct{}{}) != io.EOF {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "enrollment_invalid"})
		return
	}
	payload, err := parseEnrollmentQR(enrollment.QRText, time.Now().UTC())
	if err != nil {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": classifyEnrollmentParseError(enrollment.QRText, err)})
		return
	}
	if handler.enrollmentClient == nil {
		writeWebJSON(response, http.StatusBadGateway, map[string]string{"error": "enrollment_exchange_failed"})
		return
	}
	credential, err := handler.enrollmentClient(request.Context(), payload)
	if err != nil {
		code := "enrollment_exchange_failed"
		if strings.Contains(err.Error(), "status_409_mismatch") {
			code = "enrollment_client_type_mismatch"
		} else if strings.Contains(err.Error(), "status_400_rejected") || strings.Contains(err.Error(), "status_410_expired") {
			code = "enrollment_rejected_or_expired"
		}
		writeWebJSON(response, http.StatusBadGateway, map[string]string{"error": code})
		return
	}
	current, err := loadWebConsoleConfig(handler.configPath)
	if err != nil {
		writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_unavailable"})
		return
	}
	secret, err := normalizeHMACSecret(credential.HMACSecret)
	if err != nil {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "credential_invalid"})
		return
	}
	deviceID, err := uuid.Parse(strings.TrimSpace(credential.DeviceID))
	if err != nil || deviceID.String() != payload.DeviceID || credential.ClientType != "root_module" || credential.AuthKind != "hmac" {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "credential_invalid"})
		return
	}
	parsedURL, err := url.Parse(payload.URL)
	if err != nil {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "enrollment_invalid"})
		return
	}
	candidate := current
	candidate.SchemaVersion = 2
	candidate.Source = "root_module"
	candidate.BaseURL = payload.URL
	candidate.DeviceID = deviceID.String()
	candidate.HMACSecret = secret
	candidate.Enabled = true
	candidate.AllowInsecureLocalHTTP = current.AllowInsecureLocalHTTP || parsedURL.Scheme == "http"
	candidate.InitialSyncMode = "new_only"
	candidate.WatcherIdleSeconds = effectiveWatcherIdleSeconds(current.WatcherIdleSeconds)
	if err := validateConfig(candidate); err != nil {
		writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "config_invalid"})
		return
	}
	if err := writeConfigAtomic(handler.configPath, candidate); err != nil {
		writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_write_failed"})
		return
	}
	if err := writePrivateMarker(filepath.Join(handler.stateDir, "run", "config.changed")); err != nil {
		writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "reload_signal_failed"})
		return
	}
	disabledMarker := filepath.Join(handler.stateDir, "disabled")
	if err := os.Remove(disabledMarker); err != nil && !errors.Is(err, os.ErrNotExist) {
		writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "state_update_failed"})
		return
	}
	if handler.startService != nil && handler.workerRunning != nil && !handler.workerRunning() {
		if err := handler.startService(); err != nil {
			_ = writePrivateMarker(disabledMarker)
			writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "service_start_failed"})
			return
		}
	}
	wakeWorkerWait(handler.stateDir)
	writeWebJSON(response, http.StatusOK, configToWebView(candidate))
}

func (handler *webConsoleHandler) handleDatabaseValidate(response http.ResponseWriter, request *http.Request) {
	value, ok := handler.decodeDatabaseRequest(response, request)
	if !ok {
		return
	}
	result := handler.databaseProbe(request.Context(), value.AndroidUserID, value.Path)
	status := http.StatusOK
	if !result.Valid {
		status = http.StatusUnprocessableEntity
	}
	writeWebJSON(response, status, result)
}

func (handler *webConsoleHandler) handleDatabaseRedetect(response http.ResponseWriter, request *http.Request) {
	value, ok := handler.decodeDatabaseRequest(response, request)
	if !ok {
		return
	}
	result := handler.databaseProbe(request.Context(), value.AndroidUserID, "")
	if !result.Valid {
		writeWebJSON(response, http.StatusUnprocessableEntity, result)
		return
	}
	if _, err := os.Stat(handler.configPath); errors.Is(err, os.ErrNotExist) {
		writeWebJSON(response, http.StatusOK, result)
		return
	}
	current, err := loadWebConsoleConfig(handler.configPath)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeWebJSON(response, http.StatusOK, result)
			return
		}
		writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_unavailable"})
		return
	}
	current.SMSDatabasePath = ""
	current.AndroidUserID = value.AndroidUserID
	if err := writeConfigAtomic(handler.configPath, current); err != nil {
		writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_write_failed"})
		return
	}
	_ = writePrivateMarker(filepath.Join(handler.stateDir, "run", "config.changed"))
	wakeWorkerWait(handler.stateDir)
	writeWebJSON(response, http.StatusOK, result)
}

func (handler *webConsoleHandler) handleRCSProbe(response http.ResponseWriter, request *http.Request) {
	if request.Method != http.MethodGet {
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
		return
	}
	probe := handler.rcsProbe
	if probe == nil {
		probe = runRootRCSProbe
	}
	ctx, cancel := context.WithTimeout(request.Context(), 25*time.Second)
	defer cancel()
	writeWebJSON(response, http.StatusOK, probe(ctx))
}

func (handler *webConsoleHandler) handleConfig(response http.ResponseWriter, request *http.Request) {
	switch request.Method {
	case http.MethodGet:
		config, err := loadWebConsoleConfig(handler.configPath)
		if err != nil {
			writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_unavailable"})
			return
		}
		writeWebJSON(response, http.StatusOK, configToWebView(config))
	case http.MethodPost:
		expectedOrigin := "http://" + handler.expectedHost
		if origin := request.Header.Get("Origin"); origin != "" && origin != expectedOrigin {
			writeWebJSON(response, http.StatusForbidden, map[string]string{"error": "request_rejected"})
			return
		}
		if !strings.HasPrefix(request.Header.Get("Content-Type"), "application/json") {
			writeWebJSON(response, http.StatusUnsupportedMediaType, map[string]string{"error": "json_required"})
			return
		}
		decoder := json.NewDecoder(io.LimitReader(request.Body, 16*1024+1))
		decoder.DisallowUnknownFields()
		var update webConfigUpdate
		if err := decoder.Decode(&update); err != nil {
			writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "config_invalid"})
			return
		}
		if err := decoder.Decode(&struct{}{}); err != io.EOF {
			writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "config_invalid"})
			return
		}
		current, err := loadWebConsoleConfig(handler.configPath)
		if err != nil {
			writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_unavailable"})
			return
		}
		normalizedBaseURL, normalizeErr := normalizeBaseURL(update.BaseURL, update.AllowInsecureLocalHTTP)
		if normalizeErr != nil {
			writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "config_invalid"})
			return
		}
		fallbackToHTTP := current.FallbackToHTTP
		if update.FallbackToHTTP != nil {
			fallbackToHTTP = *update.FallbackToHTTP
		}
		candidate := rootConfig{
			SchemaVersion:          current.SchemaVersion,
			Enabled:                update.Enabled,
			BaseURL:                normalizedBaseURL,
			AllowInsecureLocalHTTP: update.AllowInsecureLocalHTTP,
			TransportMode:          strings.TrimSpace(update.TransportMode),
			FallbackToHTTP:         fallbackToHTTP,
			MQTTBrokerURL:          strings.TrimSpace(update.MQTTBrokerURL),
			MQTTTopic:              strings.TrimSpace(update.MQTTTopic),
			MQTTUsername:           strings.TrimSpace(update.MQTTUsername),
			MQTTPassword:           current.MQTTPassword,
			DeviceID:               strings.TrimSpace(update.DeviceID),
			HMACSecret:             current.HMACSecret,
			Source:                 current.Source,
			AndroidUserID:          update.AndroidUserID,
			InitialSyncMode:        current.InitialSyncMode,
			PollIntervalSeconds:    update.PollIntervalSeconds,
			MaxBackoffSeconds:      update.MaxBackoffSeconds,
			WatcherIdleSeconds:     effectiveWatcherIdleSeconds(update.WatcherIdleSeconds),
			CommandPollIntervalRaw: current.CommandPollIntervalRaw,
			SMSDatabasePath:        strings.TrimSpace(update.SMSDatabasePath),
			AllowQueryBattery:      update.AllowQueryBattery,
			AllowQueryRecentSMS:    update.AllowQueryRecentSMS,
			AllowTriggerUpload:     update.AllowTriggerUpload,
		}
		if update.ReplaceHMACSecret {
			normalizedSecret, err := normalizeHMACSecret(update.HMACSecret)
			if err != nil {
				writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "credential_invalid"})
				return
			}
			candidate.HMACSecret = normalizedSecret
		} else if update.HMACSecret != "" {
			writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "credential_confirmation_required"})
			return
		}
		if update.MQTTPassword != "" {
			candidate.MQTTPassword = update.MQTTPassword
		}
		if err := validateConfig(candidate); err != nil {
			writeWebJSON(response, http.StatusUnprocessableEntity, map[string]string{"error": "config_invalid"})
			return
		}
		if candidate.SMSDatabasePath != "" {
			validated := handler.databaseProbe(request.Context(), candidate.AndroidUserID, candidate.SMSDatabasePath)
			if !validated.Valid {
				writeWebJSON(response, http.StatusUnprocessableEntity, validated)
				return
			}
		}
		if err := writeConfigAtomic(handler.configPath, candidate); err != nil {
			writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "config_write_failed"})
			return
		}
		if err := writePrivateMarker(filepath.Join(handler.stateDir, "run", "config.changed")); err != nil {
			writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "reload_signal_failed"})
			return
		}
		disabledMarker := filepath.Join(handler.stateDir, "disabled")
		if candidate.Enabled {
			_, markerErr := os.Stat(disabledMarker)
			wasDisabled := markerErr == nil
			if err := os.Remove(disabledMarker); err != nil && !errors.Is(err, os.ErrNotExist) {
				writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "state_update_failed"})
				return
			}
			if handler.startService != nil && (wasDisabled || handler.workerRunning != nil && !handler.workerRunning()) {
				if err := handler.startService(); err != nil {
					_ = writePrivateMarker(disabledMarker)
					writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "service_start_failed"})
					return
				}
			}
		} else if err := writePrivateMarker(disabledMarker); err != nil {
			writeWebJSON(response, http.StatusInternalServerError, map[string]string{"error": "state_update_failed"})
			return
		}
		wakeWorkerWait(handler.stateDir)
		_ = syncModuleUpdateJSON("", candidate.BaseURL)
		writeWebJSON(response, http.StatusOK, configToWebView(candidate))
	default:
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
	}
}

func (handler *webConsoleHandler) handleModuleUpdateCheck(response http.ResponseWriter, request *http.Request) {
	if request.Method != http.MethodGet {
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
		return
	}
	cfg, err := loadConfig(handler.configPath)
	if err != nil || strings.TrimSpace(cfg.BaseURL) == "" {
		writeWebJSON(response, http.StatusBadRequest, map[string]string{"error": "config_missing"})
		return
	}
	result, err := checkRootModuleUpdate(request.Context(), cfg.BaseURL, "", nil)
	if err != nil {
		writeWebJSON(response, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeWebJSON(response, http.StatusOK, result)
}

func (handler *webConsoleHandler) handleModuleUpdateInstall(response http.ResponseWriter, request *http.Request) {
	if request.Method != http.MethodPost {
		http.Error(response, "method_not_allowed", http.StatusMethodNotAllowed)
		return
	}
	expectedOrigin := "http://" + handler.expectedHost
	if origin := request.Header.Get("Origin"); origin != "" && origin != expectedOrigin {
		writeWebJSON(response, http.StatusForbidden, map[string]string{"error": "request_rejected"})
		return
	}
	cfg, err := loadConfig(handler.configPath)
	if err != nil || strings.TrimSpace(cfg.BaseURL) == "" {
		writeWebJSON(response, http.StatusBadRequest, map[string]string{"error": "config_missing"})
		return
	}
	installer := handler.installModuleUpdate
	if installer == nil {
		installer = func(ctx context.Context, baseURL, stateDir string) (moduleUpdateInstallResult, error) {
			return downloadAndInstallRootModuleUpdate(ctx, baseURL, stateDir, "", nil, nil)
		}
	}
	result, err := installer(request.Context(), cfg.BaseURL, handler.stateDir)
	if err != nil || !result.Installed {
		if result.DownloadedPath != "" || result.Message != "" {
			if err != nil {
				result.Error = err.Error()
			} else if result.Error == "" {
				result.Error = result.Message
			}
			result.Installed = false
			writeWebJSON(response, http.StatusBadGateway, result)
			return
		}
		if err != nil {
			writeWebJSON(response, http.StatusBadGateway, map[string]string{"error": err.Error()})
			return
		}
		writeWebJSON(response, http.StatusBadGateway, map[string]string{"error": "module_flash_not_installed"})
		return
	}
	writeWebJSON(response, http.StatusOK, result)
}

func configToWebView(config rootConfig) webConfigView {
	return webConfigView{
		Enabled:                config.Enabled,
		BaseURL:                config.BaseURL,
		AllowInsecureLocalHTTP: config.AllowInsecureLocalHTTP,
		TransportMode:          effectiveTransportMode(config.TransportMode),
		FallbackToHTTP:         config.FallbackToHTTP,
		MQTTBrokerURL:          config.MQTTBrokerURL,
		MQTTTopic:              config.MQTTTopic,
		MQTTUsername:           config.MQTTUsername,
		HasMQTTPassword:        config.MQTTPassword != "",
		DeviceID:               config.DeviceID,
		AndroidUserID:          config.AndroidUserID,
		PollIntervalSeconds:    config.PollIntervalSeconds,
		MaxBackoffSeconds:      config.MaxBackoffSeconds,
		WatcherIdleSeconds:     effectiveWatcherIdleSeconds(config.WatcherIdleSeconds),
		SMSDatabasePath:        config.SMSDatabasePath,
		HasHMACSecret:          config.HMACSecret != "",
		AllowQueryBattery:      config.AllowQueryBattery,
		AllowQueryRecentSMS:    config.AllowQueryRecentSMS,
		AllowTriggerUpload:     config.AllowTriggerUpload,
	}
}

func bootstrapRootConfig() rootConfig {
	return rootConfig{
		SchemaVersion:       2,
		Source:              "root_module",
		AndroidUserID:       0,
		InitialSyncMode:     "new_only",
		TransportMode:       "http",
		FallbackToHTTP:      true,
		PollIntervalSeconds: 3,
		MaxBackoffSeconds:   300,
		WatcherIdleSeconds:  1,
		SMSDatabasePath:     "",
	}
}

func effectiveTransportMode(value string) string {
	if value == "" {
		return "http"
	}
	return value
}

func effectiveWatcherIdleSeconds(value int) int {
	if value < 1 {
		return 1
	}
	return value
}

func normalizeHMACSecret(value string) (string, error) {
	normalized := strings.TrimRight(strings.TrimSpace(value), "=")
	if _, err := decodeSecret(normalized); err != nil {
		return "", err
	}
	return normalized, nil
}

func loadWebConsoleConfig(path string) (rootConfig, error) {
	config, err := loadConfig(path)
	if err == nil {
		return config, nil
	}
	if errors.Is(err, os.ErrNotExist) {
		return bootstrapRootConfig(), nil
	}
	return rootConfig{}, err
}

func writeWebJSON(response http.ResponseWriter, status int, value any) {
	response.Header().Set("Content-Type", "application/json; charset=utf-8")
	response.WriteHeader(status)
	_ = json.NewEncoder(response).Encode(value)
}

func writeConfigAtomic(path string, config rootConfig) error {
	raw, err := json.MarshalIndent(config, "", "  ")
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	return writePrivateFileAtomic(path, raw)
}

func writePrivateMarker(path string) error {
	return writePrivateFileAtomic(path, nil)
}

func wakeWorkerWait(stateDir string) {
	if runtime.GOOS == "windows" {
		return
	}
	rawPID, err := os.ReadFile(filepath.Join(stateDir, "run", "worker.pid"))
	if err != nil {
		return
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(rawPID)))
	if err != nil || pid <= 0 {
		return
	}
	process, err := os.FindProcess(pid)
	if err != nil {
		return
	}
	_ = process.Signal(syscall.Signal(10))
}

func readRuntimeStatus(stateDir string) (webStatusView, error) {
	path := filepath.Join(stateDir, "run", "status.json")
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || runtime.GOOS != "windows" && info.Mode().Perm()&0o077 != 0 || info.Size() > 1024 {
		return webStatusView{}, fmt.Errorf("runtime status unavailable")
	}
	file, err := os.Open(path)
	if err != nil {
		return webStatusView{}, err
	}
	defer file.Close()
	decoder := json.NewDecoder(io.LimitReader(file, 1024))
	decoder.DisallowUnknownFields()
	var status webStatusView
	if err := decoder.Decode(&status); err != nil {
		return webStatusView{}, err
	}
	if status.State == "" || status.Detail != "" && len(status.Detail) > 64 || len(status.UpdatedAt) > 64 {
		return webStatusView{}, fmt.Errorf("runtime status invalid")
	}
	return status, nil
}

func countRegularJSON(directory string) int {
	entries, err := os.ReadDir(directory)
	if err != nil {
		return 0
	}
	count := 0
	for _, entry := range entries {
		if entry.Type().IsRegular() && strings.HasSuffix(entry.Name(), ".json") {
			count++
		}
	}
	return count
}

func countPendingMessages(stateDir string) int {
	count := countRegularJSON(filepath.Join(stateDir, "spool"))
	inflightEntries, err := os.ReadDir(filepath.Join(stateDir, "run", "inflight"))
	if err != nil {
		return count
	}
	for _, entry := range inflightEntries {
		if entry.IsDir() {
			count += countRegularJSON(filepath.Join(stateDir, "run", "inflight", entry.Name()))
		}
	}
	return count
}

func workerProcessRunning(stateDir string) bool {
	rawPID, err := os.ReadFile(filepath.Join(stateDir, "run", "worker.pid"))
	if err != nil {
		return false
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(rawPID)))
	if err != nil || pid <= 0 {
		return false
	}
	cmdline, err := os.ReadFile(filepath.Join("/proc", strconv.Itoa(pid), "cmdline"))
	return err == nil && strings.Contains(strings.ReplaceAll(string(cmdline), "\x00", " "), "service.sh")
}

func startServiceProcess(servicePath, stateDir string) error {
	if !filepath.IsAbs(servicePath) || filepath.Base(servicePath) != "service.sh" {
		return fmt.Errorf("invalid service path")
	}
	command := exec.Command("/system/bin/sh", servicePath)
	command.Stdin = nil
	command.Stdout = nil
	command.Stderr = nil
	if err := command.Start(); err != nil {
		return err
	}
	if err := command.Process.Release(); err != nil {
		return err
	}
	for attempt := 0; attempt < 30; attempt++ {
		if workerProcessRunning(stateDir) {
			return nil
		}
		time.Sleep(100 * time.Millisecond)
	}
	return fmt.Errorf("service did not start")
}

func writePrivateFileAtomic(path string, content []byte) error {
	directory := filepath.Dir(path)
	if err := os.MkdirAll(directory, 0o700); err != nil {
		return err
	}
	if err := os.Chmod(directory, 0o700); err != nil {
		return err
	}
	temporary, err := os.CreateTemp(directory, ".sms-relay-web-*")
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
	if _, err := temporary.Write(content); err != nil {
		return err
	}
	if err := temporary.Sync(); err != nil {
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	if err := os.Rename(temporaryPath, path); err != nil {
		return err
	}
	removeTemporary = false
	return os.Chmod(path, 0o600)
}

func validateWebListenAddress(address string) error {
	if address != webConsoleAddress {
		return fmt.Errorf("web console must use loopback port 35000")
	}
	return nil
}

func parseWebOptions(args []string) (webOptions, error) {
	if len(args) != 8 {
		return webOptions{}, fmt.Errorf("invalid web arguments")
	}
	values := make(map[string]string, 4)
	for index := 0; index < len(args); index += 2 {
		name := args[index]
		if name != "--config" && name != "--state-dir" && name != "--listen" && name != "--service" {
			return webOptions{}, fmt.Errorf("unknown web argument")
		}
		if _, exists := values[name]; exists {
			return webOptions{}, fmt.Errorf("duplicate web argument")
		}
		values[name] = args[index+1]
	}
	if values["--config"] == "" || values["--state-dir"] == "" || values["--service"] == "" {
		return webOptions{}, fmt.Errorf("missing web path")
	}
	if err := validateWebListenAddress(values["--listen"]); err != nil {
		return webOptions{}, err
	}
	return webOptions{
		configPath:    values["--config"],
		stateDir:      values["--state-dir"],
		listenAddress: values["--listen"],
		servicePath:   values["--service"],
	}, nil
}

func newWebSessionToken() (string, error) {
	raw := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, raw); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(raw), nil
}

func webTokenPath(stateDir string) string {
	return filepath.Join(stateDir, "run", "web.token")
}

func readWebToken(stateDir string) (string, error) {
	path := webTokenPath(stateDir)
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0o077 != 0 || info.Size() > 256 {
		return "", fmt.Errorf("web token unavailable")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	token := strings.TrimSpace(string(raw))
	if token == "" {
		return "", fmt.Errorf("web token unavailable")
	}
	return token, nil
}

func runWebConsole(options webOptions) error {
	ignoreHangupSignal()
	if _, err := loadWebConsoleConfig(options.configPath); err != nil {
		return err
	}
	if err := validateWebListenAddress(options.listenAddress); err != nil {
		return err
	}
	listener, err := net.Listen("tcp4", options.listenAddress)
	if err != nil {
		return err
	}
	token, err := newWebSessionToken()
	if err != nil {
		_ = listener.Close()
		return err
	}
	if err := writePrivateFileAtomic(webTokenPath(options.stateDir), []byte(token+"\n")); err != nil {
		_ = listener.Close()
		return err
	}
	defer os.Remove(webTokenPath(options.stateDir))
	webURLPath := filepath.Join(options.stateDir, "run", "web.url")
	_ = writePrivateFileAtomic(webURLPath, []byte("http://"+options.listenAddress+"/#"+token+"\n"))
	defer os.Remove(webURLPath)
	handler := newWebConsoleHandler(options.configPath, options.stateDir, token, options.listenAddress)
	handler.startService = func() error { return startServiceProcess(options.servicePath, options.stateDir) }
	webPIDPath := filepath.Join(options.stateDir, "run", "web.pid")
	if err := writePrivateFileAtomic(webPIDPath, []byte(strconv.Itoa(os.Getpid())+"\n")); err != nil {
		_ = listener.Close()
		return err
	}
	defer os.Remove(webPIDPath)
	return serveWebConsole(listener, handler, webConsoleIdleTimeout)
}

func serveWebConsole(listener net.Listener, handler *webConsoleHandler, idleTimeout time.Duration) error {
	server := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    8 * 1024,
	}
	serveResult := make(chan error, 1)
	go func() {
		serveResult <- server.Serve(listener)
	}()
	checkInterval := idleTimeout / 4
	if checkInterval < 10*time.Millisecond {
		checkInterval = 10 * time.Millisecond
	}
	if checkInterval > time.Second {
		checkInterval = time.Second
	}
	ticker := time.NewTicker(checkInterval)
	defer ticker.Stop()
	for {
		select {
		case err := <-serveResult:
			if errors.Is(err, http.ErrServerClosed) {
				return nil
			}
			return err
		case <-ticker.C:
			if time.Since(handler.lastActivity()) >= idleTimeout {
				_ = server.Close()
				err := <-serveResult
				if errors.Is(err, http.ErrServerClosed) {
					return nil
				}
				return err
			}
		}
	}
}

const webConsoleHTML = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#F7F8FC">
<meta name="color-scheme" content="light">
<title>短信中转 · Root 转发</title>
<style>
:root{
  --bg:#F7F8FC;
  --card:#FFFFFF;
  --border:#EEF0F5;
  --text:#111318;
  --text-2:#334155;
  --muted:#6B7280;
  --primary:#2563EB;
  --primary-soft:#EFF6FF;
  --primary-text:#1D4ED8;
  --nav-pill:#DBEAFE;
  --danger-bg:#FEF2F2;
  --danger-text:#DC2626;
  --danger-border:#FEE2E2;
  font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Hiragino Sans GB","Microsoft YaHei",Roboto,sans-serif;
  color:#111318;
  background:#F7F8FC;
  color-scheme:light;
  -webkit-text-size-adjust:100%;
}
*{box-sizing:border-box}
html,body{margin:0;padding:0;background:#F7F8FC;color:#111318;min-height:100%}
body{-webkit-tap-highlight-color:transparent}
[hidden]{display:none!important}
button,input,select,textarea{font:inherit}
button{cursor:pointer;-webkit-tap-highlight-color:transparent}
button:disabled{opacity:.55;cursor:not-allowed}
svg{display:block}

.console-top{
  position:sticky;
  top:0;
  z-index:30;
  background:#F7F8FC;
  border-bottom:1px solid #EDF0F5;
  padding-top:env(safe-area-inset-top);
  padding-top:env(safe-area-inset-top,0px);
}
.console-top-inner{max-width:760px;margin:0 auto;padding:14px 16px 10px}
.console-header{display:flex;align-items:center;justify-content:space-between;gap:12px}
.header-titles{flex:1 1 auto;min-width:0}
h1{margin:0;font-size:26px;line-height:1.25;font-weight:700;letter-spacing:-.02em;color:#111318;white-space:nowrap}
.header-sub{margin:5px 0 0;font-size:13px;color:#5F6368;line-height:1.4;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.brand-tag{color:#2563EB;font-weight:600}
.dot-sep{margin:0 5px;color:#9CA3AF}
.header-right{display:flex;align-items:center;gap:8px;flex-shrink:0}
#status{
  display:inline-block;
  max-width:132px;
  padding:5px 10px;
  border-radius:999px;
  background:#EFF6FF;
  border:1px solid #DBEAFE;
  color:#1D4ED8;
  font-size:12px;
  font-weight:600;
  line-height:1.3;
  white-space:nowrap;
  overflow:hidden;
  text-overflow:ellipsis;
}
.icon-btn{
  width:40px;
  height:40px;
  min-height:40px;
  padding:0;
  border-radius:12px;
  background:#FFFFFF;
  border:1px solid #EEF0F5;
  color:#334155;
  display:inline-flex;
  align-items:center;
  justify-content:center;
  flex:0 0 40px;
  transition:background .15s,color .15s;
}
.icon-btn:active{background:#EFF6FF;color:#2563EB}
.icon-btn svg{width:20px;height:20px}
.icon-btn.is-spinning svg{animation:spin .8s linear infinite}
@keyframes spin{to{transform:rotate(360deg)}}

.shell{max-width:760px;margin:0 auto;padding:0 14px 160px}
.shell{padding-bottom:calc(160px + env(safe-area-inset-bottom,0px))}
body.tab-logs .shell{padding-bottom:100px}
body.tab-logs .shell{padding-bottom:calc(100px + env(safe-area-inset-bottom,0px))}
.section-caption{font-size:14px;font-weight:700;color:#2563EB;padding:10px 4px 8px;line-height:1.4}

.status-card{
  display:grid;
  grid-template-columns:minmax(0,1fr) auto;
  gap:14px;
  align-items:center;
  margin:2px 0 14px;
  padding:16px;
  border:1px solid #EEF0F5;
  border-radius:16px;
  background:#FFFFFF;
  color:#111318;
  box-shadow:0 2px 10px rgba(17,24,39,.03);
}
.status-label-row{display:flex;align-items:center;gap:7px;margin-bottom:6px}
.status-dot{width:8px;height:8px;border-radius:50%;background:#94A3B8;flex-shrink:0}
.status-dot.ok{background:#16A34A}
.status-dot.info{background:#2563EB}
.status-dot.warn{background:#D97706}
.status-dot.err{background:#DC2626}
.status-label{display:block;font-size:12.5px;color:#6B7280;line-height:1.3}
.status-value{display:block;font-size:18px;line-height:1.35;color:#111318;font-weight:700;word-break:break-word}
.status-detail{margin:6px 0 0;font-size:12px;color:#5F6368;line-height:1.45;word-break:break-word}
.status-time{display:block;margin-top:3px;font-size:11.5px;color:#94A3B8;line-height:1.3}
.pending-box{background:#F5F8FF;border:1px solid #E8EFFC;border-radius:14px;padding:10px 14px;text-align:right;min-width:96px}
.pending-num{display:flex;align-items:baseline;justify-content:flex-end;gap:4px;margin-top:4px}
#pending_count{font-size:24px;line-height:1.15;font-weight:700;color:#2563EB}
.unit{font-size:12px;color:#6B7280}

.console-panel{display:none}
.console-panel.active{display:grid;gap:14px}
.console-card{
  background:#FFFFFF;
  border:1px solid #EEF0F5;
  border-radius:16px;
  padding:16px;
  box-shadow:0 2px 10px rgba(17,24,39,.03);
}
#manual_auth_box{margin:4px 0 14px;border-color:#BFDBFE;background:#FFFFFF}
.card-head{display:flex;align-items:center;gap:10px;min-height:28px;user-select:none}
.card-head.card-toggle{cursor:pointer;border-radius:10px}
.card-head.card-toggle:focus-visible{outline:2px solid #2563EB;outline-offset:4px}
.card-icon{
  width:32px;
  height:32px;
  border-radius:10px;
  background:#EFF6FF;
  color:#2563EB;
  display:inline-flex;
  align-items:center;
  justify-content:center;
  flex:0 0 32px;
}
.card-icon svg{width:18px;height:18px}
.card-title{flex:1 1 auto;min-width:0;margin:0;font-size:15.5px;font-weight:700;color:#111318;line-height:1.35}
.chevron{width:20px;height:20px;color:#9CA3AF;flex:0 0 20px;transition:transform .18s ease}
.console-card.is-collapsed .card-body{display:none}
.console-card.is-collapsed .card-head.card-toggle .chevron{transform:rotate(0deg)}
.console-card:not(.is-collapsed) .card-head.card-toggle .chevron{transform:rotate(90deg)}
.card-body{margin-top:12px}
.card-body > .hint:first-child{margin-top:0}
.group-title{margin:16px 0 10px;font-size:13.5px;font-weight:700;color:#2563EB;line-height:1.4}
.group-title:first-child{margin-top:0}

.hint{margin:0 0 10px;color:#6B7280;font-size:12.5px;line-height:1.6}
small,.small-note{display:block;color:#6B7280;font-size:12px;line-height:1.5;margin-top:4px;font-weight:400}
.code-inline{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:12px;color:#334155;word-break:break-all}

.grid{display:grid;grid-template-columns:1fr 1fr;gap:14px}
.wide{grid-column:1/-1}
.field{display:flex;flex-direction:column;gap:7px;min-width:0}
.field-label{font-size:14px;font-weight:600;color:#334155;line-height:1.4}
input[type="text"],input[type="password"],input[type="number"],input[type="url"],input:not([type]),select,textarea{
  width:100%;
  min-height:46px;
  border:1px solid #E2E8F0;
  border-radius:12px;
  background:#F8FAFC;
  padding:11px 12px;
  font-size:15px;
  line-height:1.4;
  color:#111318;
  transition:border-color .15s,background .15s,box-shadow .15s;
}
input:focus,select:focus,textarea:focus{
  outline:none;
  border-color:#2563EB;
  background:#FFFFFF;
  box-shadow:0 0 0 3px rgba(37,99,235,.12);
}
textarea{resize:vertical;min-height:84px;word-break:break-all}
.file-hidden{display:none}

.switch-row{
  display:flex;
  align-items:center;
  justify-content:space-between;
  gap:12px;
  min-height:56px;
  padding:10px 0;
  cursor:pointer;
}
.switch-row + .switch-row{border-top:1px solid #F3F4F6}
.switch-text{flex:1 1 auto;min-width:0;display:flex;flex-direction:column;gap:3px}
.switch-title{font-size:15px;font-weight:600;color:#111318;line-height:1.35}
.switch-desc{font-size:12.5px;color:#6B7280;line-height:1.45}
.switch-control{position:relative;display:inline-block;width:46px;height:28px;flex:0 0 46px}
.switch-control input{position:absolute;inset:0;width:46px;height:28px;margin:0;opacity:0;cursor:pointer;z-index:2}
.switch-slider{
  position:absolute;
  top:0;left:0;right:0;bottom:0;
  background:#CBD5E1;
  border-radius:999px;
  transition:background .2s ease;
}
.switch-slider::before{
  content:"";
  position:absolute;
  top:2px;
  left:2px;
  width:24px;
  height:24px;
  border-radius:50%;
  background:#FFFFFF;
  box-shadow:0 1px 3px rgba(15,23,42,.22);
  transition:transform .2s ease;
}
.switch-control input:checked + .switch-slider{background:#2563EB}
.switch-control input:checked + .switch-slider::before{transform:translateX(18px)}
.switch-control input:focus-visible + .switch-slider{box-shadow:0 0 0 3px rgba(37,99,235,.2)}
.switch-sublist{margin-left:14px;padding-left:14px;border-left:2px solid #EEF2FF}

.button-row{display:flex;flex-wrap:wrap;gap:10px;margin-top:4px}
button.btn-primary,button.btn-secondary,button.btn-danger,.button-row button,.actions button{
  min-height:44px;
  border-radius:12px;
  padding:0 15px;
  font-size:14.5px;
  font-weight:600;
  line-height:1.2;
  display:inline-flex;
  align-items:center;
  justify-content:center;
  gap:6px;
  white-space:nowrap;
  border:1px solid transparent;
  transition:background .15s,border-color .15s,opacity .15s;
}
.btn-primary,.button-row button.btn-primary{background:#2563EB;color:#FFFFFF;border-color:#2563EB}
.btn-secondary,.button-row button.btn-secondary{background:#EFF6FF;color:#1D4ED8;border-color:#DBEAFE}
.btn-danger,.button-row button.btn-danger{background:#FEF2F2;color:#DC2626;border-color:#FEE2E2}
.btn-primary:active{background:#1D4ED8}
.btn-secondary:active{background:#DBEAFE}
.btn-danger:active{background:#FEE2E2}
.button-row button{flex:1 1 132px}
.button-row .btn-compact{flex:0 0 auto}
.stack-buttons{display:grid;gap:10px;margin-top:12px}
.stack-buttons .btn-primary,.stack-buttons .btn-secondary{width:100%}

.info-panel{
  border:1px solid #E8EFFC;
  background:#F8FAFF;
  border-radius:14px;
  padding:12px 14px;
  margin-bottom:12px;
}
.info-panel .hint:last-child{margin-bottom:0}
.kv-list{display:grid;gap:0}
.kv-row{
  display:flex;
  align-items:baseline;
  justify-content:space-between;
  gap:14px;
  padding:10px 0;
  border-bottom:1px solid #F3F4F6;
}
.kv-row:last-child{border-bottom:0;padding-bottom:0}
.kv-key{flex:0 0 auto;font-size:13.5px;color:#6B7280;white-space:nowrap;line-height:1.4}
.kv-val{flex:1 1 auto;min-width:0;text-align:right;font-size:13.5px;font-weight:600;color:#111318;line-height:1.45;word-break:break-all}
.path-val{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:12px;font-weight:500}
.path-actions{display:flex;flex-direction:column;gap:10px}
.path-item{padding:10px 12px;border:1px solid #F1F5F9;border-radius:12px;background:#FAFBFD}
.path-top{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:6px}
.path-name{font-size:13px;font-weight:600;color:#334155;white-space:nowrap}
.path-addr{font-size:12px;color:#1D4ED8;word-break:break-all;line-height:1.5;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}
.btn-mini{min-height:32px;padding:0 10px;font-size:12.5px;border-radius:9px}

details.mqtt-box{
  margin-top:10px;
  border:1px solid #EEF0F5;
  border-radius:12px;
  background:#FAFBFD;
  padding:12px 14px;
}
details.mqtt-box summary{cursor:pointer;font-size:14px;font-weight:600;color:#1D4ED8;list-style-position:inside;line-height:1.4}
details.mqtt-box .grid{margin-top:12px}

.diagnostic{
  font-size:12.5px;
  color:#334155;
  line-height:1.6;
  background:#F8FAFC;
  border:1px solid #EEF0F5;
  border-radius:12px;
  padding:11px 12px;
  word-break:break-word;
  margin:8px 0 12px;
}
.diag-pre{
  margin:0 0 12px;
  padding:12px;
  border-radius:12px;
  background:#F8FAFC;
  border:1px solid #EEF0F5;
  font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;
  font-size:12px;
  line-height:1.6;
  color:#334155;
  white-space:pre-wrap;
  word-break:break-word;
  max-height:240px;
  overflow:auto;
}
.event-log{display:grid;gap:8px;max-height:360px;overflow-y:auto;margin-top:8px}
.log-item{
  display:grid;
  grid-template-columns:auto auto minmax(0,1fr);
  gap:8px;
  align-items:baseline;
  padding:9px 11px;
  border-radius:10px;
  background:#F8FAFC;
  border:1px solid #F1F5F9;
  font-size:12.5px;
  line-height:1.5;
}
.log-time{color:#94A3B8;font-variant-numeric:tabular-nums;white-space:nowrap;font-size:11.5px}
.log-tag{color:#1D4ED8;font-weight:600;white-space:nowrap}
.log-msg{color:#334155;word-break:break-word;min-width:0}

.qr-panel video{width:100%;max-height:280px;border-radius:12px;background:#0F172A;margin-top:10px}
.qr-textarea{margin:10px 0}

.actions{
  position:fixed;
  left:12px;
  right:12px;
  bottom:68px;
  bottom:calc(68px + env(safe-area-inset-bottom,0px));
  z-index:35;
  pointer-events:none;
}
.actions-inner{
  pointer-events:auto;
  max-width:732px;
  margin:0 auto;
  display:flex;
  align-items:center;
  justify-content:space-between;
  gap:10px;
  padding:10px 12px;
  background:rgba(255,255,255,.97);
  backdrop-filter:blur(12px);
  -webkit-backdrop-filter:blur(12px);
  border:1px solid #EEF0F5;
  border-radius:16px;
  box-shadow:0 4px 20px rgba(17,24,39,.08);
}
.dirty-hint{font-size:12.5px;color:#6B7280;line-height:1.35;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.dirty-hint.is-dirty{color:#D97706;font-weight:600}
.actions-btns{display:flex;align-items:center;gap:8px;flex-shrink:0;margin-left:auto}
.actions button{min-width:0;padding:0 16px}
#save{min-width:126px}

.bottom-nav{
  position:fixed;
  left:0;
  right:0;
  bottom:0;
  z-index:40;
  display:flex;
  overflow-x:auto;
  align-items:center;
  justify-content:space-around;
  gap:4px;
  background:rgba(255,255,255,0.96);
  backdrop-filter:blur(16px);
  -webkit-backdrop-filter:blur(16px);
  border-top:1px solid #E8ECF3;
  padding:6px 10px 6px;
  padding-bottom:env(safe-area-inset-bottom);
  padding-bottom:calc(env(safe-area-inset-bottom,0px) + 6px);
  scrollbar-width:none;
}
.bottom-nav::-webkit-scrollbar{display:none}
.bottom-tab{
  flex:1 1 0;
  min-width:64px;
  background:transparent;
  border:0;
  padding:2px 4px;
  display:flex;
  flex-direction:column;
  align-items:center;
  justify-content:center;
  gap:4px;
  color:#4E5562;
  border-radius:14px;
  min-height:50px;
}
.bottom-tab-icon{
  width:56px;
  height:30px;
  max-width:100%;
  border-radius:16px;
  display:flex;
  align-items:center;
  justify-content:center;
  background:transparent;
  transition:background .18s ease,color .18s ease;
}
.bottom-tab-icon svg{width:22px;height:22px}
.tab-label{font-size:12.5px;line-height:1.2;color:#4E5562;font-weight:400;white-space:nowrap}
.bottom-tab.active{color:#2563EB}
.bottom-tab.active .bottom-tab-icon{background:#DBEAFE;color:#2563EB}
.bottom-tab.active .tab-label{color:#2563EB;font-weight:700}

@media(max-width:600px){
  h1{font-size:24px}
  #status{max-width:104px;font-size:11.5px;padding:4px 8px}
  .grid{grid-template-columns:1fr}
  .wide{grid-column:auto}
  .status-card{padding:14px;gap:10px}
  .status-value{font-size:16.5px}
  .pending-box{padding:8px 11px;min-width:82px}
  input,select,textarea{font-size:16px}
  .button-row button{flex:1 1 128px;padding:0 12px;font-size:14px}
  .dirty-hint{max-width:108px}
  .actions button{padding:0 13px;font-size:14px}
}
@media(max-width:360px){
  .header-right{gap:6px}
  #status{max-width:88px}
  .dirty-hint{display:none}
  .log-item{grid-template-columns:auto minmax(0,1fr)}
  .log-time{grid-column:1/-1}
}
</style>
</head>
<body>
<div class="console-top">
  <div class="console-top-inner">
    <header class="console-header">
      <div class="header-titles">
        <h1>短信中转</h1>
        <p class="header-sub"><span class="brand-tag">Root 转发</span><span class="dot-sep">·</span><span id="header_summary">正在读取本机服务状态</span></p>
      </div>
      <div class="header-right">
        <span id="status">正在连接</span>
        <button id="refresh_now" class="icon-btn" type="button" aria-label="刷新状态" title="刷新运行状态">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 11a8 8 0 1 0-2.3 5.7"/><path d="M20 4v7h-7"/></svg>
        </button>
      </div>
    </header>
  </div>
</div>

<main class="shell">
  <section class="console-card" id="manual_auth_box" hidden>
    <div class="card-head">
      <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3 4 6v6c0 5 3.5 8 8 9 4.5-1 8-4 8-9V6z"/><path d="M9.5 12.5 11 14l3.5-3.5"/></svg></span>
      <h2 class="card-title">手动访问控制台</h2>
    </div>
    <div class="card-body">
      <p class="hint">配置文件目录：<span class="code-inline">/data/adb/sms-relay</span>（<span class="code-inline">/data/adb/sms-relay/config.json</span>）。如果直接手动输入 <span class="code-inline">http://127.0.0.1:35000</span> 打开，请查看控制台地址文件 <span class="code-inline">/data/adb/sms-relay/run/web.url</span> 复制完整链接，或把 <span class="code-inline">/data/adb/sms-relay/run/web.token</span> 的内容粘贴到下方：</p>
      <label class="field" for="manual_token_input">
        <span class="field-label">会话令牌（web.token）</span>
        <input id="manual_token_input" type="password" placeholder="粘贴 web.token 内容" autocomplete="off">
      </label>
      <div class="stack-buttons">
        <button id="apply_manual_token" class="btn-primary" type="button">连接控制台</button>
      </div>
    </div>
  </section>

  <form id="config" novalidate>
    <section class="console-panel active" id="panel-quick" aria-label="首页">
      <div class="section-caption">首页 · 快速配置与运行状态</div>
      <section class="status-card" aria-live="polite">
        <div>
          <div class="status-label-row"><span class="status-dot" id="status_dot"></span><span class="status-label">服务状态</span></div>
          <strong class="status-value" id="service_status">正在读取</strong>
          <p class="status-detail" id="status_detail">正在获取运行详情</p>
          <span class="status-time" id="status_updated_at"></span>
        </div>
        <div class="pending-box">
          <span class="status-label">待处理队列</span>
          <div class="pending-num"><strong id="pending_count">--</strong><span class="unit">条</span></div>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v8"/><path d="M6.3 6.3a8 8 0 1 0 11.4 0"/></svg></span>
          <h2 class="card-title">转发开关</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <label class="switch-row" for="enabled">
            <span class="switch-text">
              <span class="switch-title">启用短信转发</span>
              <span class="switch-desc">开启后自动监听并上传新收到的短信；关闭时停止转发，配置与队列保留</span>
            </span>
            <span class="switch-control"><input id="enabled" type="checkbox"><span class="switch-slider"></span></span>
          </label>
          <p class="hint" style="margin:6px 0 0">在配置已完成且其他字段无未保存修改时，拨动开关会自动保存并热生效；否则请点击底部「保存并热生效」。</p>
          <div class="button-row" style="margin-top:10px">
            <button id="quick_refresh" class="btn-secondary" type="button">刷新运行状态</button>
            <button id="go_config" class="btn-secondary" type="button">平台与通道配置</button>
            <button id="go_advanced" class="btn-secondary" type="button">高级与在线更新</button>
          </div>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 12h4l2-5 4 10 2-5h6"/></svg></span>
          <h2 class="card-title">监听、队列与最近转发</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body kv-list">
          <div class="kv-row"><span class="kv-key">读取模式</span><span class="kv-val" id="kv_reader_mode">--</span></div>
          <div class="kv-row"><span class="kv-key">数据库来源</span><span class="kv-val" id="kv_db_source">--</span></div>
          <div class="kv-row"><span class="kv-key">当前游标</span><span class="kv-val" id="kv_db_cursor">--</span></div>
          <div class="kv-row"><span class="kv-key">数据库最大 ID</span><span class="kv-val" id="kv_db_max_id">--</span></div>
          <div class="kv-row"><span class="kv-key">状态更新时间</span><span class="kv-val" id="kv_updated_at">--</span></div>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 7a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/></svg></span>
          <h2 class="card-title">配置目录与控制台地址</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body path-actions">
          <div class="path-item">
            <div class="path-top"><span class="path-name">配置文件绝对路径</span><button class="btn-secondary btn-mini" type="button" data-copy-label="配置文件路径" data-copy="/data/adb/sms-relay/config.json">复制路径</button></div>
            <div class="path-addr">/data/adb/sms-relay/config.json</div>
          </div>
          <div class="path-item">
            <div class="path-top"><span class="path-name">本机控制台地址文件</span><button class="btn-secondary btn-mini" type="button" data-copy-label="控制台地址文件路径" data-copy="/data/adb/sms-relay/run/web.url">复制路径</button></div>
            <div class="path-addr">/data/adb/sms-relay/run/web.url</div>
          </div>
          <p class="hint" style="margin:0">浏览器无法直接跳转 Android 私有目录。为避免部分机型文件管理器跳转闪退，请复制上方路径后，到 MT 管理器或常用 Root 文件管理器中手动输入打开。</p>
        </div>
      </section>
    </section>

    <section class="console-panel" id="panel-transport" aria-label="配置">
      <div class="section-caption">配置 · 上报通道与凭据</div>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M10 13a5 5 0 0 0 7.5.5l2-2a5 5 0 0 0-7-7l-1.2 1.2"/><path d="M14 11a5 5 0 0 0-7.5-.5l-2 2a5 5 0 0 0 7 7l1.2-1.2"/></svg></span>
          <h2 class="card-title">平台与设备配置</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body grid">
          <label class="field wide" for="base_url">
            <span class="field-label">接收平台地址</span>
            <input id="base_url" autocomplete="url" required placeholder="https://你的平台地址">
          </label>
          <label class="switch-row wide" for="allow_insecure_local_http" style="padding:4px 0">
            <span class="switch-text">
              <span class="switch-title">允许本地私网 HTTP</span>
              <span class="switch-desc">平台使用 http:// 或内网 IP 地址时需要开启</span>
            </span>
            <span class="switch-control"><input id="allow_insecure_local_http" type="checkbox"><span class="switch-slider"></span></span>
          </label>
          <label class="field wide" for="device_id">
            <span class="field-label">设备 ID（UUID）</span>
            <input id="device_id" autocomplete="off" required placeholder="后台设备 UUID">
          </label>
          <div class="wide">
            <div class="hint" id="hmac_hint" style="margin-bottom:8px">正在读取 HMAC 密钥状态…</div>
            <label class="field" for="hmac_secret">
              <span class="field-label">HMAC 密钥（首次设置或替换）</span>
              <input id="hmac_secret" type="password" autocomplete="new-password" placeholder="已配置时留空保持不变">
            </label>
          </div>
          <label class="switch-row wide" for="replace_hmac_secret" style="padding:4px 0">
            <span class="switch-text">
              <span class="switch-title">确认设置或替换 HMAC 密钥</span>
              <span class="switch-desc">出于安全不会回显旧密钥；只有勾选此项并填写新密钥才会更换</span>
            </span>
            <span class="switch-control"><input id="replace_hmac_secret" type="checkbox"><span class="switch-slider"></span></span>
          </label>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><path d="M14 14h3v3h-3zM20 14h1M14 20h1M20 17v4"/></svg></span>
          <h2 class="card-title">扫码导入后台设备配置</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body qr-panel">
          <p class="hint">在网页管理端设备页为 Root 模块生成二维码，然后在这里扫描。二维码仅一次有效，默认 5 分钟过期；不支持相机时可粘贴二维码内容或选择二维码图片。</p>
          <div class="button-row">
            <button id="scan_qr" class="btn-primary" type="button">扫描二维码</button>
            <button id="choose_qr_image" class="btn-secondary" type="button">选择二维码图片</button>
            <button id="stop_qr" class="btn-secondary" type="button">停止扫描</button>
          </div>
          <video id="qr_video" autoplay playsinline hidden></video>
          <input id="qr_image" class="file-hidden" type="file" accept="image/*" capture="environment">
          <label class="field" for="qr_text">
            <span class="field-label">二维码原文</span>
            <textarea id="qr_text" class="qr-textarea" rows="3" placeholder="也可以粘贴后台二维码内容"></textarea>
          </label>
          <button id="import_qr" class="btn-primary" type="button" style="width:100%">导入二维码配置</button>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 12h16M4 6h16M4 18h10"/><circle cx="19" cy="18" r="2"/></svg></span>
          <h2 class="card-title">短信上报通道</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint">HTTP 是默认可靠通道；WS 适合低延迟长连接；MQTT 适合模块化设备。WS/MQTT 失败时可自动回到 HTTP，短信仍保留在本地队列。</p>
          <label class="field" for="transport_mode">
            <span class="field-label">首选协议</span>
            <select id="transport_mode">
              <option value="http">HTTP（推荐，稳定）</option>
              <option value="ws">WebSocket（低延迟）</option>
              <option value="mqtt">MQTT（需要 Broker）</option>
            </select>
          </label>
          <label class="switch-row" for="fallback_to_http">
            <span class="switch-text">
              <span class="switch-title">WS/MQTT 失败自动回退 HTTP</span>
              <span class="switch-desc">回退期间消息保留在本地私有队列，按退避策略继续重试</span>
            </span>
            <span class="switch-control"><input id="fallback_to_http" type="checkbox" checked><span class="switch-slider"></span></span>
          </label>
          <details class="mqtt-box" id="mqtt_details">
            <summary>MQTT 连接参数（仅选择 MQTT 时填写）</summary>
            <div class="grid">
              <label class="field wide" for="mqtt_broker_url">
                <span class="field-label">Broker 地址</span>
                <input id="mqtt_broker_url" autocomplete="url" placeholder="mqtts://broker.example:8883">
              </label>
              <label class="field wide" for="mqtt_topic">
                <span class="field-label">主题（留空自动生成）</span>
                <input id="mqtt_topic" autocomplete="off" placeholder="relay/v1/devices/{device_id}/messages">
              </label>
              <label class="field" for="mqtt_username">
                <span class="field-label">用户名</span>
                <input id="mqtt_username" autocomplete="username">
              </label>
              <label class="field" for="mqtt_password">
                <span class="field-label">密码</span>
                <input id="mqtt_password" type="password" autocomplete="new-password" placeholder="已配置时留空">
              </label>
              <div class="hint wide" id="mqtt_password_hint" style="margin:0">密码状态：读取中</div>
            </div>
          </details>
        </div>
      </section>
    </section>

    <section class="console-panel" id="panel-advanced" aria-label="高级">
      <div class="section-caption">高级 · 高级诊断与扩展功能</div>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v7c0 1.7 3.6 3 8 3s8-1.3 8-3V5"/><path d="M4 12v7c0 1.7 3.6 3 8 3s8-1.3 8-3v-7"/></svg></span>
          <h2 class="card-title">高级设置（机型兼容与延迟排查）</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint">普通情况下保持自动检测。只有自动检测失败或 ROM 数据库位置特殊时，才需要手动填写数据库路径。</p>
          <div class="group-title">数据库</div>
          <label class="field" for="sms_database_path">
            <span class="field-label">手动数据库路径（留空表示自动检测）</span>
            <input id="sms_database_path" autocomplete="off" placeholder="例如 /data/user/0/com.android.providers.telephony/databases/mmssms.db">
          </label>
          <div class="button-row" style="margin:12px 0 4px">
            <button id="validate_database" class="btn-secondary" type="button">验证数据库</button>
            <button id="redetect_database" class="btn-secondary" type="button">重新自动检测</button>
          </div>
          <div class="diagnostic" id="database_diagnostic">数据库状态：等待读取</div>

          <div class="group-title">读取与唤醒</div>
          <div class="grid">
            <label class="field" for="android_user_id">
              <span class="field-label">Android 用户 ID</span>
              <input id="android_user_id" type="number" min="0" required>
              <small>主用户通常是 0；工作资料可能是其他用户空间。</small>
            </label>
            <label class="field" for="watcher_idle_seconds">
              <span class="field-label">监听空闲等待秒数</span>
              <input id="watcher_idle_seconds" type="number" min="1" max="3600" required>
              <small>监听器正常时的休眠时间；收到数据库变化会立即唤醒。</small>
            </label>
            <label class="field wide" for="poll_interval_seconds">
              <span class="field-label">补偿扫描秒数</span>
              <input id="poll_interval_seconds" type="number" min="1" max="3600" required>
              <small>监听器不可用时的主动扫描间隔。</small>
            </label>
          </div>

          <div class="group-title">网络重试</div>
          <label class="field" for="max_backoff_seconds">
            <span class="field-label">上传失败最大等待秒数</span>
            <input id="max_backoff_seconds" type="number" min="1" max="3600" required>
            <small>只影响断网或服务器失败重试，不延迟新短信第一次上传。</small>
          </label>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3 4 6v6c0 5 3.5 8 8 9 4.5-1 8-4 8-9V6z"/><path d="m9 12 2 2 4-4"/></svg></span>
          <h2 class="card-title">远程指令授权</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint">默认全部关闭。只有手动开启后，后台下发的对应指令才会在本机执行；关闭时设备仍会回传“未授权”，不会静默失败。指令未领取 10 分钟过期，已领取未回传 30 分钟过期。</p>
          <label class="switch-row" for="allow_query_battery">
            <span class="switch-text">
              <span class="switch-title">允许查询电量</span>
              <span class="switch-desc">允许平台远程下发 query_battery 查询本机电池电量</span>
            </span>
            <span class="switch-control"><input id="allow_query_battery" type="checkbox"><span class="switch-slider"></span></span>
          </label>
          <label class="switch-row" for="allow_query_recent_sms">
            <span class="switch-text">
              <span class="switch-title">允许查询最近短信</span>
              <span class="switch-desc">允许平台远程查询最近短信记录（不含未授权读取）</span>
            </span>
            <span class="switch-control"><input id="allow_query_recent_sms" type="checkbox"><span class="switch-slider"></span></span>
          </label>
          <label class="switch-row" for="allow_trigger_upload">
            <span class="switch-text">
              <span class="switch-title">允许触发立即上传</span>
              <span class="switch-desc">允许平台远程触发本地队列立即上报</span>
            </span>
            <span class="switch-control"><input id="allow_trigger_upload" type="checkbox"><span class="switch-slider"></span></span>
          </label>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v3M9 21h6"/></svg></span>
          <h2 class="card-title">语音接听与识别（录音同步）</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint">语音策略由后台「语音识别」页统一配置（启用开关、生效时段、号码前缀、接听与录音时长等）。模块在指令轮询周期拉取语音策略：当策略启用且模式非 off、且本机已开启短信转发时，会扫描 BCR（<span class="code-inline">/sdcard/BCR</span>）与主流系统通话录音目录；窗口模式仅收窗口期及刚结束宽限期内的录音，常驻/混合模式窗口外按号码前缀规则匹配近期录音，上传服务端识别文字并提取验证码。</p>
          <p class="hint" style="margin-bottom:0">Root 模块本页不直接接管电话接听，也无需额外本地开关；接听行为由后台策略配合设备端通话能力协同完成。修改平台地址或启用状态后点击保存即可联动生效。</p>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 8v4l2.5 2.5"/></svg></span>
          <h2 class="card-title">多机型 5G / RCS 与验证码保护检测</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint">Root 模块读取的是系统短信库（不是监听短信广播）。开启 5G 消息时若仍走普通 SMS 并写入短信库，Root 会正常监控；纯 RCS / 小米 MAAP / 免费网络短信只走数据网络且不进短信库时 Root 无法从库里读到。此处自动读取本机真实开关键（只读检测，不修改系统设置）。</p>
          <div class="button-row">
            <button id="probe_rcs" class="btn-secondary" type="button">立即检测本机 5G / RCS</button>
            <button id="copy_rcs_fix" class="btn-secondary" type="button" hidden>复制关闭命令</button>
          </div>
          <div class="diagnostic" id="rcs_probe_summary">正在检测本机 5G / RCS 开关…</div>
          <div id="rcs_probe_result" style="margin-top:10px;white-space:pre-wrap;line-height:1.55;font-size:13px"></div>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v12M7 10l5 5 5-5"/><path d="M4 17v3h16v-3"/></svg></span>
          <h2 class="card-title">模块在线更新</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint" id="module_update_status">保存平台地址后会自动写入 module.prop 的 updateJson（支持 KernelSU / Magisk / APatch 管理器检测更新），也可直接在这里一键检查、校验并下载刷入。</p>
          <div class="button-row">
            <button id="check_module_update" class="btn-primary" type="button">检查模块更新</button>
            <button id="install_module_update" class="btn-secondary" type="button" hidden>下载并安装更新</button>
          </div>
        </div>
      </section>
    </section>

    <section class="console-panel" id="panel-logs" aria-label="日志">
      <div class="section-caption">日志 · 运行诊断与导出</div>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 3h9l4 4v14H6z"/><path d="M15 3v4h4"/><path d="M9 12h6M9 16h6"/></svg></span>
          <h2 class="card-title">运行日志与诊断快照</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <div class="group-title">实时读取与数据库诊断</div>
          <div class="diagnostic" id="runtime_diagnostic">等待读取诊断信息</div>
          <div class="group-title">最近一次状态快照（脱敏）</div>
          <pre class="diag-pre" id="log_snapshot">尚未获取状态快照</pre>
          <div class="button-row">
            <button id="log_refresh" class="btn-secondary" type="button">立即刷新</button>
            <button id="copy_diagnostic" class="btn-secondary" type="button">复制诊断</button>
            <button id="export_diagnostic" class="btn-primary" type="button">导出日志</button>
          </div>
        </div>
      </section>

      <section class="console-card">
        <div class="card-head card-toggle" role="button" tabindex="0" aria-expanded="true">
          <span class="card-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6h16M4 12h16M4 18h10"/></svg></span>
          <h2 class="card-title">会话诊断事件流</h2>
          <svg class="chevron" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 5 7 7-7 7"/></svg>
        </div>
        <div class="card-body">
          <p class="hint">为保护隐私，模块不会把短信正文、手机号或密钥写入日志（worker 标准输出默认丢弃），运行状态原子保存在 <span class="code-inline">/data/adb/sms-relay/run/status.json</span>。这里展示本次控制台会话采集到的状态变化与操作结果（不记录令牌与密钥）。「清空日志」只清空下方会话事件列表，不会删除短信队列或配置。</p>
          <p class="hint" id="event_log_empty">暂无会话事件，状态变化与操作结果会实时显示在这里。</p>
          <div id="event_log" class="event-log" aria-live="polite"></div>
          <div class="button-row" style="margin-top:12px">
            <button id="clear_event_log" class="btn-danger" type="button">清空日志</button>
          </div>
        </div>
      </section>
    </section>

    <div class="actions" id="save_bar">
      <div class="actions-inner">
        <span class="dirty-hint" id="dirty_hint">配置已同步</span>
        <div class="actions-btns">
          <button id="discard_changes" class="btn-secondary" type="button">还原</button>
          <button id="save" class="btn-primary" type="submit">保存并热生效</button>
        </div>
      </div>
    </div>
  </form>
</main>

<nav id="bottom_nav" class="bottom-nav" aria-label="底部导航">
  <button class="bottom-tab active" type="button" data-tab="quick" data-nav="home" aria-label="首页" aria-selected="true">
    <span class="bottom-tab-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 10.5 12 3l9 7.5"/><path d="M5 9.5V21h14V9.5"/><path d="M9.5 21v-6h5v6"/></svg></span>
    <span class="tab-label">首页</span>
  </button>
  <button class="bottom-tab" type="button" data-tab="transport" data-nav="config" aria-label="配置" aria-selected="false">
    <span class="bottom-tab-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 7h16M4 17h16"/><circle cx="9" cy="7" r="2.5" fill="#FFFFFF"/><circle cx="15" cy="17" r="2.5" fill="#FFFFFF"/></svg></span>
    <span class="tab-label">配置</span>
  </button>
  <button class="bottom-tab" type="button" data-tab="advanced" data-nav="advanced" aria-label="高级" aria-selected="false">
    <span class="bottom-tab-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 4v2.2M12 17.8V20M4 12h2.2M17.8 12H20M6.3 6.3l1.6 1.6M16.1 16.1l1.6 1.6M6.3 17.7l1.6-1.6M16.1 7.9l1.6-1.6"/><circle cx="12" cy="12" r="3.4"/></svg></span>
    <span class="tab-label">高级</span>
  </button>
  <button class="bottom-tab" type="button" data-tab="logs" data-nav="logs" aria-label="日志" aria-selected="false">
    <span class="bottom-tab-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 3h9l4 4v14H6z"/><path d="M15 3v4h4"/><path d="M9 12h6M9 16h4"/></svg></span>
    <span class="tab-label">日志</span>
  </button>
</nav>

<script>
const statusNode=document.getElementById('status');
const serviceStatusNode=document.getElementById('service_status');
const pendingCountNode=document.getElementById('pending_count');
const headers={'X-SMS-Relay-Token':''};

const TAB_HASHES={quick:'home',transport:'config',advanced:'advanced',logs:'logs'};
const TAB_ALIASES={quick:'quick',home:'quick',transport:'transport',config:'transport',advanced:'advanced',logs:'logs'};
let activeTab='quick';
let token='';
let configReady=false;
let lastSavedJSON='';
let lastStatusSnapshot=null;
let lastStatusSignature='';
let lastStatusFailed=false;
let lastStatusLabel='正在读取';
let lastDbDiagnostic='数据库状态：等待读取';
let saving=false;

const safeSession={
  get(k){try{return sessionStorage.getItem(k)||''}catch(e){return''}},
  set(k,v){try{sessionStorage.setItem(k,v)}catch(e){}}
};
const safeLocal={
  get(k){try{return localStorage.getItem(k)||''}catch(e){return''}},
  set(k,v){try{localStorage.setItem(k,v)}catch(e){}}
};

function resolveTabName(value){
  const key=String(value||'').replace(/^#/,'').trim().toLowerCase();
  return Object.prototype.hasOwnProperty.call(TAB_ALIASES,key)?TAB_ALIASES[key]:'';
}

function activateTab(name,options){
  const opts=options||{};
  const resolved=resolveTabName(name)||'quick';
  activeTab=resolved;
  document.querySelectorAll('.bottom-tab').forEach(function(btn){
    const on=btn.dataset.tab===resolved;
    btn.classList.toggle('active',on);
    btn.setAttribute('aria-selected',on?'true':'false');
  });
  document.querySelectorAll('.console-panel').forEach(function(panel){
    panel.classList.toggle('active',panel.id==='panel-'+resolved);
  });
  document.body.classList.toggle('tab-logs',resolved==='logs');
  const saveBar=document.getElementById('save_bar');
  if(saveBar)saveBar.hidden=(resolved==='logs');
  safeLocal.set('sms-relay-web-tab',resolved);
  if(opts.updateUrl!==false){
    const nextUrl=location.pathname+location.search+'#'+TAB_HASHES[resolved];
    try{
      if(opts.pushHistory)history.pushState(null,'',nextUrl);
      else history.replaceState(null,'',nextUrl);
    }catch(e){}
  }
  if(resolved!=='transport')stopQR();
  if(opts.scrollTop)window.scrollTo(0,0);
}

function switchTab(name){
  activateTab(name,{updateUrl:true,pushHistory:true,scrollTop:true});
}

document.querySelectorAll('.bottom-tab').forEach(function(btn){
  btn.addEventListener('click',function(){switchTab(btn.dataset.tab)});
});
window.addEventListener('hashchange',function(){
  const t=resolveTabName(location.hash);
  if(t&&t!==activeTab)activateTab(t,{updateUrl:false,scrollTop:false});
});
window.addEventListener('popstate',function(){
  const t=resolveTabName(location.hash);
  if(t&&t!==activeTab)activateTab(t,{updateUrl:false,scrollTop:false});
});

document.querySelectorAll('.card-head.card-toggle').forEach(function(head){
  const toggleCard=function(){
    const card=head.closest('.console-card');
    if(!card)return;
    const collapsed=card.classList.toggle('is-collapsed');
    head.setAttribute('aria-expanded',collapsed?'false':'true');
  };
  head.addEventListener('click',toggleCard);
  head.addEventListener('keydown',function(e){
    if(e.key==='Enter'||e.key===' '){e.preventDefault();toggleCard()}
  });
});

function stopQR(){
  if(qrScanTimer){clearTimeout(qrScanTimer);qrScanTimer=0}
  if(qrStream){qrStream.getTracks().forEach(function(track){track.stop()});qrStream=null}
  const video=document.getElementById('qr_video');
  if(video){video.pause();video.srcObject=null;video.hidden=true}
}

const setStatus=function(text){statusNode.textContent=text};

function showManualAuth(show){const box=document.getElementById('manual_auth_box');if(box)box.hidden=!show}

const errorLabels={
  credential_confirmation_required:'请输入 HMAC 密钥并勾选“确认设置或替换 HMAC 密钥”',
  credential_invalid:'HMAC 密钥格式错误：请粘贴后台为这台设备生成的完整密钥',
  enrollment_invalid:'二维码无效、已过期或不是 Root 模块配置二维码，请重新生成',
  enrollment_exchange_failed:'二维码兑换失败：请确认手机能访问平台地址，并重新生成二维码',
  config_invalid:'配置参数无效：请检查平台地址、设备 UUID 和时间参数',
  database_not_found:'数据库不存在：请留空让模块自动检测，或填写正确的 mmssms.db 路径',
  database_permission_denied:'数据库无权限读取：请确认模块已获得 Root 权限',
  sms_columns_missing:'数据库缺少短信字段：当前路径不是系统短信数据库',
  database_open_failed:'数据库无法打开：请更换路径或先停止占用数据库的进程',
  database_path_invalid:'数据库路径不合法：只支持 TelephonyProvider 下的 mmssms.db',
  database_request_failed:'数据库请求失败：请检查控制台连接与 Root 权限',
  config_missing:'请先保存平台地址后再检查模块更新',
  config_unavailable:'配置文件暂不可读：请检查 /data/adb/sms-relay/config.json 权限',
  config_write_failed:'配置文件写入失败：请检查 /data/adb/sms-relay 权限和剩余空间',
  reload_signal_failed:'配置已写入，但服务热重载信号失败，请重启模块',
  state_update_failed:'配置已写入，但服务状态更新失败，请重启模块',
  service_start_failed:'配置已写入，但短信服务启动失败，请重启模块',
  authentication_required:'会话令牌无效或控制台已重启，请从 web.url 重新打开或粘贴新令牌',
  http_401:'会话令牌无效或控制台已重启，请从 web.url 重新打开或粘贴新令牌'
};

function explainError(error){
  const code=error instanceof Error?error.message:String(error||'request_failed');
  return '保存失败：'+(errorLabels[code]||('请求失败：'+code));
}

function explainCode(code){
  return errorLabels[code]||code||'未知错误';
}

async function api(path,options){
  const opts=options||{};
  const response=await fetch(path,{...opts,headers:{...headers,...(opts.headers||{})}});
  if(!response.ok){
    if(response.status===401)showManualAuth(true);
    let code='http_'+response.status;
    try{const value=await response.json();code=value.error||value.error_code||code}catch(e){}
    throw new Error(code);
  }
  return response.status===204?null:await response.json();
}

function formatTime(value){
  if(!value)return'--';
  const d=new Date(value);
  if(isNaN(d.getTime()))return String(value);
  return d.toLocaleString('zh-CN',{hour12:false});
}

function nowClock(){
  const d=new Date();
  const p=function(n){return String(n).padStart(2,'0')};
  return p(d.getHours())+':'+p(d.getMinutes())+':'+p(d.getSeconds());
}

function appendLog(tag,message){
  const list=document.getElementById('event_log');
  const empty=document.getElementById('event_log_empty');
  if(!list)return;
  const item=document.createElement('div');
  item.className='log-item';
  const timeSpan=document.createElement('span');
  timeSpan.className='log-time';
  timeSpan.textContent=nowClock();
  const tagSpan=document.createElement('span');
  tagSpan.className='log-tag';
  tagSpan.textContent=String(tag||'事件');
  const msgSpan=document.createElement('span');
  msgSpan.className='log-msg';
  msgSpan.textContent=String(message||'');
  item.appendChild(timeSpan);
  item.appendChild(tagSpan);
  item.appendChild(msgSpan);
  list.insertBefore(item,list.firstChild);
  while(list.children.length>200)list.removeChild(list.lastChild);
  if(empty)empty.hidden=list.children.length>0;
}

function buildPayload(){
  return {
    enabled:document.getElementById('enabled').checked,
    base_url:document.getElementById('base_url').value.trim(),
    allow_insecure_local_http:document.getElementById('allow_insecure_local_http').checked,
    transport_mode:document.getElementById('transport_mode').value,
    fallback_to_http:document.getElementById('fallback_to_http').checked,
    mqtt_broker_url:document.getElementById('mqtt_broker_url').value.trim(),
    mqtt_topic:document.getElementById('mqtt_topic').value.trim(),
    mqtt_username:document.getElementById('mqtt_username').value.trim(),
    mqtt_password:document.getElementById('mqtt_password').value,
    device_id:document.getElementById('device_id').value.trim(),
    android_user_id:Number(document.getElementById('android_user_id').value),
    poll_interval_seconds:Number(document.getElementById('poll_interval_seconds').value),
    watcher_idle_seconds:Number(document.getElementById('watcher_idle_seconds').value),
    max_backoff_seconds:Number(document.getElementById('max_backoff_seconds').value),
    sms_database_path:document.getElementById('sms_database_path').value.trim(),
    allow_query_battery:document.getElementById('allow_query_battery').checked,
    allow_query_recent_sms:document.getElementById('allow_query_recent_sms').checked,
    allow_trigger_upload:document.getElementById('allow_trigger_upload').checked,
    replace_hmac_secret:document.getElementById('replace_hmac_secret').checked,
    hmac_secret:document.getElementById('hmac_secret').value.trim()
  };
}

function captureSnapshot(){
  lastSavedJSON=JSON.stringify(buildPayload());
  updateDirtyUI();
}

function updateDirtyUI(){
  const dirty=lastSavedJSON!==''&&JSON.stringify(buildPayload())!==lastSavedJSON;
  const hint=document.getElementById('dirty_hint');
  if(hint){
    hint.textContent=dirty?'有未保存的更改':'配置已同步';
    hint.classList.toggle('is-dirty',dirty);
  }
  const saveBtn=document.getElementById('save');
  if(saveBtn)saveBtn.textContent=dirty?'保存并热生效 *':'保存并热生效';
}

function focusInvalidField(id,message){
  const el=document.getElementById(id);
  if(el){
    const card=el.closest('.console-card');
    if(card){
      card.classList.remove('is-collapsed');
      const head=card.querySelector('.card-head');
      if(head)head.setAttribute('aria-expanded','true');
    }
    const panel=el.closest('.console-panel');
    if(panel)activateTab(panel.id.replace('panel-',''),{updateUrl:true,pushHistory:false,scrollTop:false});
    el.focus();
  }
  setStatus(message);
  appendLog('校验',message);
}

function validatePayload(payload){
  if(!payload.base_url){focusInvalidField('base_url','请填写接收平台地址，或使用扫码导入');return false}
  if(!payload.device_id){focusInvalidField('device_id','请填写设备 ID（UUID），或使用扫码导入');return false}
  const numberRules=[
    ['android_user_id',0,999999,'Android 用户 ID 必须是大于等于 0 的整数'],
    ['poll_interval_seconds',1,3600,'补偿扫描秒数需在 1 到 3600 之间'],
    ['watcher_idle_seconds',1,3600,'监听空闲等待秒数需在 1 到 3600 之间'],
    ['max_backoff_seconds',1,3600,'上传失败最大等待秒数需在 1 到 3600 之间']
  ];
  for(const rule of numberRules){
    const raw=document.getElementById(rule[0]).value.trim();
    const num=Number(raw);
    if(raw===''||!Number.isInteger(num)||num<rule[1]||num>rule[2]){
      focusInvalidField(rule[0],rule[3]);
      return false;
    }
  }
  if(payload.replace_hmac_secret&&!payload.hmac_secret){
    focusInvalidField('hmac_secret','已勾选替换 HMAC 密钥，请输入新密钥或取消勾选');
    return false;
  }
  return true;
}

function applyConfigView(saved){
  document.getElementById('base_url').value=saved.base_url||'';
  document.getElementById('device_id').value=saved.device_id||'';
  for(const key of ['android_user_id','poll_interval_seconds','watcher_idle_seconds','max_backoff_seconds','sms_database_path','mqtt_broker_url','mqtt_topic','mqtt_username']){
    document.getElementById(key).value=saved[key]??'';
  }
  document.getElementById('mqtt_password').value='';
  document.getElementById('transport_mode').value=saved.transport_mode||'http';
  document.getElementById('fallback_to_http').checked=saved.fallback_to_http!==false;
  for(const key of ['enabled','allow_insecure_local_http','allow_query_battery','allow_query_recent_sms','allow_trigger_upload']){
    document.getElementById(key).checked=Boolean(saved[key]);
  }
  document.getElementById('hmac_secret').value='';
  document.getElementById('replace_hmac_secret').checked=false;
  document.getElementById('hmac_hint').textContent=saved.has_hmac_secret?'HMAC 密钥状态：已配置（安全起见不显示明文），留空保持不变。':'HMAC 密钥状态：尚未配置，首次启用前请粘贴后台生成的密钥并勾选确认，或直接扫码导入。';
  document.getElementById('mqtt_password_hint').textContent=saved.has_mqtt_password?'MQTT 密码状态：已配置，留空保持不变':'MQTT 密码状态：未设置密码';
  document.getElementById('mqtt_details').open=(saved.transport_mode==='mqtt');
}

async function load(){
  try{
    const value=await api('/api/config');
    showManualAuth(false);
    applyConfigView(value);
    configReady=true;
    captureSnapshot();
    setStatus('已连接');
    appendLog('连接','已从本机加载配置');
    return true;
  }catch(error){
    configReady=false;
    showManualAuth(true);
    setStatus('需要会话令牌（见 /data/adb/sms-relay/run/web.url）');
    appendLog('连接失败',explainCode(error&&error.message?error.message:'config_unavailable'));
    return false;
  }
}

function showDatabase(value){
  const node=document.getElementById('database_diagnostic');
  const text=value.valid
    ?'数据库已验证：'+value.path+' · 来源 '+value.source+' · 最大ID '+value.max_id+' · 行数 '+(value.rows!==undefined?value.rows:'-')+' · 字段 '+(value.columns||[]).join(', ')
    :'数据库未通过：'+(value.error_code||'未知错误')+'（'+explainCode(value.error_code)+'）';
  lastDbDiagnostic=text;
  node.textContent=text;
  node.style.borderColor=value.valid?'#BBF7D0':'#FECACA';
  appendLog('数据库',value.valid?'数据库验证通过：最大 ID '+value.max_id:'数据库检查未通过：'+(value.error_code||'未知错误'));
}

function statusDotClass(state){
  if(state==='upload_failed'||state==='reader_failed'||state==='config_invalid')return'status-dot err';
  if(state==='disabled'||state==='not_configured'||state==='worker_stopped')return'status-dot warn';
  if(state==='uploaded'||state==='config_updated')return'status-dot ok';
  return'status-dot info';
}

async function loadStatus(){
  try{
    const value=await api('/api/status');
    let label='服务运行中';
    if(value.state==='upload_failed'&&value.detail==='401')label='鉴权失败（401），请更新 HMAC 密钥';
    else if(value.state==='upload_failed')label='上传失败'+(value.detail?'（'+value.detail+'）':'');
    else if(value.state==='uploaded')label='最近上传成功'+(value.detail?'（'+value.detail+'）':'');
    else if(value.state==='quarantined')label='消息已隔离'+(value.detail?'（'+value.detail+'）':'');
    else if(value.state==='reader_failed')label='短信读取失败';
    else if(value.state==='not_configured')label='等待首次配置';
    else if(value.state==='config_invalid')label='配置无效';
    else if(value.state==='config_updated')label='配置已热生效';
    else if(value.state==='disabled')label='转发已停用';
    else if(value.state==='worker_stopped')label='服务未运行';
    else if(value.state==='unknown')label='暂无运行状态';
    serviceStatusNode.textContent=label;
    pendingCountNode.textContent=String(value.pending_count);
    document.getElementById('runtime_diagnostic').textContent='读取模式：'+(value.reader_mode||'等待扫描')+' · 数据库：'+(value.database_path||'自动检测中')+' · 来源：'+(value.database_source||'自动')+' · 游标：'+(value.database_cursor||0)+(value.database_error?' · 错误：'+value.database_error:'');
    document.getElementById('status_detail').textContent=value.detail?('详情代码：'+value.detail):'队列 '+value.pending_count+' 条 · 状态正常同步';
    document.getElementById('status_updated_at').textContent=value.updated_at?('更新于 '+formatTime(value.updated_at)):'实时本机状态';
    document.getElementById('header_summary').textContent=label+' · 队列 '+value.pending_count+' 条';
    document.getElementById('status_dot').className=statusDotClass(value.state);
    document.getElementById('kv_reader_mode').textContent=value.reader_mode||'等待扫描';
    document.getElementById('kv_db_source').textContent=value.database_source||'自动检测';
    document.getElementById('kv_db_cursor').textContent=String(value.database_cursor||0);
    document.getElementById('kv_db_max_id').textContent=value.database_max_id?String(value.database_max_id):'--';
    document.getElementById('kv_updated_at').textContent=formatTime(value.updated_at);
    const snapshot={
      state:value.state||'',
      detail:value.detail||'',
      pending_count:value.pending_count||0,
      updated_at:value.updated_at||'',
      reader_mode:value.reader_mode||'',
      database_source:value.database_source||'',
      database_cursor:value.database_cursor||0,
      database_max_id:value.database_max_id||0,
      database_error:value.database_error||'',
      database_columns:value.database_columns||[]
    };
    lastStatusSnapshot=snapshot;
    document.getElementById('log_snapshot').textContent=JSON.stringify(snapshot,null,2);
    lastStatusLabel=label;
    const sig=[value.state||'',value.detail||'',String(value.pending_count||0),String(value.database_cursor||0),value.database_error||''].join('|');
    if(sig!==lastStatusSignature){
      const first=lastStatusSignature==='';
      lastStatusSignature=sig;
      appendLog(first?'初始状态':'状态变化',label+' · 待处理队列 '+value.pending_count+' 条'+(value.detail?' · 代码 '+value.detail:''));
    }
    lastStatusFailed=false;
  }catch(error){
    serviceStatusNode.textContent='状态读取失败';
    pendingCountNode.textContent='--';
    document.getElementById('header_summary').textContent='状态读取失败 · 请检查会话令牌';
    document.getElementById('status_dot').className='status-dot err';
    if(!lastStatusFailed){
      lastStatusFailed=true;
      appendLog('状态异常','状态读取失败：'+explainCode(error&&error.message?error.message:'request_failed'));
    }
  }
}

async function databaseRequest(path,body){
  try{
    const response=await fetch(path,{method:'POST',headers:{...headers,'Content-Type':'application/json'},body:JSON.stringify(body)});
    if(response.status===401)showManualAuth(true);
    let result={valid:false,error_code:'database_request_failed'};
    try{result=await response.json()}catch(e){}
    showDatabase(result);
    return result;
  }catch(e){
    showDatabase({valid:false,error_code:'database_request_failed'});
    return null;
  }
}

let qrStream=null;
let qrDetector=null;
let qrScanTimer=0;

async function importQRText(text){
  const value=String(text||'').trim();
  if(!value){setStatus('请粘贴或扫描后台二维码内容');return}
  stopQR();
  setStatus('正在验证二维码并获取设备配置');
  try{
    const saved=await api('/api/enrollment',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({qr_text:value})});
    document.getElementById('base_url').value=saved.base_url||'';
    document.getElementById('device_id').value=saved.device_id||'';
    document.getElementById('allow_insecure_local_http').checked=Boolean(saved.allow_insecure_local_http);
    document.getElementById('enabled').checked=Boolean(saved.enabled);
    document.getElementById('hmac_secret').value='';
    document.getElementById('replace_hmac_secret').checked=false;
    document.getElementById('qr_text').value='';
    await load();
    setStatus('扫码配置成功，已热生效');
    appendLog('扫码导入','设备凭据已写入并热生效');
    loadStatus();
  }catch(error){
    setStatus('扫码配置失败：'+(errorLabels[error.message]||error.message||'请求失败'));
    appendLog('扫码失败',errorLabels[error.message]||error.message||'请求失败');
  }
}

async function detectQRFrame(){
  if(!qrDetector||!qrStream)return;
  const video=document.getElementById('qr_video');
  try{
    if(video.readyState>=2){
      const results=await qrDetector.detect(video);
      if(results.length&&results[0].rawValue){await importQRText(results[0].rawValue);return}
    }
  }catch(e){}
  qrScanTimer=setTimeout(detectQRFrame,250);
}

async function scanQR(){
  if(!('BarcodeDetector' in window)){setStatus('当前浏览器不支持相机扫码，请粘贴内容或选择二维码图片');return}
  try{
    qrDetector=new BarcodeDetector({formats:['qr_code']});
    if(!navigator.mediaDevices||!navigator.mediaDevices.getUserMedia){setStatus('当前浏览器不支持相机调用，请改用二维码图片或粘贴内容');return}
    qrStream=await navigator.mediaDevices.getUserMedia({video:{facingMode:{ideal:'environment'}},audio:false});
    const video=document.getElementById('qr_video');
    video.srcObject=qrStream;
    video.hidden=false;
    await video.play();
    setStatus('请将后台二维码放入取景框');
    detectQRFrame();
  }catch(e){
    stopQR();
    setStatus('无法打开相机，请检查权限或改用二维码图片/粘贴内容');
  }
}

async function readQRImage(file){
  if(!file)return;
  if(!qrDetector){
    if(!('BarcodeDetector' in window)){setStatus('当前浏览器不支持图片扫码，请粘贴二维码内容');return}
    try{qrDetector=new BarcodeDetector({formats:['qr_code']})}catch(e){setStatus('当前浏览器不支持二维码识别，请粘贴二维码内容');return}
  }
  try{
    const bitmap=await createImageBitmap(file);
    const results=await qrDetector.detect(bitmap);
    bitmap.close();
    if(results.length&&results[0].rawValue){await importQRText(results[0].rawValue)}
    else setStatus('图片中没有识别到二维码');
  }catch(e){setStatus('二维码图片读取失败，请改用相机或粘贴内容')}
}

document.getElementById('scan_qr').addEventListener('click',scanQR);
document.getElementById('stop_qr').addEventListener('click',function(){stopQR();setStatus('已停止扫码')});
document.getElementById('choose_qr_image').addEventListener('click',function(){document.getElementById('qr_image').click()});
document.getElementById('qr_image').addEventListener('change',function(event){readQRImage(event.target.files[0]);event.target.value=''});
document.getElementById('import_qr').addEventListener('click',function(){importQRText(document.getElementById('qr_text').value)});
window.addEventListener('beforeunload',stopQR);

document.getElementById('apply_manual_token').addEventListener('click',async function(){
  const v=document.getElementById('manual_token_input').value.trim();
  if(!v){setStatus('请粘贴 web.token 内容');return}
  token=v;
  headers['X-SMS-Relay-Token']=token;
  safeSession.set('sms-relay-web-token',token);
  document.getElementById('manual_token_input').value='';
  await load();
  loadStatus();
});

async function performSave(options){
  const opts=options||{};
  if(saving)return false;
  const payload=buildPayload();
  if(!validatePayload(payload))return false;
  saving=true;
  const saveBtn=document.getElementById('save');
  saveBtn.disabled=true;
  setStatus('正在保存');
  try{
    const saved=await api('/api/config',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
    document.getElementById('base_url').value=saved.base_url;
    document.getElementById('transport_mode').value=saved.transport_mode||'http';
    document.getElementById('fallback_to_http').checked=saved.fallback_to_http!==false;
    document.getElementById('mqtt_broker_url').value=saved.mqtt_broker_url||'';
    document.getElementById('mqtt_topic').value=saved.mqtt_topic||'';
    document.getElementById('mqtt_username').value=saved.mqtt_username||'';
    document.getElementById('sms_database_path').value=saved.sms_database_path||'';
    for(const key of ['allow_query_battery','allow_query_recent_sms','allow_trigger_upload']){
      document.getElementById(key).checked=Boolean(saved[key]);
    }
    applyConfigView(saved);
    configReady=true;
    captureSnapshot();
    setStatus(opts.auto?'开关已自动保存并热生效':'配置已热生效');
    appendLog('配置',opts.auto?'开关自动保存成功并热生效':'配置已保存并热生效');
    loadStatus();
    return true;
  }catch(error){
    const message=explainError(error);
    setStatus(message);
    appendLog('保存失败',message);
    if(error&&((error.message==='credential_confirmation_required')||(error.message==='credential_invalid'))){
      activateTab('transport',{updateUrl:true,pushHistory:false,scrollTop:false});
    }
    return false;
  }finally{
    saving=false;
    saveBtn.disabled=false;
  }
}

document.getElementById('config').addEventListener('submit',async function(event){
  event.preventDefault();
  await performSave({auto:false});
});

document.getElementById('config').addEventListener('input',updateDirtyUI);
document.getElementById('config').addEventListener('change',updateDirtyUI);

const AUTO_SAVE_SWITCHES=['enabled','allow_query_battery','allow_query_recent_sms','allow_trigger_upload'];
AUTO_SAVE_SWITCHES.forEach(function(id){
  document.getElementById(id).addEventListener('change',async function(){
    updateDirtyUI();
    if(!configReady||saving||!lastSavedJSON)return;
    let prev;
    try{prev=JSON.parse(lastSavedJSON)}catch(e){return}
    const cur=buildPayload();
    for(const key of Object.keys(prev)){
      if(key===id)continue;
      if(prev[key]!==cur[key]){
        setStatus('已修改开关；因存在其他未保存修改，请点击「保存并热生效」');
        return;
      }
    }
    if(!cur.base_url||!cur.device_id)return;
    await performSave({auto:true});
  });
});

document.getElementById('transport_mode').addEventListener('change',function(){
  document.getElementById('mqtt_details').open=(document.getElementById('transport_mode').value==='mqtt');
});

document.getElementById('discard_changes').addEventListener('click',async function(){
  const ok=await load();
  if(ok){
    setStatus('已还原为已保存配置');
    appendLog('配置','已放弃未保存修改并重新加载配置');
  }
});

document.getElementById('validate_database').addEventListener('click',async function(){
  await databaseRequest('/api/database/validate',{path:document.getElementById('sms_database_path').value.trim(),android_user_id:Number(document.getElementById('android_user_id').value)});
});

document.getElementById('redetect_database').addEventListener('click',async function(){
  const result=await databaseRequest('/api/database/redetect',{android_user_id:Number(document.getElementById('android_user_id').value)});
  if(result&&result.valid){
    document.getElementById('sms_database_path').value='';
    await load();
    setStatus('已重新自动检测数据库并更新配置');
  }
});

async function checkModuleUpdate(){
  const node=document.getElementById('module_update_status');
  const installBtn=document.getElementById('install_module_update');
  node.textContent='正在向平台检查最新 Root 模块版本…';
  try{
    const res=await api('/api/module-update/check');
    if(res.update_available&&res.release){
      node.textContent='发现新版本 '+res.release.version_name+'（当前 '+res.current_version+'）：'+(res.release.notes||'可更新');
      installBtn.hidden=false;
    }else{
      node.textContent='当前已是最新版本（'+res.current_version+'）';
      installBtn.hidden=true;
    }
    appendLog('在线更新',node.textContent);
  }catch(e){
    node.textContent='检查更新失败：'+explainCode(e.message||'config_missing');
    appendLog('在线更新',node.textContent);
  }
}

async function installModuleUpdate(){
  const node=document.getElementById('module_update_status');
  const installBtn=document.getElementById('install_module_update');
  installBtn.disabled=true;
  node.textContent='正在下载、校验 SHA-256 并尝试调用管理器刷入…';
  try{
    const res=await api('/api/module-update/install',{method:'POST'});
    node.textContent=res.message||'模块更新已处理';
    if(res.installed)installBtn.hidden=true;
    appendLog('在线更新',node.textContent);
  }catch(e){
    node.textContent='下载或刷入失败：'+(e.message||'请稍后重试');
    appendLog('在线更新失败',node.textContent);
  }finally{
    installBtn.disabled=false;
  }
}
document.getElementById('check_module_update').addEventListener('click',checkModuleUpdate);
document.getElementById('install_module_update').addEventListener('click',installModuleUpdate);

let lastRCSFixCommands=[];
let lastRCSProbeSummary='';
async function loadRCSProbe(){
  const summaryNode=document.getElementById('rcs_probe_summary');
  const resultNode=document.getElementById('rcs_probe_result');
  const fixBtn=document.getElementById('copy_rcs_fix');
  const probeBtn=document.getElementById('probe_rcs');
  probeBtn.disabled=true;
  summaryNode.textContent='正在读取本机 System / Secure / Global 开关键…';
  resultNode.textContent='';
  try{
    const res=await api('/api/rcs-probe');
    const device=[res.brand,res.manufacturer,res.model].filter(Boolean).join(' / ')||'本机';
    summaryNode.textContent='识别：'+res.rom_family+' · Android '+(res.android_release||'?')+'（SDK '+(res.sdk||0)+'） · '+device+' · 默认短信 App：'+(res.default_sms_package||'未识别');
    const lines=[];
    lines.push('监控方式：'+(res.monitor_mode||'系统短信库'));
    lines.push('风险提示：'+(res.warnings&&res.warnings.length?('发现 '+res.warnings.length+' 项开启风险'):'未检测到开启中的 RCS/MAAP/验证码保护开关'));
    for(const w of (res.warnings||[])){lines.push('  ⚠ '+w);}
    lines.push('');
    lines.push('本机实际存在的相关开关（未出现的键表示该机未暴露）：');
    const obs=res.observations||[];
    if(!obs.length){lines.push('  （未读取到已知开关键）');}
    for(const item of obs){
      const state=item.enabled?'【开启】':'【已关闭】';
      lines.push('  '+state+' '+item.label+'  ('+item.namespace+'.'+item.key+'='+item.value+')');
    }
    lines.push('');
    lines.push('边界说明：'+(res.coverage_note||''));
    resultNode.textContent=lines.join('\n');
    lastRCSFixCommands=res.suggested_fixes||[];
    lastRCSProbeSummary='Root 5G/RCS 检测：发现 '+(res.enabled_risks||[]).length+' 个开启项'+(res.warnings&&res.warnings.length?'（'+res.warnings.join('；')+'）':'')+' · '+res.rom_family+' SDK '+(res.sdk||0);
    fixBtn.hidden=!lastRCSFixCommands.length;
  }catch(e){
    summaryNode.textContent='5G / RCS 检测失败：'+(e.message||'请稍后重试（或先输入会话令牌）');
    lastRCSFixCommands=[];
    lastRCSProbeSummary='';
    fixBtn.hidden=true;
  }finally{
    probeBtn.disabled=false;
  }
}
document.getElementById('probe_rcs').addEventListener('click',loadRCSProbe);
document.getElementById('copy_rcs_fix').addEventListener('click',function(){
  if(!lastRCSFixCommands.length)return;
  copyText(lastRCSFixCommands.join('\n'),'Root 关闭命令（请在 root shell 执行）');
});

document.getElementById('go_config').addEventListener('click',function(){switchTab('transport')});
document.getElementById('go_advanced').addEventListener('click',function(){switchTab('advanced')});

async function refreshStatusOnly(){
  const btn=document.getElementById('refresh_now');
  btn.classList.add('is-spinning');
  try{
    await loadStatus();
    setStatus('状态已刷新');
  }finally{
    btn.classList.remove('is-spinning');
  }
}
document.getElementById('refresh_now').addEventListener('click',refreshStatusOnly);
document.getElementById('quick_refresh').addEventListener('click',refreshStatusOnly);
document.getElementById('log_refresh').addEventListener('click',refreshStatusOnly);

function buildDiagnosticText(){
  const lines=[
    'SMS Relay Root 转发 · 运行诊断报告',
    '生成时间：'+new Date().toLocaleString('zh-CN',{hour12:false}),
    '控制台状态：'+statusNode.textContent,
    '服务状态：'+serviceStatusNode.textContent,
    '待处理队列：'+pendingCountNode.textContent,
    document.getElementById('runtime_diagnostic').textContent,
    lastDbDiagnostic,
    lastRCSProbeSummary,
    '',
    '状态快照：',
    document.getElementById('log_snapshot').textContent,
    '',
    '会话事件（最近在前，不含短信正文/密钥）：'
  ];
  const items=document.getElementById('event_log').querySelectorAll('.log-item');
  items.forEach(function(item){lines.push(item.textContent)});
  return lines.join('\n');
}

async function copyText(text,label){
  try{
    if(navigator.clipboard&&window.isSecureContext){
      await navigator.clipboard.writeText(text);
    }else{
      const area=document.createElement('textarea');
      area.value=text;
      area.style.position='fixed';
      area.style.opacity='0';
      document.body.appendChild(area);
      area.focus();
      area.select();
      const ok=document.execCommand('copy');
      document.body.removeChild(area);
      if(!ok)throw new Error('copy_failed');
    }
    setStatus('已复制'+label);
    appendLog('剪贴板','已复制'+label);
  }catch(e){
    setStatus('复制失败，请长按文本手动复制');
  }
}

document.querySelectorAll('[data-copy]').forEach(function(btn){
  btn.addEventListener('click',function(){copyText(btn.dataset.copy,btn.dataset.copyLabel||'路径')});
});
document.getElementById('copy_diagnostic').addEventListener('click',function(){copyText(buildDiagnosticText(),'诊断信息')});

document.getElementById('export_diagnostic').addEventListener('click',function(){
  try{
    const blob=new Blob([buildDiagnosticText()],{type:'text/plain;charset=utf-8'});
    const url=URL.createObjectURL(blob);
    const link=document.createElement('a');
    link.href=url;
    link.download='sms-relay-root-diag-'+Date.now()+'.txt';
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    setTimeout(function(){URL.revokeObjectURL(url)},1000);
    setStatus('诊断日志已导出');
    appendLog('导出','诊断日志已导出为文本文件');
  }catch(e){
    setStatus('当前浏览器不支持直接导出，请点击「复制诊断」');
  }
});

document.getElementById('clear_event_log').addEventListener('click',function(){
  const list=document.getElementById('event_log');
  list.textContent='';
  document.getElementById('event_log_empty').hidden=false;
  setStatus('已清空会话日志（不影响短信队列）');
  appendLog('日志','会话事件日志已清空（短信队列与配置未受影响）');
});

const initialHashRaw=location.hash.slice(1);
const initialHashTab=resolveTabName(initialHashRaw);
token=safeSession.get('sms-relay-web-token')||'';
if(initialHashRaw&&!initialHashTab){
  token=initialHashRaw;
  safeSession.set('sms-relay-web-token',token);
}
headers['X-SMS-Relay-Token']=token;

const firstTab=initialHashTab||resolveTabName(safeLocal.get('sms-relay-web-tab'))||'quick';
activateTab(firstTab,{updateUrl:true,pushHistory:false,scrollTop:false});
appendLog('系统','控制台已启动，当前分区：'+TAB_HASHES[activeTab]);
setInterval(loadStatus,3000);
loadStatus();
setInterval(()=>api('/api/heartbeat',{method:'POST'}).catch(()=>setStatus('控制台已断开')),30000);
load();
loadRCSProbe();
</script>
</body>
</html>
`
