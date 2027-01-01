package main

import (
	_ "embed"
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
	injectedHTML := strings.Replace(
		indexHTML,
		"<head>",
		fmt.Sprintf(`<head><script>window.__MYM_DEFAULT_RELAY__ = %q;</script>`, defaultRelayURL),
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
			localApk := filepath.Join(filepath.Dir(exeDir), "MYM-PC-Remote-Support-v1.0.apk")
			if _, statErr := os.Stat(localApk); statErr == nil {
				w.Header().Set("Content-Disposition", `attachment; filename="MYM-PC-Remote-Support-v1.0.apk"`)
				w.Header().Set("Content-Type", "application/vnd.android.package-archive")
				http.ServeFile(w, r, localApk)
				return
			}
		}
		http.Redirect(w, r, defaultRelayURL+"/download/apk", http.StatusFound)
	})

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		log.Fatalf("Failed to start local UI server: %v", err)
	}
	addr := ln.Addr().String()
	url := "http://" + addr

	fmt.Println("===================================================")
	fmt.Println("  MYM-PC Remote Support — Windows PC Controller")
	fmt.Println("===================================================")
	fmt.Printf("  Local UI   : %s\n", url)
	fmt.Printf("  Relay Cloud: %s\n", defaultRelayURL)
	fmt.Println("  (ဤ Window ကို မပိတ်ပါနှင့် — ပိတ်ပါက ဆော့ဝဲလ်ရပ်သွားမည်)")
	fmt.Println("===================================================")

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
		// Prefer Edge or Chrome --app mode for a clean desktop app window
		candidates := []string{
			filepath.Join(os.Getenv("ProgramFiles(x86)"), "Microsoft", "Edge", "Application", "msedge.exe"),
			filepath.Join(os.Getenv("ProgramFiles"), "Microsoft", "Edge", "Application", "msedge.exe"),
			filepath.Join(os.Getenv("ProgramFiles"), "Google", "Chrome", "Application", "chrome.exe"),
			filepath.Join(os.Getenv("ProgramFiles(x86)"), "Google", "Chrome", "Application", "chrome.exe"),
		}
		for _, bin := range candidates {
			if bin != "" {
				if _, err := os.Stat(bin); err == nil {
					cmd := exec.Command(bin, "--app="+url, "--window-size=1280,820")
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
