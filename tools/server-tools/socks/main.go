// maximus-socks is the small SOCKS5 server behind the DNS tunnel (dnstt-server forwards each tunnel
// stream to it). It listens on a loopback address only and supports CONNECT only.
//
// With -auth-file (one "user:pass" line) it requires that username/password login (RFC 1929): the
// app's Xray sends it through the tunnel, so a leaked tunnel key alone no longer makes the server an
// open proxy. A server installed before logins existed keeps accepting clients without one while the
// -legacy-file exists, so old links keep working until the key is replaced. Without -auth-file it
// takes no login, as before.
//
// It refuses destinations on the server itself (loopback, and every address on its own interfaces,
// public ones included, re-read every minute) or on private and reserved networks, so the tunnel
// can reach the internet but not the server's own services (an admin panel bound to 0.0.0.0 and
// closed only by the firewall, a cloud metadata address, the provider's internal network). A
// connection idle for -idle in both directions is closed.
package main

import (
	"context"
	"crypto/subtle"
	"encoding/binary"
	"errors"
	"flag"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// login is the username and password clients must send; empty when none is required.
type login struct {
	user, pass string
	// allowNone also accepts clients that offer no login (legacy installs).
	allowNone bool
}

var (
	creds       login
	idleTimeout = 5 * time.Minute
)

// readLogin reads one "user:pass" line.
func readLogin(path string) (login, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return login{}, err
	}
	line := strings.TrimSpace(string(b))
	user, pass, ok := strings.Cut(line, ":")
	if !ok || user == "" || pass == "" || len(user) > 255 || len(pass) > 255 {
		return login{}, errors.New("auth file must hold one user:pass line")
	}
	return login{user: user, pass: pass}, nil
}

func main() {
	listen := flag.String("listen", "127.0.0.1:1080", "loopback address to listen on")
	authFile := flag.String("auth-file", "", "file with one user:pass line; clients must send this login")
	legacyFile := flag.String("legacy-file", "", "while this file exists, clients without a login are accepted too")
	flag.DurationVar(&idleTimeout, "idle", idleTimeout, "close a connection idle this long in both directions")
	flag.Parse()
	if *authFile != "" {
		var err error
		if creds, err = readLogin(*authFile); err != nil {
			log.Fatalf("-auth-file: %v", err)
		}
		if *legacyFile != "" {
			if _, err := os.Stat(*legacyFile); err == nil {
				creds.allowNone = true
				log.Printf("legacy mode: clients without a login are accepted too")
			}
		}
	}
	refreshOwnAddrs()
	go func() {
		for range time.Tick(time.Minute) {
			refreshOwnAddrs()
		}
	}()
	host, _, err := net.SplitHostPort(*listen)
	if err != nil {
		log.Fatalf("bad -listen: %v", err)
	}
	if ip, err := netip.ParseAddr(host); err != nil || !ip.IsLoopback() {
		log.Fatalf("-listen must be a loopback address, got %q", host)
	}
	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		log.Fatal(err)
	}
	log.Printf("listening on %s", *listen)
	for {
		c, err := ln.Accept()
		if err != nil {
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			log.Fatal(err)
		}
		go serve(c)
	}
}

// blocked reports addresses the tunnel must never reach.
func blocked(ip netip.Addr) bool {
	ip = ip.Unmap()
	if !ip.IsValid() || ip.IsLoopback() || ip.IsPrivate() || ip.IsUnspecified() ||
		ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsInterfaceLocalMulticast() || ip.IsMulticast() {
		return true
	}
	for _, p := range reserved {
		if p.Contains(ip) {
			return true
		}
	}
	return isOwnAddr(ip)
}

var reserved = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),       // "this network"
	netip.MustParsePrefix("100.64.0.0/10"),   // carrier-grade NAT
	netip.MustParsePrefix("192.0.0.0/24"),    // IETF protocol assignments
	netip.MustParsePrefix("192.0.2.0/24"),    // documentation
	netip.MustParsePrefix("198.18.0.0/15"),   // benchmarking
	netip.MustParsePrefix("198.51.100.0/24"), // documentation
	netip.MustParsePrefix("203.0.113.0/24"),  // documentation
	netip.MustParsePrefix("240.0.0.0/4"),     // reserved, and 255.255.255.255
	netip.MustParsePrefix("64:ff9b:1::/48"),  // local-use NAT64
	netip.MustParsePrefix("100::/64"),        // discard
	netip.MustParsePrefix("2001:db8::/32"),   // documentation
	netip.MustParsePrefix("2002::/16"),       // 6to4, may embed a private IPv4 address
}

// The server's own addresses, from its interfaces.
var (
	ownMu    sync.RWMutex
	ownAddrs = map[netip.Addr]bool{}
	// interfaceAddrs is replaced by tests.
	interfaceAddrs = net.InterfaceAddrs
)

func refreshOwnAddrs() {
	addrs, err := interfaceAddrs()
	if err != nil {
		log.Printf("reading interface addresses: %v", err)
		return
	}
	own := map[netip.Addr]bool{}
	for _, a := range addrs {
		var ip net.IP
		switch v := a.(type) {
		case *net.IPNet:
			ip = v.IP
		case *net.IPAddr:
			ip = v.IP
		}
		if addr, ok := netip.AddrFromSlice(ip); ok {
			own[addr.Unmap()] = true
		}
	}
	ownMu.Lock()
	ownAddrs = own
	ownMu.Unlock()
}

func isOwnAddr(ip netip.Addr) bool {
	ownMu.RLock()
	defer ownMu.RUnlock()
	return ownAddrs[ip.Unmap()]
}

const (
	repSuccess     = 0x00
	repFailure     = 0x01
	repNotAllowed  = 0x02
	repUnreachable = 0x04
	repCmdNotSup   = 0x07
	repAddrNotSup  = 0x08
)

func reply(c net.Conn, code byte) {
	c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
}

func serve(c net.Conn) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(30 * time.Second))
	buf := make([]byte, 262)
	// Greeting: VER NMETHODS METHODS...
	if _, err := io.ReadFull(c, buf[:2]); err != nil || buf[0] != 5 {
		return
	}
	n := int(buf[1])
	if _, err := io.ReadFull(c, buf[:n]); err != nil {
		return
	}
	noAuth, userPass := false, false
	for _, m := range buf[:n] {
		switch m {
		case 0:
			noAuth = true
		case 2:
			userPass = true
		}
	}
	switch {
	case creds.user != "" && userPass:
		c.Write([]byte{5, 2})
		if !checkLogin(c, buf) {
			return
		}
	case creds.user == "" && noAuth, creds.allowNone && noAuth:
		c.Write([]byte{5, 0})
	default:
		c.Write([]byte{5, 0xff})
		return
	}
	// Request: VER CMD RSV ATYP DST.ADDR DST.PORT
	if _, err := io.ReadFull(c, buf[:4]); err != nil || buf[0] != 5 {
		return
	}
	if buf[1] != 1 {
		reply(c, repCmdNotSup)
		return
	}
	var host string
	switch buf[3] {
	case 1:
		if _, err := io.ReadFull(c, buf[:4]); err != nil {
			return
		}
		host = netip.AddrFrom4([4]byte(buf[:4])).String()
	case 4:
		if _, err := io.ReadFull(c, buf[:16]); err != nil {
			return
		}
		host = netip.AddrFrom16([16]byte(buf[:16])).String()
	case 3:
		if _, err := io.ReadFull(c, buf[:1]); err != nil {
			return
		}
		l := int(buf[0])
		if _, err := io.ReadFull(c, buf[:l]); err != nil {
			return
		}
		host = string(buf[:l])
	default:
		reply(c, repAddrNotSup)
		return
	}
	if _, err := io.ReadFull(c, buf[:2]); err != nil {
		return
	}
	port := binary.BigEndian.Uint16(buf[:2])

	// Resolve here and dial the checked address, so a name cannot point the tunnel inward.
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	ips, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	cancel()
	if err != nil || len(ips) == 0 {
		reply(c, repUnreachable)
		return
	}
	var target netip.Addr
	for _, ip := range ips {
		if !blocked(ip) {
			target = ip.Unmap()
			break
		}
	}
	if !target.IsValid() {
		reply(c, repNotAllowed)
		return
	}
	up, err := net.DialTimeout("tcp", net.JoinHostPort(target.String(), strconv.Itoa(int(port))), 15*time.Second)
	if err != nil {
		reply(c, repUnreachable)
		return
	}
	defer up.Close()
	reply(c, repSuccess)
	c.SetDeadline(time.Time{})
	pipe(c, up, idleTimeout)
}

// checkLogin reads an RFC 1929 username/password request and answers it.
func checkLogin(c net.Conn, buf []byte) bool {
	if _, err := io.ReadFull(c, buf[:2]); err != nil || buf[0] != 1 {
		return false
	}
	ulen := int(buf[1])
	if _, err := io.ReadFull(c, buf[:ulen]); err != nil {
		return false
	}
	user := string(buf[:ulen])
	if _, err := io.ReadFull(c, buf[:1]); err != nil {
		return false
	}
	plen := int(buf[0])
	if _, err := io.ReadFull(c, buf[:plen]); err != nil {
		return false
	}
	pass := string(buf[:plen])
	ok := subtle.ConstantTimeCompare([]byte(user), []byte(creds.user)) == 1 &&
		subtle.ConstantTimeCompare([]byte(pass), []byte(creds.pass)) == 1
	if !ok {
		c.Write([]byte{1, 1})
		return false
	}
	c.Write([]byte{1, 0})
	return true
}

// pipe copies both ways until both sides are done, closing both when nothing moved
// in either direction for idle.
func pipe(a, b net.Conn, idle time.Duration) {
	var last atomicTime
	last.touch()
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		buf := make([]byte, 32*1024)
		for {
			n, err := src.Read(buf)
			if n > 0 {
				last.touch()
				if _, werr := dst.Write(buf[:n]); werr != nil {
					break
				}
			}
			if err != nil {
				break
			}
		}
		closeWrite(dst)
		done <- struct{}{}
	}
	go cp(b, a)
	go cp(a, b)
	tick := time.NewTicker(idle / 4)
	defer tick.Stop()
	for finished := 0; finished < 2; {
		select {
		case <-done:
			finished++
		case <-tick.C:
			if time.Since(last.get()) >= idle {
				a.Close()
				b.Close()
			}
		}
	}
}

type atomicTime struct {
	mu sync.Mutex
	t  time.Time
}

func (a *atomicTime) touch() { a.mu.Lock(); a.t = time.Now(); a.mu.Unlock() }
func (a *atomicTime) get() time.Time {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.t
}

func closeWrite(c net.Conn) {
	if t, ok := c.(*net.TCPConn); ok {
		t.CloseWrite()
	}
}
