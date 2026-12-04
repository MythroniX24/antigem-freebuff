package freebuff

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestDisabledAnswers503(t *testing.T) {
	mgr := NewManager(t.TempDir(), t.TempDir(), "")
	mgr.Disabled = true
	rec := httptest.NewRecorder()
	mgr.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/freebuff/status", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("status = %d, want 503", rec.Code)
	}
	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatalf("body is not JSON: %v", err)
	}
	if body["disabled"] != true {
		t.Fatalf("disabled = %v, want true", body["disabled"])
	}
}

func TestStatusReportsMissingHost(t *testing.T) {
	dir := t.TempDir()
	mgr := NewManager(t.TempDir(), dir, filepath.Join(dir, "nope"))
	rec := httptest.NewRecorder()
	mgr.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/freebuff/status", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}
	var status Status
	if err := json.Unmarshal(rec.Body.Bytes(), &status); err != nil {
		t.Fatalf("body is not JSON: %v", err)
	}
	if status.Available {
		t.Fatal("available = true for a missing host")
	}
	if status.Running {
		t.Fatal("running = true before any start")
	}
}

func TestProxyKeepsPathAndAddsToken(t *testing.T) {
	var seenPath, seenToken, seenBody string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPath = r.URL.Path
		seenToken = r.Header.Get("x-antigem-token")
		raw, _ := io.ReadAll(r.Body)
		seenBody = string(raw)
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = w.Write([]byte("event: run_finished\ndata: {}\n\n"))
	}))
	defer upstream.Close()

	mgr := NewManager(t.TempDir(), t.TempDir(), "")
	mgr.UpstreamURL = upstream.URL

	req := httptest.NewRequest(http.MethodPost, "/api/freebuff/v1/runs", strings.NewReader(`{"prompt":"hi"}`))
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	mgr.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}
	if seenPath != "/v1/runs" {
		t.Fatalf("upstream path = %q, want /v1/runs", seenPath)
	}
	if seenToken == "" {
		t.Fatal("the bridge token was not forwarded")
	}
	if seenBody != `{"prompt":"hi"}` {
		t.Fatalf("upstream body = %q", seenBody)
	}
	if !strings.Contains(rec.Body.String(), "event: run_finished") {
		t.Fatalf("streamed body was not relayed: %q", rec.Body.String())
	}
}

func TestResolveHostDirFindsScript(t *testing.T) {
	root := t.TempDir()
	hostDir := filepath.Join(root, "freebuff_host")
	if err := os.MkdirAll(filepath.Join(hostDir, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(hostDir, "src", "index.mjs"), []byte("//"), 0o644); err != nil {
		t.Fatal(err)
	}
	if got := resolveHostDir(hostDir); got != hostDir {
		t.Fatalf("resolveHostDir = %q, want %q", got, hostDir)
	}
}

func TestUnreachableUpstreamIs502(t *testing.T) {
	mgr := NewManager(t.TempDir(), t.TempDir(), "")
	mgr.UpstreamURL = "http://127.0.0.1:1"
	rec := httptest.NewRecorder()
	mgr.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/freebuff/v1/sessions", nil))
	if rec.Code != http.StatusBadGateway {
		t.Fatalf("status = %d, want 502", rec.Code)
	}
}
