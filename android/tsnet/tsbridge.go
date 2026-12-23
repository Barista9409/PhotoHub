// Package tsbridge puts Tailscale inside the PhotoHub app (tsnet, Tailscale's official library for
// embedding it in a program): no Tailscale app and no Android VPN. The phone joins the person's
// tailnet as a device of its own; PhotoHub reaches the Synology through a local port
// (127.0.0.1:<port> -> the Synology's Tailscale address), so the app's HTTP code stays as it is.
//
// Built with gomobile bind into an .aar; the Kotlin side calls the exported functions below.
package tsbridge

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"strings"
	"sync"
	"time"

	// Android: interfaces without netlink, DNS without /etc/resolv.conf, the system CA store
	_ "tailscale.com/feature/androidbin"
	"tailscale.com/tsnet"
)

var (
	mu      sync.Mutex
	srv     *tsnet.Server
	ln      net.Listener
	target  string
	lastErr string
	logs    []string
)

func logf(format string, args ...any) {
	line := time.Now().Format("15:04:05 ") + strings.TrimSpace(fmt.Sprintf(format, args...))
	mu.Lock()
	logs = append(logs, line)
	if len(logs) > 200 {
		logs = logs[len(logs)-200:]
	}
	mu.Unlock()
}

// Start brings Tailscale up (in the background) with its state kept in dir. hostname is how this
// phone is listed in the tailnet. Calling it again while it runs does nothing.
func Start(dir, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return nil
	}
	s := &tsnet.Server{Dir: dir, Hostname: hostname, UserLogf: logf, Logf: func(string, ...any) {}}
	if err := s.Start(); err != nil {
		lastErr = err.Error()
		return err
	}
	srv = s
	lastErr = ""
	return nil
}

// Stop shuts Tailscale down (the login is kept in dir for the next Start).
func Stop() {
	mu.Lock()
	s, l := srv, ln
	srv, ln, target = nil, nil, ""
	mu.Unlock()
	if l != nil {
		l.Close()
	}
	if s != nil {
		s.Close()
	}
}

// State is "Stopped", "NoState", "NeedsLogin", "NeedsMachineAuth", "Starting" or "Running".
func State() string {
	st := status()
	if st == nil {
		return "Stopped"
	}
	return st.backend
}

// AuthURL is the address to open in a browser to log in ("" when no login is needed).
func AuthURL() string {
	if st := status(); st != nil {
		return st.authURL
	}
	return ""
}

// Self is how this phone is known in the tailnet: "name 100.x.y.z" ("" before it is in).
func Self() string {
	if st := status(); st != nil {
		return st.self
	}
	return ""
}

// LastError is the last thing that went wrong ("" when nothing did).
func LastError() string {
	mu.Lock()
	defer mu.Unlock()
	return lastErr
}

// Logs are Tailscale's recent messages, newest last (for the error record).
func Logs() string {
	mu.Lock()
	defer mu.Unlock()
	return strings.Join(logs, "\n")
}

// Logout signs this phone out of the tailnet (the next Start asks for a login again).
func Logout() error {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return errors.New("not started")
	}
	lc, err := s.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return lc.Logout(ctx)
}

// Forward listens on 127.0.0.1 and passes each connection on to address (host:port in the
// tailnet, such as the Synology's 100.x.y.z:8765). Returns the local port. Calling it again with
// the same address returns the same port.
func Forward(address string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return 0, errors.New("not started")
	}
	if ln != nil && target == address {
		return ln.Addr().(*net.TCPAddr).Port, nil
	}
	if ln != nil {
		ln.Close()
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	ln, target = l, address
	s := srv
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go pipe(s, c, address)
		}
	}()
	return l.Addr().(*net.TCPAddr).Port, nil
}

func pipe(s *tsnet.Server, c net.Conn, address string) {
	defer c.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	up, err := s.Dial(ctx, "tcp", address)
	cancel()
	if err != nil {
		mu.Lock()
		lastErr = "dial " + address + ": " + err.Error()
		mu.Unlock()
		log.Printf("tsbridge: %v", err)
		return
	}
	defer up.Close()
	done := make(chan struct{}, 2)
	go func() { io.Copy(up, c); closeWrite(up); done <- struct{}{} }()
	go func() { io.Copy(c, up); closeWrite(c); done <- struct{}{} }()
	<-done
	<-done
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		cw.CloseWrite()
	}
}

type snapshot struct{ backend, authURL, self string }

func status() *snapshot {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return nil
	}
	lc, err := s.LocalClient()
	if err != nil {
		return &snapshot{backend: "NoState"}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil {
		return &snapshot{backend: "NoState"}
	}
	out := &snapshot{backend: st.BackendState, authURL: st.AuthURL}
	if st.Self != nil && len(st.TailscaleIPs) > 0 {
		out.self = st.Self.HostName + " " + st.TailscaleIPs[0].String()
	}
	return out
}
