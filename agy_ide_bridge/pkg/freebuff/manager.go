// Package freebuff supervises the Freebuff agent runtime host and relays the
// app's structured requests to it.
//
// The runtime itself is Freebuff's own engine, the official @codebuff/sdk
// (Apache-2.0), run by Node inside the Linux environment (see freebuff_host/ in
// the repository root). This package only owns its lifecycle and the HTTP door:
//
//	AntiGem (Kotlin)  ->  /api/freebuff/*  ->  host on 127.0.0.1:<port>
//
// Nothing here parses terminal text. The app speaks JSON and Server-Sent
// Events, and the host speaks the same to the bridge.
package freebuff

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Status is what /api/freebuff/status answers.
type Status struct {
	Available bool     `json:"available"`
	Running   bool     `json:"running"`
	Starting  bool     `json:"starting"`
	Disabled  bool     `json:"disabled,omitempty"`
	Port      int      `json:"port,omitempty"`
	Node      string   `json:"node,omitempty"`
	HostDir   string   `json:"host_dir,omitempty"`
	Error     string   `json:"error,omitempty"`
	Logs      []string `json:"logs,omitempty"`
}

// Manager starts, stops and proxies one host process.
type Manager struct {
	// HostDir is the extracted freebuff_host directory (holds src/index.mjs).
	HostDir string
	// NodeBin is the Node (or Bun) executable. Empty: look for node, then bun.
	NodeBin string
	// WorkspaceDir is the project root the agent may work in.
	WorkspaceDir string
	// ExtraRoots are further allowed project roots (e.g. shared storage).
	ExtraRoots []string
	// Disabled answers every route with 503 (bridge started with --no-freebuff).
	Disabled bool
	// UpstreamURL, when set, skips process management and proxies here (tests).
	UpstreamURL string

	mu       sync.Mutex
	cmd      *exec.Cmd
	port     int
	token    string
	starting bool
	lastErr  string
	logs     []string
	proxy    *httputil.ReverseProxy
	client   *http.Client
}

const (
	maxLogLines   = 200
	startTimeout  = 60 * time.Second
	healthTimeout = 2 * time.Second
)

// NewManager builds a manager. hostDir may be empty, in which case the host is
// looked up beside the bridge binary and in ANTIGEM_FREEBUFF_HOST.
func NewManager(homeDir, workspaceDir, hostDir string) *Manager {
	m := &Manager{
		HostDir:      resolveHostDir(hostDir),
		WorkspaceDir: workspaceDir,
		client:       &http.Client{Timeout: healthTimeout},
	}
	token, err := randomToken()
	if err != nil {
		m.lastErr = "cannot create the runtime token"
	}
	m.token = token
	return m
}

func resolveHostDir(explicit string) string {
	candidates := []string{}
	if explicit != "" {
		candidates = append(candidates, explicit)
	}
	if env := os.Getenv("ANTIGEM_FREEBUFF_HOST"); env != "" {
		candidates = append(candidates, env)
	}
	if self, err := os.Executable(); err == nil {
		dir := filepath.Dir(self)
		candidates = append(candidates,
			filepath.Join(dir, "freebuff_host"),
			filepath.Join(dir, "..", "freebuff_host"),
		)
	}
	candidates = append(candidates, "freebuff_host")
	for _, candidate := range candidates {
		if st, err := os.Stat(filepath.Join(candidate, "src", "index.mjs")); err == nil && !st.IsDir() {
			if abs, absErr := filepath.Abs(candidate); absErr == nil {
				return abs
			}
			return candidate
		}
	}
	if len(candidates) > 0 {
		return candidates[0]
	}
	return ""
}

func randomToken() (string, error) {
	buf := make([]byte, 24)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf), nil
}

// ServeHTTP implements the bridge's /api/freebuff/ routes.
func (m *Manager) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if m.Disabled {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{
			"success":  false,
			"disabled": true,
			"error":    "Freebuff is turned off in the app",
		})
		return
	}
	path := strings.TrimPrefix(r.URL.Path, "/api/freebuff")
	switch {
	case path == "/status" || path == "/status/":
		writeJSON(w, http.StatusOK, m.status())
		return
	case path == "/start" || path == "/start/":
		if err := m.EnsureRunning(); err != nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{
				"success": false,
				"error":   err.Error(),
			})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"success": true, "status": m.status()})
		return
	case path == "/stop" || path == "/stop/":
		m.Stop()
		writeJSON(w, http.StatusOK, map[string]any{"success": true})
		return
	}

	if err := m.EnsureRunning(); err != nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{
			"success": false,
			"error":   err.Error(),
		})
		return
	}
	m.forward(w, r, path)
}

func (m *Manager) status() Status {
	m.mu.Lock()
	defer m.mu.Unlock()
	return Status{
		Available: m.HostDir != "" && m.hostScriptExists(),
		Running:   m.cmd != nil || m.UpstreamURL != "",
		Starting:  m.starting,
		Port:      m.port,
		Node:      m.NodeBin,
		HostDir:   m.HostDir,
		Error:     m.lastErr,
		Logs:      append([]string(nil), m.logs...),
	}
}

func (m *Manager) hostScriptExists() bool {
	if m.HostDir == "" {
		return false
	}
	st, err := os.Stat(filepath.Join(m.HostDir, "src", "index.mjs"))
	return err == nil && !st.IsDir()
}

// EnsureRunning starts the host when it is not running, and restarts it after
// an unexpected exit. It is safe to call from several requests at once.
func (m *Manager) EnsureRunning() error {
	m.mu.Lock()
	if m.UpstreamURL != "" {
		m.mu.Unlock()
		return nil
	}
	if m.cmd != nil && m.port != 0 {
		m.mu.Unlock()
		return nil
	}
	if m.cmd == nil && !m.starting {
		err := m.startLocked()
		m.mu.Unlock()
		if err != nil {
			return err
		}
	} else {
		m.mu.Unlock()
	}
	// A request that wakes the runtime waits for it to answer health: the app
	// should never see a half-started host.
	deadline := time.Now().Add(startTimeout)
	for {
		m.mu.Lock()
		ready := m.port != 0
		lastErr := m.lastErr
		startingNow := m.starting
		m.mu.Unlock()
		if ready {
			return nil
		}
		if lastErr != "" && !startingNow {
			return errors.New(lastErr)
		}
		if time.Now().After(deadline) {
			return errors.New("the Freebuff runtime did not become ready")
		}
		time.Sleep(150 * time.Millisecond)
	}
}

func (m *Manager) startLocked() error {
	if !m.hostScriptExists() {
		return errors.New("the Freebuff runtime is not installed on this server (freebuff_host/ missing)")
	}
	node, err := m.findNode()
	if err != nil {
		return err
	}
	port, err := freePort()
	if err != nil {
		return errors.New("no free port for the Freebuff runtime")
	}
	args := []string{
		filepath.Join(m.HostDir, "src", "index.mjs"),
		"--port", fmt.Sprint(port),
		"--token", m.token,
		"--state-dir", filepath.Join(os.Getenv("HOME"), ".antigem_freebuff", "sessions"),
	}
	roots := append([]string{m.WorkspaceDir}, m.ExtraRoots...)
	for _, root := range roots {
		if root != "" {
			args = append(args, "--workspace", root)
		}
	}

	cmd := exec.Command(node, args...)
	cmd.Dir = m.HostDir
	cmd.Env = append(os.Environ(), "NODE_NO_WARNINGS=1")
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return errors.New("cannot read the runtime's output")
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return errors.New("cannot read the runtime's errors")
	}
	m.starting = true
	m.lastErr = ""
	if err := cmd.Start(); err != nil {
		m.starting = false
		m.lastErr = "cannot start Node for the Freebuff runtime"
		return errors.New(m.lastErr)
	}
	m.cmd = cmd

	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); m.pipe(stdout) }()
	go func() { defer wg.Done(); m.pipe(stderr) }()

	go func() {
		// Readiness is a health answer, never a fixed sleep.
		deadline := time.Now().Add(startTimeout)
		for time.Now().Before(deadline) {
			if m.healthy(port) {
				m.mu.Lock()
				m.port = port
				m.starting = false
				m.lastErr = ""
				m.mu.Unlock()
				return
			}
			if cmd.ProcessState != nil && cmd.ProcessState.Exited() {
				break
			}
			time.Sleep(200 * time.Millisecond)
		}
		m.mu.Lock()
		m.starting = false
		m.lastErr = "the Freebuff runtime did not become ready"
		m.mu.Unlock()
		_ = cmd.Process.Kill()
	}()

	go func() {
		err := cmd.Wait()
		wg.Wait()
		m.mu.Lock()
		if m.cmd == cmd {
			m.cmd = nil
			m.port = 0
			if err != nil && m.lastErr == "" {
				m.lastErr = "the Freebuff runtime stopped"
			}
		}
		m.mu.Unlock()
	}()
	return nil
}

func (m *Manager) pipe(r io.Reader) {
	buf := make([]byte, 4096)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			m.appendLog(strings.TrimRight(string(buf[:n]), "\n"))
		}
		if err != nil {
			return
		}
	}
}

func (m *Manager) appendLog(line string) {
	if strings.TrimSpace(line) == "" {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, part := range strings.Split(line, "\n") {
		m.logs = append(m.logs, part)
	}
	if len(m.logs) > maxLogLines {
		m.logs = m.logs[len(m.logs)-maxLogLines:]
	}
}

func (m *Manager) healthy(port int) bool {
	resp, err := m.client.Get(fmt.Sprintf("http://127.0.0.1:%d/health", port))
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode == http.StatusOK
}

func (m *Manager) findNode() (string, error) {
	if m.NodeBin != "" {
		if path, err := exec.LookPath(m.NodeBin); err == nil {
			return path, nil
		}
		m.NodeBin = ""
		return "", fmt.Errorf("%s was not found on this server", m.NodeBin)
	}
	for _, candidate := range []string{"node", "nodejs", "bun"} {
		if path, err := exec.LookPath(candidate); err == nil {
			m.NodeBin = path
			return path, nil
		}
	}
	return "", errors.New("Node.js 22+ (or Bun) is needed for the Freebuff runtime")
}

// Stop ends the host process, waiting briefly for it to exit.
func (m *Manager) Stop() {
	m.mu.Lock()
	cmd := m.cmd
	m.cmd = nil
	m.port = 0
	m.mu.Unlock()
	if cmd == nil || cmd.Process == nil {
		return
	}
	_ = cmd.Process.Signal(os.Interrupt)
	done := make(chan struct{})
	go func() {
		_, _ = cmd.Process.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		_ = cmd.Process.Kill()
	}
}

// forward relays one request to the running host, keeping the caller's body,
// streaming (SSE) and cancellation intact.
func (m *Manager) forward(w http.ResponseWriter, r *http.Request, path string) {
	m.mu.Lock()
	port := m.port
	upstream := m.UpstreamURL
	token := m.token
	m.mu.Unlock()

	target := upstream
	if target == "" {
		target = fmt.Sprintf("http://127.0.0.1:%d", port)
	}
	base, err := url.Parse(target)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]any{"error": "bad runtime address"})
		return
	}
	proxy := &httputil.ReverseProxy{
		Director: func(req *http.Request) {
			req.URL.Scheme = base.Scheme
			req.URL.Host = base.Host
			req.URL.Path = path
			req.URL.RawPath = ""
			req.Host = base.Host
			req.Header.Set("x-antigem-token", token)
		},
		FlushInterval: -1,
		ErrorHandler: func(w http.ResponseWriter, _ *http.Request, _ error) {
			writeJSON(w, http.StatusBadGateway, map[string]any{
				"error": "the Freebuff runtime is not reachable",
			})
		},
	}
	proxy.ServeHTTP(w, r)
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func freePort() (int, error) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	defer listener.Close()
	return listener.Addr().(*net.TCPAddr).Port, nil
}
