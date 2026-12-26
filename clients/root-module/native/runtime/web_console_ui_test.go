package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWebConsoleUIGKDThemeAndSafeArea(t *testing.T) {
	lower := strings.ToLower(webConsoleHTML)
	for _, fragment := range []string{
		`name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"`,
		`viewport-fit=cover`,
		`#f7f8fc`,
		`name="theme-color" content="#f7f8fc"`,
		`env(safe-area-inset-top)`,
		`env(safe-area-inset-bottom)`,
		`background:#ffffff`,
		`border-radius:16px`,
		`#eef0f5`,
		`#2563eb`,
	} {
		if !strings.Contains(lower, strings.ToLower(fragment)) {
			t.Fatalf("GKD UI missing fragment %q", fragment)
		}
	}
	if strings.Contains(lower, `linear-gradient(135deg,#0f172a`) {
		t.Fatal("old dark status color block should not be used")
	}
}

func TestWebConsoleUIBottomNavigationFourTabs(t *testing.T) {
	for _, fragment := range []string{
		`id="bottom_nav"`,
		`class="bottom-nav"`,
		`position:fixed`,
		`rgba(255,255,255,0.96)`,
	} {
		if !strings.Contains(webConsoleHTML, fragment) {
			t.Fatalf("bottom navigation missing %q", fragment)
		}
	}
	tabs := []struct {
		nav   string
		panel string
		label string
	}{
		{nav: "home", panel: "quick", label: "首页"},
		{nav: "config", panel: "transport", label: "配置"},
		{nav: "advanced", panel: "advanced", label: "高级"},
		{nav: "logs", panel: "logs", label: "日志"},
	}
	for _, tab := range tabs {
		navAttr := `data-nav="` + tab.nav + `"`
		if strings.Count(webConsoleHTML, navAttr) != 1 {
			t.Fatalf("expected exactly one bottom nav item %s", navAttr)
		}
		tabAttr := `data-tab="` + tab.panel + `"`
		if strings.Count(webConsoleHTML, tabAttr) != 1 {
			t.Fatalf("expected exactly one bottom tab mapping %s", tabAttr)
		}
		panelID := `id="panel-` + tab.panel + `"`
		if strings.Count(webConsoleHTML, panelID) != 1 {
			t.Fatalf("missing section for bottom tab %s", panelID)
		}
		if !strings.Contains(webConsoleHTML, `<span class="tab-label">`+tab.label+`</span>`) {
			t.Fatalf("bottom nav label missing: %s", tab.label)
		}
	}
	for _, scriptFragment := range []string{
		"function switchTab(",
		"function activateTab(",
		"localStorage",
		"history.replaceState",
		"history.pushState",
		"classList.toggle('active'",
	} {
		if !strings.Contains(webConsoleHTML, scriptFragment) {
			t.Fatalf("tab switching script missing %q", scriptFragment)
		}
	}
	for _, forbidden := range []string{"location.reload", ".submit(", "window.location.href"} {
		if strings.Contains(webConsoleHTML, forbidden) {
			t.Fatalf("tab switching must not reload or submit page: found %q", forbidden)
		}
	}
}

func TestWebConsoleUIPreservesLegacyDOMIDsAndAPIPaths(t *testing.T) {
	legacyIDs := []string{
		"status", "service_status", "pending_count", "manual_auth_box", "manual_token_input",
		"apply_manual_token", "config", "base_url", "scan_qr", "stop_qr", "choose_qr_image",
		"qr_video", "qr_image", "qr_text", "import_qr", "device_id", "enabled",
		"allow_insecure_local_http", "allow_query_battery", "allow_query_recent_sms",
		"allow_trigger_upload", "module_update_status", "check_module_update",
		"install_module_update", "hmac_secret", "replace_hmac_secret", "transport_mode",
		"fallback_to_http", "mqtt_broker_url", "mqtt_topic", "mqtt_username", "mqtt_password",
		"sms_database_path", "validate_database", "redetect_database", "database_diagnostic",
		"android_user_id", "watcher_idle_seconds", "poll_interval_seconds", "max_backoff_seconds",
		"runtime_diagnostic", "save",
	}
	for _, id := range legacyIDs {
		needle := `id="` + id + `"`
		if count := strings.Count(webConsoleHTML, needle); count != 1 {
			t.Fatalf("legacy control id %s count=%d, want 1", id, count)
		}
	}

	apiPaths := []string{
		"/api/config",
		"/api/status",
		"/api/database/validate",
		"/api/database/redetect",
		"/api/enrollment",
		"/api/module-update/check",
		"/api/module-update/install",
		"/api/heartbeat",
	}
	sourceBytes, err := os.ReadFile("web_console.go")
	if err != nil {
		t.Fatal(err)
	}
	source := string(sourceBytes)
	for _, path := range apiPaths {
		if !strings.Contains(webConsoleHTML, "'"+path+"'") {
			t.Fatalf("frontend JS does not call API path %s", path)
		}
		if !strings.Contains(source, `case "`+path+`"`) {
			t.Fatalf("Go ServeHTTP route missing API path %s", path)
		}
	}
}

func TestWebConsoleUIHasNoExternalDependencies(t *testing.T) {
	lower := strings.ToLower(webConsoleHTML)
	for _, forbidden := range []string{
		`<script src="http`,
		`<script src='http`,
		`<script src=http`,
		`rel="stylesheet"`,
		`rel='stylesheet'`,
		`@import`,
		`fonts.googleapis.com`,
		`cdn.jsdelivr.net`,
		`unpkg.com`,
	} {
		if strings.Contains(lower, forbidden) {
			t.Fatalf("external resource dependency found: %q", forbidden)
		}
	}
	if strings.Contains(lower, "<script src") {
		t.Fatal("script src attribute is forbidden; all JS must be inline")
	}
	if !strings.Contains(webConsoleHTML, "<svg") {
		t.Fatal("inline SVG icons required for offline rendering")
	}
}

func TestWebConsoleUIHandlerServesPageWithoutEmbeddingToken(t *testing.T) {
	stateDir := t.TempDir()
	handler := newWebConsoleHandler(filepath.Join(stateDir, "config.json"), stateDir, "ui-session-secret", "127.0.0.1:35000")

	request := httptest.NewRequest(http.MethodGet, "/", nil)
	request.Host = "127.0.0.1:35000"
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)

	if recorder.Code != http.StatusOK {
		t.Fatalf("GET / status=%d", recorder.Code)
	}
	if got := recorder.Header().Get("Content-Type"); got != "text/html; charset=utf-8" {
		t.Fatalf("Content-Type=%q", got)
	}
	if !strings.Contains(recorder.Header().Get("Content-Security-Policy"), "default-src 'self'") {
		t.Fatalf("CSP missing default-src self: %q", recorder.Header().Get("Content-Security-Policy"))
	}
	page := recorder.Body.String()
	for _, marker := range []string{"viewport-fit=cover", `id="bottom_nav"`, `data-nav="home"`, `data-nav="config"`, `data-nav="advanced"`, `data-nav="logs"`} {
		if !strings.Contains(page, marker) {
			t.Fatalf("served page missing %q", marker)
		}
	}
	if strings.Contains(page, "ui-session-secret") {
		t.Fatal("session token must not be embedded into HTML")
	}
}
