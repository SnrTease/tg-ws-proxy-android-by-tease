package awgcore

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	connectip "github.com/Diniboy1123/connect-ip-go"
	"github.com/Diniboy1123/usque/api"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/yosida95/uritemplate/v3"
	"golang.org/x/crypto/curve25519"
	"golang.org/x/sys/unix"
)

const (
	masqueApiVersion = "v0a4471"
	masqueClientVer  = "a-6.35-4471"
	masqueConnectURI = "https://cloudflareaccess.com"
)

// Verified unblocked SNIs first (cloudflare-ech.com / cloudflare-dns.com / speed.cloudflare.com
// bypass Russian ISP/LTE SNI blocking of consumer-masque.cloudflareclient.com).
var masqueSNIs = []string{
	"cloudflare-ech.com",
	"cloudflare-dns.com",
	"speed.cloudflare.com",
	"consumer-masque.cloudflareclient.com",
}

var masqueEndpoints = []string{
	"162.159.198.1",
	"162.159.198.2",
	"162.159.197.1",
	"162.159.197.2",
}

type MasqueProfile struct {
	PrivateKey string `json:"privateKey"`
	AddressV4  string `json:"addressV4"`
	AddressV6  string `json:"addressV6"`
	Endpoint   string `json:"endpoint"`
	Port       int    `json:"port"`
	PeerPubKey string `json:"peerPubKey"`
}

func warpApiRequest(method, path string, body []byte, token string) ([]byte, error) {
	ips := buildWarpAPIIPs()
	var lastErr error
	for _, ip := range ips[:min(4, len(ips))] {
		for _, cutOff := range []int{4, 10, 0} {
			raw, err := net.DialTimeout("tcp", ip+":443", 4*time.Second)
			if err != nil {
				lastErr = err
				continue
			}
			var conn net.Conn = raw
			if cutOff > 0 {
				conn = &sniRecordSplitConn{Conn: raw, sni: warpAPIHost, cutOff: cutOff, delay: 30 * time.Millisecond}
			}
			tc := tls.Client(conn, &tls.Config{
				ServerName: warpAPIHost,
				RootCAs:    androidCertPool(),
			})
			_ = tc.SetDeadline(time.Now().Add(5 * time.Second))
			if err := tc.Handshake(); err != nil {
				_ = raw.Close()
				lastErr = err
				continue
			}
			auth := ""
			if token != "" {
				auth = "Authorization: Bearer " + token + "\r\n"
			}
			req := fmt.Sprintf(
				"%s %s HTTP/1.0\r\nHost: %s\r\nUser-Agent: WARP for Android\r\nCF-Client-Version: %s\r\nContent-Type: application/json; charset=UTF-8\r\n%sContent-Length: %d\r\nConnection: close\r\n\r\n",
				method, path, warpAPIHost, masqueClientVer, auth, len(body),
			)
			if _, err := tc.Write([]byte(req)); err != nil {
				_ = tc.Close()
				lastErr = err
				continue
			}
			if len(body) > 0 {
				if _, err := tc.Write(body); err != nil {
					_ = tc.Close()
					lastErr = err
					continue
				}
			}
			all, err := io.ReadAll(io.LimitReader(tc, 1024*1024))
			_ = tc.Close()
			if err != nil {
				lastErr = err
				continue
			}
			parts := bytes.SplitN(all, []byte("\r\n\r\n"), 2)
			if len(parts) < 2 {
				lastErr = fmt.Errorf("malformed HTTP response")
				continue
			}
			statusLine := strings.SplitN(string(parts[0]), "\r\n", 2)[0]
			fields := strings.Fields(statusLine)
			if len(fields) < 2 || !strings.HasPrefix(fields[1], "2") {
				lastErr = fmt.Errorf("HTTP %s", statusLine)
				continue
			}
			return parts[1], nil
		}
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("no WARP API endpoints available")
	}
	return nil, lastErr
}

// MasqueEnroll registers a free Cloudflare WARP account and enrolls an ECDSA P-256
// device key for MASQUE (HTTP/3 QUIC) mode. Uses sniRecordSplitConn to bypass Russian
// ISP/LTE SNI blocking on api.cloudflareclient.com.
func MasqueEnroll() (string, error) {
	var wgPriv, wgPub [32]byte
	if _, err := rand.Read(wgPriv[:]); err != nil {
		return "", err
	}
	wgPriv[0] &= 248
	wgPriv[31] &= 127
	wgPriv[31] |= 64
	curve25519.ScalarBaseMult(&wgPub, &wgPriv)

	regBody, _ := json.Marshal(map[string]any{
		"key":           base64.StdEncoding.EncodeToString(wgPub[:]),
		"tos":           time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		"model":         "Android",
		"serial_number": randomHex(8),
		"key_type":      "curve25519",
		"tun_type":      "wireguard",
		"locale":        "en_US",
	})
	regRespBytes, err := warpApiRequest("POST", "/"+masqueApiVersion+"/reg", regBody, "")
	if err != nil {
		return "", fmt.Errorf("warp reg: %w", err)
	}
	var regResp struct {
		ID    string `json:"id"`
		Token string `json:"token"`
	}
	if err := json.Unmarshal(regRespBytes, &regResp); err != nil || regResp.ID == "" || regResp.Token == "" {
		return "", fmt.Errorf("warp reg parse failed")
	}

	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return "", err
	}
	spki, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		return "", err
	}
	enrollBody, _ := json.Marshal(map[string]any{
		"key":      base64.StdEncoding.EncodeToString(spki),
		"key_type": "secp256r1",
		"tun_type": "masque",
	})
	enrollRespBytes, err := warpApiRequest("PATCH", "/"+masqueApiVersion+"/reg/"+regResp.ID, enrollBody, regResp.Token)
	if err != nil {
		return "", fmt.Errorf("masque enroll: %w", err)
	}

	var er struct {
		Config struct {
			Interface struct {
				Addresses struct {
					V4 string `json:"v4"`
					V6 string `json:"v6"`
				} `json:"addresses"`
			} `json:"interface"`
			Peers []struct {
				PublicKey string `json:"public_key"`
			} `json:"peers"`
		} `json:"config"`
	}
	if err := json.Unmarshal(enrollRespBytes, &er); err != nil {
		return "", fmt.Errorf("masque enroll parse: %w", err)
	}
	if er.Config.Interface.Addresses.V4 == "" {
		return "", fmt.Errorf("masque enroll missing IPv4 address")
	}
	privDer, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		return "", err
	}
	peerPub := ""
	if len(er.Config.Peers) > 0 {
		peerPub = er.Config.Peers[0].PublicKey
	}

	prof := MasqueProfile{
		PrivateKey: base64.StdEncoding.EncodeToString(privDer),
		AddressV4:  er.Config.Interface.Addresses.V4,
		AddressV6:  er.Config.Interface.Addresses.V6,
		Endpoint:   masqueEndpoints[0],
		Port:       443,
		PeerPubKey: peerPub,
	}
	out, _ := json.Marshal(prof)
	return string(out), nil
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	const hexChars = "0123456789abcdef"
	out := make([]byte, n*2)
	for i, v := range b {
		out[i*2] = hexChars[v>>4]
		out[i*2+1] = hexChars[v&0x0F]
	}
	return string(out)
}

func generateSelfSignedCert(priv *ecdsa.PrivateKey) ([][]byte, error) {
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "warp"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(365 * 24 * time.Hour),
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		return nil, err
	}
	return [][]byte{der}, nil
}

func parseOptionalEcPeerKey(raw string) *ecdsa.PublicKey {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil
	}
	if block, _ := pem.Decode([]byte(raw)); block != nil {
		if pk, err := x509.ParsePKIXPublicKey(block.Bytes); err == nil {
			if ec, ok := pk.(*ecdsa.PublicKey); ok {
				return ec
			}
		}
	}
	if der, err := base64.StdEncoding.DecodeString(raw); err == nil {
		if pk, err := x509.ParsePKIXPublicKey(der); err == nil {
			if ec, ok := pk.(*ecdsa.PublicKey); ok {
				return ec
			}
		}
	}
	return nil
}

type masqueRunner struct {
	cancel    context.CancelFunc
	tunFile   *os.File
	rxBytes   atomic.Int64
	txBytes   atomic.Int64
	connected atomic.Bool
	lastHs    atomic.Int64
	endpoint  atomic.Value // string
	closeOnce sync.Once
	mu        sync.Mutex
	curUdp    *net.UDPConn
	curTr     *http3.Transport
	curIp     *connectip.Conn
}

func (m *masqueRunner) closeCurrent() {
	m.mu.Lock()
	ip, tr, uc := m.curIp, m.curTr, m.curUdp
	m.curIp, m.curTr, m.curUdp = nil, nil, nil
	m.mu.Unlock()
	if ip != nil {
		_ = ip.Close()
	}
	if tr != nil {
		_ = tr.Close()
	}
	if uc != nil {
		_ = uc.Close()
	}
	m.connected.Store(false)
}

func (m *masqueRunner) stop() {
	m.closeOnce.Do(func() {
		m.cancel()
		m.closeCurrent()
		_ = m.tunFile.Close()
	})
}

var activeMasque *masqueRunner

// StartMasqueTunnel starts a Cloudflare WARP MASQUE (HTTP/3 QUIC) tunnel over the
// given Android VpnService TUN descriptor, rotating SNIs and Cloudflare endpoints
// automatically to bypass Russian ISP/LTE DPI blocks.
func StartMasqueTunnel(tunFd int32, profileJSON string, logger Logger) error {
	logInfo := func(msg string) {
		if logger != nil {
			logger.Log(1, msg)
		}
	}
	logErr := func(msg string) {
		if logger != nil {
			logger.Log(2, msg)
		}
	}

	var prof MasqueProfile
	if err := json.Unmarshal([]byte(profileJSON), &prof); err != nil {
		_ = syscall.Close(int(tunFd))
		return fmt.Errorf("bad masque profile: %w", err)
	}
	privDer, err := base64.StdEncoding.DecodeString(prof.PrivateKey)
	if err != nil {
		_ = syscall.Close(int(tunFd))
		return fmt.Errorf("bad masque key: %w", err)
	}
	priv, err := x509.ParseECPrivateKey(privDer)
	if err != nil {
		_ = syscall.Close(int(tunFd))
		return fmt.Errorf("parse masque key: %w", err)
	}
	cert, err := generateSelfSignedCert(priv)
	if err != nil {
		_ = syscall.Close(int(tunFd))
		return fmt.Errorf("gen cert: %w", err)
	}
	peerPub := parseOptionalEcPeerKey(prof.PeerPubKey)

	mu.Lock()
	if active != nil {
		active.Close()
		active = nil
	}
	if activeMasque != nil {
		activeMasque.stop()
		activeMasque = nil
	}
	mu.Unlock()

	fd := int(tunFd)
	if err := unix.SetNonblock(fd, true); err != nil {
		_ = syscall.Close(fd)
		return fmt.Errorf("setnonblock: %w", err)
	}
	tunFile := os.NewFile(uintptr(fd), "/dev/tun")

	ctx, cancel := context.WithCancel(context.Background())
	runner := &masqueRunner{cancel: cancel, tunFile: tunFile}
	runner.endpoint.Store(fmt.Sprintf("%s:%d", prof.Endpoint, prof.Port))

	mu.Lock()
	activeMasque = runner
	mu.Unlock()

	go runner.loop(ctx, priv, cert, peerPub, prof.Endpoint, prof.Port, logInfo, logErr)
	return nil
}

func (m *masqueRunner) loop(
	ctx context.Context,
	priv *ecdsa.PrivateKey,
	cert [][]byte,
	peerPub *ecdsa.PublicKey,
	firstIp string,
	port int,
	logInfo func(string),
	logErr func(string),
) {
	if port <= 0 {
		port = 443
	}
	var ips []string
	seen := map[string]bool{}
	for _, ip := range append([]string{firstIp}, masqueEndpoints...) {
		if ip != "" && !seen[ip] {
			seen[ip] = true
			ips = append(ips, ip)
		}
	}

	attempt := 0
	for {
		if ctx.Err() != nil {
			return
		}
		var (
			uc    *net.UDPConn
			tr    *http3.Transport
			ipCon *connectip.Conn
			used  string
		)
		connected := false
		for _, sni := range masqueSNIs {
			if ctx.Err() != nil {
				return
			}
			for _, ipStr := range ips {
				if ctx.Err() != nil {
					return
				}
				ip := net.ParseIP(ipStr)
				if ip == nil {
					continue
				}
				var tlsCfg *tls.Config
				if peerPub != nil {
					tlsCfg, _ = api.PrepareTlsConfig(priv, peerPub, cert, sni)
				} else {
					tlsCfg = &tls.Config{
						Certificates:       []tls.Certificate{{Certificate: cert, PrivateKey: priv}},
						ServerName:         sni,
						NextProtos:         []string{http3.NextProtoH3},
						InsecureSkipVerify: true,
					}
				}
				ep := &net.UDPAddr{IP: ip, Port: port}
				dialCtx, dialCancel := context.WithTimeout(ctx, 4500*time.Millisecond)
				qc := &quic.Config{
					EnableDatagrams:                true,
					InitialPacketSize:              1280,
					KeepAlivePeriod:                5 * time.Second,
					InitialStreamReceiveWindow:     4 * 1024 * 1024,
					MaxStreamReceiveWindow:         16 * 1024 * 1024,
					InitialConnectionReceiveWindow: 8 * 1024 * 1024,
					MaxConnectionReceiveWindow:     32 * 1024 * 1024,
				}
				u, t, ic, rsp, err := connectMasqueTuned(dialCtx, tlsCfg, qc, masqueConnectURI, ep)
				dialCancel()
				if err == nil && rsp != nil && rsp.StatusCode == 200 {
					uc, tr, ipCon = u, t, ic
					used = fmt.Sprintf("%s:%d (%s)", ipStr, port, sni)
					connected = true
					break
				}
				if ic != nil {
					_ = ic.Close()
				}
				if t != nil {
					_ = t.Close()
				}
				if u != nil {
					_ = u.Close()
				}
				logInfo(fmt.Sprintf("MASQUE connect %s:%d (%s) failed: %v", ipStr, port, sni, err))
			}
			if connected {
				break
			}
		}

		if !connected {
			attempt++
			if ctx.Err() != nil {
				return
			}
			wait := time.Duration(min(attempt, 5)) * time.Second
			logErr(fmt.Sprintf("MASQUE: all endpoints failed, retrying in %v", wait))
			select {
			case <-ctx.Done():
				return
			case <-time.After(wait):
			}
			continue
		}

		attempt = 0
		m.mu.Lock()
		m.curUdp, m.curTr, m.curIp = uc, tr, ipCon
		m.mu.Unlock()
		m.endpoint.Store(used)
		m.lastHs.Store(time.Now().Unix())
		m.connected.Store(true)
		logInfo("MASQUE H3 connected: " + used)

		errCh := make(chan error, 2)

		// TUN -> MASQUE
		go func() {
			buf := make([]byte, 2048)
			for {
				n, err := m.tunFile.Read(buf)
				if err != nil {
					errCh <- fmt.Errorf("tun read: %w", err)
					return
				}
				if n <= 0 {
					continue
				}
				m.txBytes.Add(int64(n))
				icmp, err := ipCon.WritePacket(buf[:n])
				if err != nil {
					if errors.As(err, new(*connectip.CloseError)) {
						errCh <- fmt.Errorf("masque write closed: %w", err)
						return
					}
					continue
				}
				if len(icmp) > 0 {
					_, _ = m.tunFile.Write(icmp)
				}
			}
		}()

		// MASQUE -> TUN
		go func() {
			buf := make([]byte, 2048)
			for {
				n, err := ipCon.ReadPacket(buf, true)
				if err != nil {
					if errors.As(err, new(*connectip.CloseError)) {
						errCh <- fmt.Errorf("masque read closed: %w", err)
						return
					}
					errCh <- fmt.Errorf("masque read: %w", err)
					return
				}
				if n <= 0 {
					continue
				}
				m.rxBytes.Add(int64(n))
				if _, err := m.tunFile.Write(buf[:n]); err != nil {
					errCh <- fmt.Errorf("tun write: %w", err)
					return
				}
			}
		}()

		err := <-errCh
		m.closeCurrent()
		if ctx.Err() != nil {
			return
		}
		logErr(fmt.Sprintf("MASQUE session lost (%v), reconnecting...", err))
		select {
		case <-ctx.Done():
			return
		case <-time.After(1 * time.Second):
		}
	}
}

// connectMasqueTuned mirrors api.ConnectTunnel but enlarges the UDP socket buffers
// (4 MB, well below Android's 16 MB rmem_max / 8 MB wmem_max) to prevent packet drops
// and sustain high throughput for videos/files over high-RTT links.
func connectMasqueTuned(
	ctx context.Context,
	tlsCfg *tls.Config,
	qc *quic.Config,
	connectUri string,
	endpoint *net.UDPAddr,
) (*net.UDPConn, *http3.Transport, *connectip.Conn, *http.Response, error) {
	network := "udp4"
	localIP := net.IPv4zero
	if endpoint.IP.To4() == nil {
		network = "udp6"
		localIP = net.IPv6zero
	}
	uc, err := net.ListenUDP(network, &net.UDPAddr{IP: localIP, Port: 0})
	if err != nil {
		return nil, nil, nil, nil, err
	}
	_ = uc.SetReadBuffer(4 * 1024 * 1024)
	_ = uc.SetWriteBuffer(4 * 1024 * 1024)

	qconn, err := quic.Dial(ctx, uc, endpoint, tlsCfg, qc)
	if err != nil {
		return uc, nil, nil, nil, err
	}
	tr := &http3.Transport{
		EnableDatagrams: true,
		AdditionalSettings: map[uint64]uint64{
			0x276: 1,
		},
		DisableCompression: true,
	}
	hconn := tr.NewClientConn(qconn)
	tmpl := uritemplate.MustNew(connectUri)
	headers := http.Header{"User-Agent": []string{""}}
	ipConn, rsp, err := connectip.Dial(ctx, hconn, tmpl, "cf-connect-ip", headers, true)
	if err != nil {
		_ = tr.Close()
		return uc, nil, nil, nil, err
	}
	return uc, tr, ipConn, rsp, nil
}

// GetActiveEndpoint returns the active endpoint label for UI/logs.
func GetActiveEndpoint() string {
	mu.Lock()
	mr := activeMasque
	mu.Unlock()
	if mr != nil {
		if v, ok := mr.endpoint.Load().(string); ok {
			return v
		}
	}
	return ""
}
