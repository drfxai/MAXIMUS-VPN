// MAXIMUS VPN patch tests for usque (copied next to api/masque.go by scripts/engines/usque-pq.py).
package api

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/yosida95/uritemplate/v3"
)

func maximusCert(t *testing.T) (*ecdsa.PrivateKey, [][]byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "maximus-test"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), DNSNames: []string{"localhost"}}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	return key, [][]byte{der}
}

func maximusServerConfig(t *testing.T, groups []tls.CurveID, protos ...string) *tls.Config {
	key, cert := maximusCert(t)
	return &tls.Config{Certificates: []tls.Certificate{{Certificate: cert, PrivateKey: key}}, CurvePreferences: groups,
		NextProtos: protos, MinVersion: tls.VersionTLS13}
}

func maximusClientConfig(t *testing.T) *tls.Config {
	key, cert := maximusCert(t)
	cfg, err := PrepareTlsConfig(key, &key.PublicKey, cert, "localhost", true)
	if err != nil {
		t.Fatal(err)
	}
	return cfg
}

func captureTLSGroupLines(t *testing.T) *bytes.Buffer {
	var buf bytes.Buffer
	maximusTLSGroupMu.Lock()
	old := maximusTLSGroupOut
	maximusTLSGroupOut = &buf
	maximusTLSGroupMu.Unlock()
	t.Cleanup(func() { maximusTLSGroupMu.Lock(); maximusTLSGroupOut = old; maximusTLSGroupMu.Unlock() })
	return &buf
}

func TestMaximusOffersHybridFirstWithX25519Fallback(t *testing.T) {
	cfg := maximusClientConfig(t)
	want := []tls.CurveID{tls.X25519MLKEM768, tls.X25519, tls.CurveP256}
	if len(cfg.CurvePreferences) != len(want) {
		t.Fatalf("CurvePreferences = %v, want %v", cfg.CurvePreferences, want)
	}
	for i := range want {
		if cfg.CurvePreferences[i] != want[i] {
			t.Fatalf("CurvePreferences = %v, want %v", cfg.CurvePreferences, want)
		}
	}
	if !MaximusIsHybrid(tls.X25519MLKEM768) || MaximusIsHybrid(tls.X25519) || MaximusIsHybrid(tls.CurveP256) || MaximusIsHybrid(0) {
		t.Fatal("hybrid classification is wrong")
	}
	if got := maximusTLSGroupLine("h3", tls.X25519MLKEM768); got != "MAXIMUS_USQUE_TLS_GROUP:h3:4588" {
		t.Fatalf("line = %q", got)
	}
}

// h2: a real TLS 1.3 handshake through the patched HTTP/2 dialer.
func maximusH2Group(t *testing.T, serverGroups []tls.CurveID) string {
	buf := captureTLSGroupLines(t)
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(204) }))
	srv.TLS = maximusServerConfig(t, serverGroups, "h2")
	srv.EnableHTTP2 = true
	srv.StartTLS()
	defer srv.Close()
	addr := srv.Listener.Addr().(*net.TCPAddr)
	client, err := newHTTP2Client(maximusClientConfig(t), addr, "https://localhost/")
	if err != nil {
		t.Fatal(err)
	}
	rsp, err := client.Get("https://localhost/")
	if err != nil {
		t.Fatal(err)
	}
	_ = rsp.Body.Close()
	return strings.TrimSpace(buf.String())
}

func TestMaximusH2NegotiatesHybrid(t *testing.T) {
	if got := maximusH2Group(t, nil); got != "MAXIMUS_USQUE_TLS_GROUP:h2:4588" {
		t.Fatalf("h2 report = %q, want X25519MLKEM768 (4588)", got)
	}
}

func TestMaximusH2FallsBackToX25519(t *testing.T) {
	if got := maximusH2Group(t, []tls.CurveID{tls.X25519}); got != "MAXIMUS_USQUE_TLS_GROUP:h2:29" {
		t.Fatalf("h2 report = %q, want X25519 (29)", got)
	}
}

// h3: a real QUIC handshake through the patched HTTP/3 path (the CONNECT-IP request itself then fails, which is fine).
func maximusH3Group(t *testing.T, serverGroups []tls.CurveID) string {
	buf := captureTLSGroupLines(t)
	ln, err := quic.ListenAddr("127.0.0.1:0", maximusServerConfig(t, serverGroups, http3.NextProtoH3), &quic.Config{EnableDatagrams: true})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept(context.Background())
			if err != nil {
				return
			}
			go func() { time.Sleep(300 * time.Millisecond); _ = c.CloseWithError(0, "test") }()
		}
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	tmpl := uritemplate.MustNew("https://localhost/.well-known/masque/ip/{target}/{ipproto}/")
	udp, tr, ip, _, _ := connectTunnelHTTP3(ctx, maximusClientConfig(t), &quic.Config{EnableDatagrams: true}, tmpl, http.Header{}, ln.Addr().(*net.UDPAddr))
	if ip != nil {
		_ = ip.Close()
	}
	if tr != nil {
		_ = tr.Close()
	}
	if udp != nil {
		_ = udp.Close()
	}
	return strings.TrimSpace(buf.String())
}

func TestMaximusH3NegotiatesHybrid(t *testing.T) {
	if got := maximusH3Group(t, nil); got != "MAXIMUS_USQUE_TLS_GROUP:h3:4588" {
		t.Fatalf("h3 report = %q, want X25519MLKEM768 (4588)", got)
	}
}

func TestMaximusH3FallsBackToX25519(t *testing.T) {
	if got := maximusH3Group(t, []tls.CurveID{tls.X25519}); got != "MAXIMUS_USQUE_TLS_GROUP:h3:29" {
		t.Fatalf("h3 report = %q, want X25519 (29)", got)
	}
}

// Backport of upstream fe515ae4d64d: the endpoint key pin fails closed when no certificate is sent.
func TestMaximusPinFailsClosedWithoutCertificate(t *testing.T) {
	key, cert := maximusCert(t)
	cfg, err := PrepareTlsConfig(key, &key.PublicKey, cert, "localhost", false)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.VerifyPeerCertificate == nil {
		t.Fatal("pinned config has no VerifyPeerCertificate")
	}
	if err := cfg.VerifyPeerCertificate(nil, nil); err == nil {
		t.Fatal("nil certificate list was accepted")
	}
	if err := cfg.VerifyPeerCertificate([][]byte{}, nil); err == nil {
		t.Fatal("empty certificate list was accepted")
	}
	if err := cfg.VerifyPeerCertificate(cert, nil); err != nil {
		t.Fatalf("pinned endpoint key was refused: %v", err)
	}
	_, other := maximusCert(t)
	if err := cfg.VerifyPeerCertificate(other, nil); err == nil {
		t.Fatal("a different endpoint key was accepted")
	}
}
