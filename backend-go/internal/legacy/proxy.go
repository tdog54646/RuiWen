package legacy

import (
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"time"
)

func NewProxy(target *url.URL) http.Handler {
	proxy := httputil.NewSingleHostReverseProxy(target)
	proxy.Director = nil
	proxy.Rewrite = func(request *httputil.ProxyRequest) {
		remoteIP := request.In.RemoteAddr
		if host, _, err := net.SplitHostPort(request.In.RemoteAddr); err == nil {
			remoteIP = host
		}
		parsedRemote := net.ParseIP(remoteIP)
		if parsedRemote != nil && (parsedRemote.IsPrivate() || parsedRemote.IsLoopback()) {
			if forwarded := net.ParseIP(request.In.Header.Get("X-Real-IP")); forwarded != nil {
				remoteIP = forwarded.String()
			}
		}
		request.SetURL(target)
		request.Out.Header.Del("Forwarded")
		request.Out.Header.Del("X-Forwarded-For")
		request.Out.Header.Del("X-Forwarded-Host")
		request.Out.Header.Del("X-Forwarded-Proto")
		request.Out.Header.Del("X-Real-IP")
		request.Out.Header.Set("X-Forwarded-For", remoteIP)
		request.Out.Header.Set("X-Forwarded-Host", request.In.Host)
		if request.In.TLS == nil {
			request.Out.Header.Set("X-Forwarded-Proto", "http")
		} else {
			request.Out.Header.Set("X-Forwarded-Proto", "https")
		}
	}
	proxy.FlushInterval = -1 * time.Second
	proxy.ErrorHandler = func(w http.ResponseWriter, _ *http.Request, _ error) {
		http.Error(w, "legacy backend unavailable", http.StatusBadGateway)
	}
	return proxy
}
