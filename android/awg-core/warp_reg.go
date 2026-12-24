package awgcore

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	warpAPIHost   = "api.cloudflareclient.com"
	warpAPIPath   = "/v0a4005/reg"
	warpClientVer = "a-6.30-4005"
	echDomain     = "cloudflare-ech.com"
)

type dohTarget struct {
	ip   string
	host string
	path string
}

var dohTargets = []dohTarget{
	{ip: "8.8.8.8", host: "dns.google", path: "/resolve"},
	{ip: "1.1.1.1", host: "cloudflare-dns.com", path: "/dns-query"},
	{ip: "8.8.4.4", host: "dns.google", path: "/resolve"},
	{ip: "1.0.0.1", host: "cloudflare-dns.com", path: "/dns-query"},
}

var fallbackWarpAPIIPs = []string{
	"188.114.96.1",
	"162.159.192.1",
	"104.16.192.82",
	"141.101.113.175",
	"162.159.137.105",
	"162.159.193.1",
	"162.159.143.174",
	"172.66.3.170",
}

var (
	certPoolOnce sync.Once
	certPool     *x509.CertPool
)

// androidCertPool loads system CA certificates including Android 14+ Conscrypt APEX certs.
func androidCertPool() *x509.CertPool {
	certPoolOnce.Do(func() {
		pool, err := x509.SystemCertPool()
		if err != nil || pool == nil {
			pool = x509.NewCertPool()
		}
		for _, dir := range []string{
			"/apex/com.android.conscrypt/cacerts",
			"/system/etc/security/cacerts",
		} {
			entries, err := os.ReadDir(dir)
			if err != nil {
				continue
			}
			for _, e := range entries {
				if e.IsDir() {
					continue
				}
				pem, err := os.ReadFile(filepath.Join(dir, e.Name()))
				if err == nil {
					pool.AppendCertsFromPEM(pem)
				}
			}
		}
		certPool = pool
	})
	return certPool
}

// sniRecordSplitConn splits the initial TLS ClientHello handshake record (0x16)
// into two valid TLS handshake records right inside the SNI hostname bytes,
// bypassing Russian ISP/LTE TSPU SNI inspection (verified live on OnePlus/Beeline).
type sniRecordSplitConn struct {
	net.Conn
	sni      string
	cutOff   int
	delay    time.Duration
	didSplit bool
}

func (c *sniRecordSplitConn) Write(b []byte) (int, error) {
	if c.didSplit || len(b) < 6 || b[0] != 0x16 {
		return c.Conn.Write(b)
	}
	c.didSplit = true
	ver1, ver2 := b[1], b[2]
	recLen := int(b[3])<<8 | int(b[4])
	if 5+recLen > len(b) {
		return c.Conn.Write(b)
	}
	payload := b[5 : 5+recLen]
	rest := b[5+recLen:]

	idx := bytes.Index(payload, []byte(c.sni))
	if idx < 0 {
		return c.Conn.Write(b)
	}
	cut := idx + c.cutOff
	if cut <= 0 || cut >= len(payload) {
		cut = idx + len(c.sni)/2
	}

	parts := [][]byte{payload[:cut], payload[cut:]}
	for i, part := range parts {
		frame := make([]byte, 5+len(part))
		frame[0] = 0x16
		frame[1] = ver1
		frame[2] = ver2
		frame[3] = byte(len(part) >> 8)
		frame[4] = byte(len(part))
		copy(frame[5:], part)
		if _, err := c.Conn.Write(frame); err != nil {
			return 0, err
		}
		if i == 0 && c.delay > 0 {
			time.Sleep(c.delay)
		}
	}
	if len(rest) > 0 {
		if _, err := c.Conn.Write(rest); err != nil {
			return 0, err
		}
	}
	return len(b), nil
}

type dohResponse struct {
	Answer []struct {
		Type int    `json:"type"`
		Data string `json:"data"`
	} `json:"Answer"`
}

func dohQuery(name string, qtype string) (*dohResponse, error) {
	pool := androidCertPool()
	var lastErr error
	for _, ep := range dohTargets {
		raw, err := net.DialTimeout("tcp", ep.ip+":443", 3*time.Second)
		if err != nil {
			lastErr = err
			continue
		}
		tc := tls.Client(raw, &tls.Config{
			ServerName: ep.host,
			RootCAs:    pool,
		})
		_ = tc.SetDeadline(time.Now().Add(3 * time.Second))
		if err := tc.Handshake(); err != nil {
			_ = raw.Close()
			lastErr = err
			continue
		}
		req := fmt.Sprintf(
			"GET %s?name=%s&type=%s HTTP/1.0\r\nHost: %s\r\nAccept: application/dns-json\r\nConnection: close\r\n\r\n",
			ep.path, name, qtype, ep.host,
		)
		if _, err := tc.Write([]byte(req)); err != nil {
			_ = tc.Close()
			lastErr = err
			continue
		}
		data, err := io.ReadAll(io.LimitReader(tc, 64*1024))
		_ = tc.Close()
		if err != nil {
			lastErr = err
			continue
		}
		parts := bytes.SplitN(data, []byte("\r\n\r\n"), 2)
		if len(parts) < 2 {
			lastErr = fmt.Errorf("malformed DoH response from %s", ep.ip)
			continue
		}
		var parsed dohResponse
		if err := json.Unmarshal(parts[1], &parsed); err != nil {
			lastErr = err
			continue
		}
		if len(parsed.Answer) > 0 {
			return &parsed, nil
		}
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("empty DoH answer for %s/%s", name, qtype)
	}
	return nil, lastErr
}

func fetchEchConfig() ([]byte, error) {
	resp, err := dohQuery(echDomain, "HTTPS")
	if err != nil {
		return nil, err
	}
	for _, ans := range resp.Answer {
		if ans.Type != 65 {
			continue
		}
		for _, tok := range strings.Fields(ans.Data) {
			if strings.HasPrefix(tok, "ech=") {
				b, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(tok, "ech="))
				if err == nil && len(b) > 0 {
					return b, nil
				}
			}
		}
	}
	return nil, fmt.Errorf("no ECH config for %s", echDomain)
}

func buildWarpAPIIPs() []string {
	seen := make(map[string]bool)
	var out []string
	add := func(ip string) {
		ip = strings.TrimSpace(ip)
		if net.ParseIP(ip) == nil || strings.Contains(ip, ":") || seen[ip] {
			return
		}
		seen[ip] = true
		out = append(out, ip)
	}
	for _, ip := range fallbackWarpAPIIPs {
		add(ip)
	}
	if resp, err := dohQuery(warpAPIHost, "A"); err == nil {
		for _, ans := range resp.Answer {
			if ans.Type == 1 {
				add(ans.Data)
			}
		}
	}
	return out
}

func postRegSingle(ip string, payload []byte, ech []byte, cutOff int, delay time.Duration, timeout time.Duration) (string, error) {
	raw, err := net.DialTimeout("tcp", ip+":443", timeout)
	if err != nil {
		return "", err
	}
	var conn net.Conn = raw
	if cutOff > 0 {
		conn = &sniRecordSplitConn{Conn: raw, sni: warpAPIHost, cutOff: cutOff, delay: delay}
	}
	cfg := &tls.Config{
		ServerName: warpAPIHost,
		RootCAs:    androidCertPool(),
	}
	if len(ech) > 0 {
		cfg.MinVersion = tls.VersionTLS13
		cfg.EncryptedClientHelloConfigList = ech
	}
	tc := tls.Client(conn, cfg)
	_ = tc.SetDeadline(time.Now().Add(timeout))
	if err := tc.Handshake(); err != nil {
		_ = raw.Close()
		return "", err
	}
	req := fmt.Sprintf(
		"POST %s HTTP/1.0\r\nHost: %s\r\nContent-Type: application/json\r\nCF-Client-Version: %s\r\nUser-Agent: okhttp/3.12.1\r\nContent-Length: %d\r\nConnection: close\r\n\r\n",
		warpAPIPath, warpAPIHost, warpClientVer, len(payload),
	)
	if _, err := tc.Write([]byte(req)); err != nil {
		_ = tc.Close()
		return "", err
	}
	if _, err := tc.Write(payload); err != nil {
		_ = tc.Close()
		return "", err
	}
	resp, err := io.ReadAll(io.LimitReader(tc, 1024*1024))
	_ = tc.Close()
	if err != nil {
		return "", err
	}
	parts := bytes.SplitN(resp, []byte("\r\n\r\n"), 2)
	if len(parts) < 2 {
		return "", fmt.Errorf("malformed HTTP response")
	}
	statusLine := strings.SplitN(string(parts[0]), "\r\n", 2)[0]
	fields := strings.Fields(statusLine)
	if len(fields) < 2 || !strings.HasPrefix(fields[1], "2") {
		return "", fmt.Errorf("HTTP %s", statusLine)
	}
	return string(parts[1]), nil
}

func probeTLS(ip, sni string) string {
	raw, err := net.DialTimeout("tcp", ip+":443", 2500*time.Millisecond)
	if err != nil {
		return "tcp_err"
	}
	tc := tls.Client(raw, &tls.Config{ServerName: sni, RootCAs: androidCertPool()})
	_ = tc.SetDeadline(time.Now().Add(2500 * time.Millisecond))
	err = tc.Handshake()
	_ = raw.Close()
	if err != nil {
		return "tls_timeout"
	}
	return "ok"
}

func shortErr(err error) string {
	s := err.Error()
	if strings.Contains(s, "i/o timeout") {
		if strings.Contains(s, "dial ") {
			return "dial_timeout"
		}
		return "tls_timeout"
	}
	if strings.Contains(s, "reset by peer") {
		return "rst"
	}
	if len(s) > 40 {
		return s[:40]
	}
	return s
}

type regCandidate struct {
	label  string
	ip     string
	ech    []byte
	cutOff int
	delay  time.Duration
}

// WarpPostReg posts a WARP registration JSON payload to api.cloudflareclient.com,
// prioritizing 2-record TLS ClientHello splitting right inside the SNI hostname
// (verified live against Beeline TSPU), with fallback to alternate offsets, ECH, and direct TLS.
func WarpPostReg(payloadJSON string) (string, error) {
	payload := []byte(payloadJSON)
	ips := buildWarpAPIIPs()

	var cands []regCandidate
	// Priority 1: Split TLS ClientHello record at byte +4 ("api." | "cloudflareclient.com").
	for _, ip := range ips[:min(4, len(ips))] {
		cands = append(cands, regCandidate{
			label:  "recsni4@" + ip,
			ip:     ip,
			cutOff: 4,
			delay:  30 * time.Millisecond,
		})
	}
	// Priority 2: Split inside "cloudflareclient" (+10) across top subnets.
	for _, ip := range ips[:min(3, len(ips))] {
		cands = append(cands, regCandidate{
			label:  "recsni10@" + ip,
			ip:     ip,
			cutOff: 10,
			delay:  30 * time.Millisecond,
		})
	}
	// Priority 3: Try direct TLS across first 2 subnets.
	for _, ip := range ips[:min(2, len(ips))] {
		cands = append(cands, regCandidate{label: "direct@" + ip, ip: ip})
	}

	if body, err, errs := runRegRace(cands, payload); err == nil {
		return body, nil
	} else {
		// Priority 4: Fetch ECH only if SNI record split didn't succeed.
		ech, _ := fetchEchConfig()
		if len(ech) > 0 {
			var echCands []regCandidate
			for _, ip := range ips[:min(2, len(ips))] {
				echCands = append(echCands, regCandidate{label: "ech@" + ip, ip: ip, ech: ech})
			}
			if body, err2, errs2 := runRegRace(echCands, payload); err2 == nil {
				return body, nil
			} else {
				errs = append(errs, errs2...)
			}
		}
		cfDns := probeTLS("1.1.1.1", "cloudflare-dns.com")
		gDns := probeTLS("8.8.8.8", "dns.google")
		return "", fmt.Errorf("WARP reg failed (1.1.1.1=%s, 8.8.8.8=%s, ech=%v): %s",
			cfDns, gDns, len(ech) > 0, strings.Join(errs, ", "))
	}
}

func runRegRace(cands []regCandidate, payload []byte) (string, error, []string) {
	type result struct {
		body string
		err  error
		lbl  string
	}
	const maxParallel = 4
	sem := make(chan struct{}, maxParallel)
	resCh := make(chan result, len(cands))
	done := make(chan struct{})
	var closeOnce sync.Once

	for _, cand := range cands {
		cand := cand
		go func() {
			select {
			case sem <- struct{}{}:
			case <-done:
				return
			}
			defer func() { <-sem }()
			select {
			case <-done:
				return
			default:
			}
			body, err := postRegSingle(cand.ip, payload, cand.ech, cand.cutOff, cand.delay, 4*time.Second)
			select {
			case resCh <- result{body: body, err: err, lbl: cand.label}:
			case <-done:
			}
		}()
	}

	var errs []string
	for i := 0; i < len(cands); i++ {
		r := <-resCh
		if r.err == nil {
			closeOnce.Do(func() { close(done) })
			return r.body, nil, nil
		}
		errs = append(errs, r.lbl+"="+shortErr(r.err))
	}
	closeOnce.Do(func() { close(done) })
	return "", fmt.Errorf("all failed"), errs
}
