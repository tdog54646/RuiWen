package legacy

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"
)

func TestProxyFlushesStreamingResponsesPromptly(t *testing.T) {
	release := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = fmt.Fprint(w, "data: first\n\n")
		w.(http.Flusher).Flush()
		<-release
		_, _ = fmt.Fprint(w, "data: second\n\n")
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	proxyServer := httptest.NewServer(NewProxy(u))
	defer proxyServer.Close()

	resp, err := http.Get(proxyServer.URL + "/api/qa/chat")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	line := make(chan string, 1)
	go func() {
		text, _ := bufio.NewReader(resp.Body).ReadString('\n')
		line <- text
	}()
	select {
	case got := <-line:
		if got != "data: first\n" {
			t.Fatalf("first line = %q", got)
		}
	case <-time.After(500 * time.Millisecond):
		t.Fatal("first SSE chunk was buffered")
	}
	close(release)
}

func TestProxyReplacesSpoofedForwardingHeaders(t *testing.T) {
	got := make(chan http.Header, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got <- r.Header.Clone()
		w.WriteHeader(http.StatusNoContent)
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	request := httptest.NewRequest(http.MethodGet, "http://go-backend/api/auth/me", nil)
	request.RemoteAddr = "192.0.2.25:4321"
	request.Header.Set("X-Forwarded-For", "203.0.113.99")
	request.Header.Set("X-Real-IP", "203.0.113.98")
	response := httptest.NewRecorder()

	NewProxy(u).ServeHTTP(response, request)

	headers := <-got
	if value := headers.Get("X-Forwarded-For"); value != "192.0.2.25" {
		t.Fatalf("X-Forwarded-For = %q", value)
	}
	if value := headers.Get("X-Real-IP"); value != "" {
		t.Fatalf("X-Real-IP = %q, want removed", value)
	}
}

func TestProxyPreservesRealClientFromTrustedPrivateProxy(t *testing.T) {
	got := make(chan string, 1)
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got <- r.Header.Get("X-Forwarded-For")
		w.WriteHeader(http.StatusNoContent)
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	request := httptest.NewRequest(http.MethodGet, "http://go-backend/api/auth/me", nil)
	request.RemoteAddr = "172.20.0.5:4321"
	request.Header.Set("X-Real-IP", "198.51.100.17")
	request.Header.Set("X-Forwarded-For", "spoofed, 198.51.100.17")

	NewProxy(u).ServeHTTP(httptest.NewRecorder(), request)

	if value := <-got; value != "198.51.100.17" {
		t.Fatalf("X-Forwarded-For = %q", value)
	}
}

func TestProxyCarriesWebSocketUpgradeTraffic(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Upgrade") != "websocket" {
			t.Fatalf("Upgrade = %q", r.Header.Get("Upgrade"))
		}
		connection, buffered, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer connection.Close()
		_, _ = buffered.WriteString("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n")
		_ = buffered.Flush()
		payload := make([]byte, 4)
		if _, err := io.ReadFull(connection, payload); err == nil {
			_, _ = connection.Write(payload)
		}
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	proxyServer := httptest.NewServer(NewProxy(u))
	defer proxyServer.Close()
	proxyURL, _ := url.Parse(proxyServer.URL)
	connection, err := net.DialTimeout("tcp", proxyURL.Host, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer connection.Close()
	_, _ = fmt.Fprintf(connection, "GET /ws/asr HTTP/1.1\r\nHost: %s\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n", proxyURL.Host)
	reader := bufio.NewReader(connection)
	response, err := http.ReadResponse(reader, &http.Request{Method: http.MethodGet})
	if err != nil {
		t.Fatal(err)
	}
	if response.StatusCode != http.StatusSwitchingProtocols {
		t.Fatalf("status = %d", response.StatusCode)
	}
	_, _ = connection.Write([]byte("ping"))
	echo := make([]byte, 4)
	if _, err := io.ReadFull(reader, echo); err != nil {
		t.Fatal(err)
	}
	if string(echo) != "ping" {
		t.Fatalf("echo = %q", echo)
	}
}

func TestProxyPropagatesClientCancellation(t *testing.T) {
	canceled := make(chan struct{})
	started := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(started)
		<-r.Context().Done()
		close(canceled)
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	proxyServer := httptest.NewServer(NewProxy(u))
	defer proxyServer.Close()
	ctx, cancel := context.WithCancel(context.Background())
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, proxyServer.URL+"/api/qa/chat", nil)
	done := make(chan struct{})
	go func() {
		_, _ = http.DefaultClient.Do(req)
		close(done)
	}()
	<-started
	cancel()
	select {
	case <-canceled:
	case <-time.After(time.Second):
		t.Fatal("upstream context was not canceled")
	}
	<-done
}
