package main

import (
	"io"
	"net"
	"net/netip"
	"testing"
	"time"
)

func TestBlocked(t *testing.T) {
	for _, s := range []string{"127.0.0.1", "::1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "fd00::1", "fe80::1", "::ffff:127.0.0.1", "198.18.0.1",
		"0.1.2.3", "240.0.0.1", "255.255.255.255", "192.0.0.8", "192.0.2.1", "2001:db8::1", "2002:a00:1::1", "ff02::1"} {
		if !blocked(netip.MustParseAddr(s)) {
			t.Errorf("%s must be blocked", s)
		}
	}
	for _, s := range []string{"1.1.1.1", "8.8.8.8", "2606:4700::1111"} {
		if blocked(netip.MustParseAddr(s)) {
			t.Errorf("%s must be allowed", s)
		}
	}
}

// The server's own public addresses (v4 and v6) must not be reachable through the tunnel.
func TestOwnPublicAddressesBlocked(t *testing.T) {
	saved := interfaceAddrs
	defer func() { interfaceAddrs = saved; refreshOwnAddrs() }()
	interfaceAddrs = func() ([]net.Addr, error) {
		return []net.Addr{
			&net.IPNet{IP: net.ParseIP("203.0.114.7"), Mask: net.CIDRMask(24, 32)},
			&net.IPNet{IP: net.ParseIP("2a01:4f8::7"), Mask: net.CIDRMask(64, 128)},
		}, nil
	}
	refreshOwnAddrs()
	for _, s := range []string{"203.0.114.7", "::ffff:203.0.114.7", "2a01:4f8::7"} {
		if !blocked(netip.MustParseAddr(s)) {
			t.Errorf("own address %s must be blocked", s)
		}
	}
	if blocked(netip.MustParseAddr("203.0.114.8")) {
		t.Error("a neighbour's address was blocked")
	}
}

// handshake runs serve on one end of a pipe and returns the other end.
func handshake(t *testing.T, l login) net.Conn {
	t.Helper()
	saved := creds
	creds = l
	t.Cleanup(func() { creds = saved })
	a, b := net.Pipe()
	go serve(a)
	b.SetDeadline(time.Now().Add(5 * time.Second))
	return b
}

func read(t *testing.T, c net.Conn, n int) []byte {
	t.Helper()
	buf := make([]byte, n)
	if _, err := io.ReadFull(c, buf); err != nil {
		t.Fatal(err)
	}
	return buf
}

// connectLoopback asks for 127.0.0.1:80, which is refused after a successful login.
func connectLoopback(t *testing.T, c net.Conn) byte {
	c.Write([]byte{5, 1, 0, 1, 127, 0, 0, 1, 0, 80})
	return read(t, c, 10)[1]
}

func TestLoginRequired(t *testing.T) {
	l := login{user: "u1", pass: "secret+pass"}
	// Right login: accepted (the request itself is then judged).
	c := handshake(t, l)
	c.Write([]byte{5, 1, 2})
	if r := read(t, c, 2); r[1] != 2 {
		t.Fatalf("method %v, want user/pass", r)
	}
	c.Write(append(append([]byte{1, 2}, "u1"...), append([]byte{11}, "secret+pass"...)...))
	if r := read(t, c, 2); r[1] != 0 {
		t.Fatalf("right login refused: %v", r)
	}
	if code := connectLoopback(t, c); code != repNotAllowed {
		t.Fatalf("reply %d, want not allowed", code)
	}
	// Wrong password.
	c = handshake(t, l)
	c.Write([]byte{5, 1, 2})
	read(t, c, 2)
	c.Write(append(append([]byte{1, 2}, "u1"...), append([]byte{5}, "wrong"...)...))
	if r := read(t, c, 2); r[1] == 0 {
		t.Fatal("wrong password accepted")
	}
	// No login offered.
	c = handshake(t, l)
	c.Write([]byte{5, 1, 0})
	if r := read(t, c, 2); r[1] != 0xff {
		t.Fatalf("no-login client accepted: %v", r)
	}
}

func TestLegacyModeAcceptsNoLogin(t *testing.T) {
	c := handshake(t, login{user: "u", pass: "p", allowNone: true})
	c.Write([]byte{5, 1, 0})
	if r := read(t, c, 2); r[1] != 0 {
		t.Fatalf("legacy no-login client refused: %v", r)
	}
	c = handshake(t, login{})
	c.Write([]byte{5, 1, 0})
	if r := read(t, c, 2); r[1] != 0 {
		t.Fatalf("no-auth server refused a no-login client: %v", r)
	}
}

func TestIdleConnectionClosed(t *testing.T) {
	a1, a2 := net.Pipe()
	b1, b2 := net.Pipe()
	done := make(chan struct{})
	go func() { pipe(a1, b1, 200*time.Millisecond); close(done) }()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("idle connection was kept open")
	}
	a2.Close()
	b2.Close()
}
