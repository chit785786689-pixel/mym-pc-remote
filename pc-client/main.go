package main

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

const defaultRelayURL = "https://mym-pc-remote-854425412677.asia-east1.run.app"

//go:embed ui/index.html
var indexHTML string

func main() {
	initNativePlatform()
	host := newPCHost()

	injectedHTML := strings.Replace(
		indexHTML,
		"<head>",
		fmt.Sprintf(`<head><script>window.__MYM_DEFAULT_RELAY__ = %q; window.__MYM_NATIVE_HOST__ = true;</script>`, defaultRelayURL),
		1,
	)

	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" && r.URL.Path != "/index.html" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache")
		_, _ = w.Write([]byte(injectedHTML))
	})

	mux.HandleFunc("/download/apk", func(w http.ResponseWriter, r *http.Request) {
		exeDir, err := os.Executable()
		if err == nil {
			localApk := filepath.Join(filepath.Dir(exeDir), "MYM-PC-Remote-Support-v2.0.apk")
			if _, statErr := os.Stat(localApk); statErr == nil {
				w.Header().Set("Content-Disposition", `attachment; filename="MYM-PC-Remote-Support-v2.0.apk"`)
				w.Header().Set("Content-Type", "application/vnd.android.package-archive")
				http.ServeFile(w, r, localApk)
				return
			}
		}
		http.Redirect(w, r, defaultRelayURL+"/download/apk", http.StatusFound)
	})

	// Local Native PC Host APIs (127.0.0.1 only)
	mux.HandleFunc("/api/host/status", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(host.Snapshot())
	})

	mux.HandleFunc("/api/host/start", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			RelayURL        string `json:"relayUrl"`
			RequireApproval bool   `json:"requireApproval"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		host.Start(body.RelayURL, body.RequireApproval)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(host.Snapshot())
	})

	mux.HandleFunc("/api/host/stop", func(w http.ResponseWriter, r *http.Request) {
		host.Stop()
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(host.Snapshot())
	})

	mux.HandleFunc("/api/host/new-pin", func(w http.ResponseWriter, r *http.Request) {
		host.RegeneratePin()
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(host.Snapshot())
	})

	mux.HandleFunc("/api/host/settings", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			RequireApproval bool `json:"requireApproval"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		host.SetRequireApproval(body.RequireApproval)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(host.Snapshot())
	})

	mux.HandleFunc("/api/host/approve", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Accepted bool `json:"accepted"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		host.Approve(body.Accepted)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(host.Snapshot())
	})

	mux.HandleFunc("/api/host/send-file", func(w http.ResponseWriter, r *http.Request) {
		if err := r.ParseMultipartForm(64 << 20); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		file, hdr, err := r.FormFile("file")
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		defer file.Close()
		if err := host.SendStreamToController(hdr.Filename, hdr.Size, file); err != nil {
			http.Error(w, err.Error(), http.StatusConflict)
			return
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"ok":true}`))
	})

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		log.Fatalf("Failed to start local UI server: %v", err)
	}
	url := "http://" + ln.Addr().String()

	fmt.Println("=========================================================")
	fmt.Println("  MYM-PC Remote Support v2.0 — Phone & PC-to-PC Controller")
	fmt.Println("=========================================================")
	fmt.Printf("  Local UI   : %s\n", url)
	fmt.Printf("  Relay Cloud: %s\n", defaultRelayURL)
	fmt.Println("  Features   : PC <-> Phone | PC <-> PC | File/Photo/Video")
	fmt.Println("  (ဤ Window ကို မပိတ်ပါနှင့် — ပိတ်ပါက ဆော့ဝဲလ်ရပ်သွားမည်)")
	fmt.Println("=========================================================")

	go func() {
		time.Sleep(250 * time.Millisecond)
		openAppWindow(url)
	}()

	srv := &http.Server{Handler: mux}
	if err := srv.Serve(ln); err != nil {
		log.Fatalf("Server stopped: %v", err)
	}
}

func openAppWindow(url string) {
	if runtime.GOOS == "windows" {
		candidates := []string{
			filepath.Join(os.Getenv("ProgramFiles(x86)"), "Microsoft", "Edge", "Application", "msedge.exe"),
			filepath.Join(os.Getenv("ProgramFiles"), "Microsoft", "Edge", "Application", "msedge.exe"),
			filepath.Join(os.Getenv("ProgramFiles"), "Google", "Chrome", "Application", "chrome.exe"),
			filepath.Join(os.Getenv("ProgramFiles(x86)"), "Google", "Chrome", "Application", "chrome.exe"),
		}
		for _, bin := range candidates {
			if bin != "" {
				if _, err := os.Stat(bin); err == nil {
					cmd := exec.Command(bin, "--app="+url, "--window-size=1320,840")
					if err := cmd.Start(); err == nil {
						return
					}
				}
			}
		}
		_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
		return
	}
	if runtime.GOOS == "darwin" {
		_ = exec.Command("open", url).Start()
		return
	}
	_ = exec.Command("xdg-open", url).Start()
}
