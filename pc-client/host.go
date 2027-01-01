package main

import (
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"mime"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	pcChunkSize   = 131072 // 128 KB
	pcMaxInFlight = 4
)

type fileEntry struct {
	Name  string `json:"name"`
	Path  string `json:"path"`
	IsDir bool   `json:"isDir"`
	Size  int64  `json:"size"`
}

type hostStatusSnapshot struct {
	Running         bool   `json:"running"`
	Online          bool   `json:"online"`
	SessionActive   bool   `json:"sessionActive"`
	DeviceID        string `json:"deviceId"`
	Pin             string `json:"pin"`
	RequireApproval bool   `json:"requireApproval"`
	Status          string `json:"status"`
	ActiveTech      string `json:"activeTech"`
	PendingTech     string `json:"pendingTech"`
	SaveDir         string `json:"saveDir"`
}

type incomingDiskTransfer struct {
	id             string
	name           string
	totalSize      int64
	totalChunks    int
	receivedChunks int
	file           *os.File
	savedPath      string
}

type outgoingDiskTransfer struct {
	id       string
	acceptCh chan struct{}
	ackSem   chan struct{}
	cancelCh chan struct{}
}

type pcHost struct {
	mu              sync.Mutex
	running         bool
	online          bool
	sessionActive   bool
	deviceID        string
	pin             string
	requireApproval bool
	relayURL        string
	status          string
	activeTech      string
	pendingTech     string
	saveDir         string

	streamQuality int
	streamFPS     int
	streamScale   float64

	ws       *wsClient
	stopCh   chan struct{}
	incoming map[string]*incomingDiskTransfer
	outgoing map[string]*outgoingDiskTransfer
}

func newPCHost() *pcHost {
	home, _ := os.UserHomeDir()
	saveDir := filepath.Join(home, "Downloads", "MYM-PC-Remote")
	_ = os.MkdirAll(saveDir, 0o755)
	return &pcHost{
		deviceID:        randomDigits(9),
		pin:             randomDigits(6),
		requireApproval: true,
		relayURL:        defaultRelayURL,
		status:          "ရပ်ထားပါသည် (Ready to Start)",
		saveDir:         saveDir,
		streamQuality:   58,
		streamFPS:       8,
		streamScale:     0.65,
		incoming:        make(map[string]*incomingDiskTransfer),
		outgoing:        make(map[string]*outgoingDiskTransfer),
	}
}

func randomDigits(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	var sb strings.Builder
	for i := 0; i < n; i++ {
		if i == 0 {
			sb.WriteByte('1' + b[i]%9)
		} else {
			sb.WriteByte('0' + b[i]%10)
		}
	}
	return sb.String()
}

func (h *pcHost) Snapshot() hostStatusSnapshot {
	h.mu.Lock()
	defer h.mu.Unlock()
	return hostStatusSnapshot{
		Running:         h.running,
		Online:          h.online,
		SessionActive:   h.sessionActive,
		DeviceID:        h.deviceID,
		Pin:             h.pin,
		RequireApproval: h.requireApproval,
		Status:          h.status,
		ActiveTech:      h.activeTech,
		PendingTech:     h.pendingTech,
		SaveDir:         h.saveDir,
	}
}

func (h *pcHost) RegeneratePin() string {
	h.mu.Lock()
	h.pin = randomDigits(6)
	pin := h.pin
	req := h.requireApproval
	ws := h.ws
	h.mu.Unlock()
	if ws != nil {
		h.sendJSON(ws, map[string]any{
			"type":            "update_pin",
			"pin":             pin,
			"requireApproval": req,
		})
	}
	return pin
}

func (h *pcHost) SetRequireApproval(req bool) {
	h.mu.Lock()
	h.requireApproval = req
	pin := h.pin
	ws := h.ws
	h.mu.Unlock()
	if ws != nil {
		h.sendJSON(ws, map[string]any{
			"type":            "update_pin",
			"pin":             pin,
			"requireApproval": req,
		})
	}
}

func (h *pcHost) Start(relayURL string, requireApproval bool) {
	h.mu.Lock()
	if h.running {
		h.mu.Unlock()
		return
	}
	if strings.TrimSpace(relayURL) != "" {
		h.relayURL = strings.TrimRight(strings.TrimSpace(relayURL), "/")
	}
	h.requireApproval = requireApproval
	h.running = true
	h.status = "Relay Server သို့ ချိတ်ဆက်နေသည်..."
	h.stopCh = make(chan struct{})
	stopCh := h.stopCh
	h.mu.Unlock()

	go h.runLoop(stopCh)
	go h.captureLoop(stopCh)
}

func (h *pcHost) Stop() {
	h.mu.Lock()
	if !h.running {
		h.mu.Unlock()
		return
	}
	h.running = false
	h.online = false
	h.sessionActive = false
	h.activeTech = ""
	h.pendingTech = ""
	h.status = "ရပ်ထားပါသည် (Stopped)"
	stopCh := h.stopCh
	ws := h.ws
	h.ws = nil
	h.cancelAllTransfersLocked()
	h.mu.Unlock()

	if stopCh != nil {
		close(stopCh)
	}
	if ws != nil {
		h.sendJSON(ws, map[string]any{"type": "end_session"})
		ws.Close()
	}
}

func (h *pcHost) Approve(accepted bool) {
	h.mu.Lock()
	ws := h.ws
	tech := h.pendingTech
	h.pendingTech = ""
	if accepted {
		h.sessionActive = true
		if tech == "" {
			tech = "Remote PC"
		}
		h.activeTech = tech
		h.status = "LIVE — " + tech + " ချိတ်ဆက်ထားသည်"
	} else {
		h.sessionActive = false
		h.activeTech = ""
		h.status = "အဆင်သင့်ဖြစ်ပါပြီ (PC စောင့်ဆိုင်းနေသည်)"
	}
	h.mu.Unlock()

	if ws != nil {
		h.sendJSON(ws, map[string]any{
			"type":     "approval_response",
			"accepted": accepted,
		})
	}
}

func (h *pcHost) runLoop(stopCh chan struct{}) {
	delay := 2 * time.Second
	for {
		select {
		case <-stopCh:
			return
		default:
		}

		h.mu.Lock()
		base := h.relayURL
		h.status = "Relay Server သို့ ချိတ်ဆက်နေသည်..."
		h.mu.Unlock()

		wsURL := strings.Replace(base, "https://", "wss://", 1)
		wsURL = strings.Replace(wsURL, "http://", "ws://", 1) + "/ws?role=device"

		ws, err := dialWS(wsURL)
		if err != nil {
			h.mu.Lock()
			h.online = false
			h.status = "ပြန်လည်ချိတ်ဆက်နေသည်: " + err.Error()
			h.mu.Unlock()
			select {
			case <-stopCh:
				return
			case <-time.After(delay):
				if delay < 10*time.Second {
					delay += 2 * time.Second
				}
				continue
			}
		}

		delay = 2 * time.Second
		h.mu.Lock()
		h.ws = ws
		h.online = true
		h.status = "အဆင်သင့်ဖြစ်ပါပြီ (တစ်ဖက် PC စောင့်ဆိုင်းနေသည်)"
		devID := h.deviceID
		pin := h.pin
		reqApp := h.requireApproval
		h.mu.Unlock()

		hostName, _ := os.Hostname()
		if hostName == "" {
			hostName = "Windows PC"
		}
		sw, sh := getNativeScreenSize()
		h.sendJSON(ws, map[string]any{
			"type":                 "register",
			"deviceType":           "pc",
			"deviceId":             devID,
			"pin":                  pin,
			"requireApproval":      reqApp,
			"deviceName":           hostName,
			"osVersion":            strings.ToUpper(runtime.GOOS) + " (" + runtime.GOARCH + ")",
			"screenWidth":          sw,
			"screenHeight":         sh,
			"projectionActive":     true,
			"canControlInput":      true,
			"canBrowseFiles":       true,
			"supportsFileTransfer": true,
		})

		pingDone := make(chan struct{})
		go func(c *wsClient) {
			t := time.NewTicker(20 * time.Second)
			defer t.Stop()
			for {
				select {
				case <-pingDone:
					return
				case <-stopCh:
					return
				case <-t.C:
					_ = c.WritePing()
				}
			}
		}(ws)

		for {
			op, payload, rerr := ws.ReadMessage()
			if rerr != nil {
				break
			}
			if op == wsOpBinary {
				h.handleBinaryChunk(ws, payload)
			} else if op == wsOpText {
				h.handleMessage(ws, payload)
			}
		}

		close(pingDone)
		ws.Close()

		h.mu.Lock()
		if h.ws == ws {
			h.ws = nil
		}
		h.online = false
		h.sessionActive = false
		h.activeTech = ""
		h.pendingTech = ""
		h.cancelAllTransfersLocked()
		running := h.running
		if running {
			h.status = "အင်တာနက် ပြန်လည်ချိတ်ဆက်နေသည်..."
		}
		h.mu.Unlock()

		if !running {
			return
		}
		select {
		case <-stopCh:
			return
		case <-time.After(3 * time.Second):
		}
	}
}

func (h *pcHost) captureLoop(stopCh chan struct{}) {
	for {
		h.mu.Lock()
		active := h.sessionActive
		ws := h.ws
		fps := h.streamFPS
		qual := h.streamQuality
		scale := h.streamScale
		h.mu.Unlock()

		if fps < 2 {
			fps = 2
		}
		if fps > 15 {
			fps = 15
		}
		interval := time.Duration(1000/fps) * time.Millisecond

		if active && ws != nil {
			frame, _, _, err := captureScreenJPEG(scale, qual)
			if err == nil && len(frame) > 1 {
				_ = ws.WriteBinary(frame)
			}
		}

		select {
		case <-stopCh:
			return
		case <-time.After(interval):
		}
	}
}

func (h *pcHost) handleMessage(ws *wsClient, payload []byte) {
	var msg map[string]any
	if err := json.Unmarshal(payload, &msg); err != nil {
		return
	}
	t, _ := msg["type"].(string)

	switch t {
	case "control_request":
		tech, _ := msg["technicianName"].(string)
		if tech == "" {
			tech = "Remote PC"
		}
		h.mu.Lock()
		h.pendingTech = tech
		h.status = tech + " မှ ချိတ်ဆက်ခွင့် တောင်းဆိုနေသည်!"
		h.mu.Unlock()
		return

	case "session_started":
		tech, _ := msg["technicianName"].(string)
		if tech == "" {
			tech = "Remote PC"
		}
		h.mu.Lock()
		h.pendingTech = ""
		h.sessionActive = true
		h.activeTech = tech
		h.status = "LIVE — " + tech + " ချိတ်ဆက်ထားသည်"
		h.mu.Unlock()
		return

	case "session_ended":
		h.mu.Lock()
		h.sessionActive = false
		h.activeTech = ""
		h.pendingTech = ""
		h.cancelAllTransfersLocked()
		h.status = "အဆင်သင့်ဖြစ်ပါပြီ (တစ်ဖက် PC ဖြတ်တောက်သွားပါသည်)"
		h.mu.Unlock()
		return
	}

	h.mu.Lock()
	active := h.sessionActive
	h.mu.Unlock()
	if !active {
		return
	}

	switch t {
	case "mouse_move":
		nativeMouseMove(asFloat(msg["x"]), asFloat(msg["y"]))
	case "mouse_down":
		btn, _ := msg["button"].(string)
		nativeMouseDown(asFloat(msg["x"]), asFloat(msg["y"]), btn)
	case "mouse_up":
		btn, _ := msg["button"].(string)
		nativeMouseUp(asFloat(msg["x"]), asFloat(msg["y"]), btn)
	case "mouse_wheel":
		nativeMouseWheel(asFloat(msg["x"]), asFloat(msg["y"]), int(asFloat(msg["deltaY"])))
	case "key_event":
		key, _ := msg["key"].(string)
		nativeKeyEvent(key, asBool(msg["ctrl"]), asBool(msg["alt"]), asBool(msg["shift"]), asBool(msg["meta"]))
	case "key_combo":
		combo, _ := msg["combo"].(string)
		nativeKeyCombo(combo)
	case "type_text":
		txt, _ := msg["text"].(string)
		nativeTypeText(txt)
	case "clipboard_set":
		txt, _ := msg["text"].(string)
		nativeSetClipboard(txt)
	case "clipboard_get":
		h.sendJSON(ws, map[string]any{"type": "clipboard_data", "text": nativeGetClipboard()})
	case "set_stream_config":
		h.mu.Lock()
		if q := int(asFloat(msg["quality"])); q >= 25 && q <= 90 {
			h.streamQuality = q
		}
		if f := int(asFloat(msg["fps"])); f >= 2 && f <= 15 {
			h.streamFPS = f
		}
		if sc := asFloat(msg["scale"]); sc >= 0.30 && sc <= 1.0 {
			h.streamScale = sc
		}
		h.mu.Unlock()
	case "request_frame":
		h.mu.Lock()
		qual, scale := h.streamQuality, h.streamScale
		h.mu.Unlock()
		if frame, _, _, err := captureScreenJPEG(scale, qual); err == nil {
			_ = ws.WriteBinary(frame)
		}
	case "latency_ping":
		h.sendJSON(ws, map[string]any{"type": "latency_pong", "ts": msg["ts"]})
	case "get_device_info":
		hostName, _ := os.Hostname()
		sw, sh := getNativeScreenSize()
		h.sendJSON(ws, map[string]any{
			"type":         "device_info",
			"model":        hostName + " (Windows PC)",
			"osVersion":    strings.ToUpper(runtime.GOOS) + " " + runtime.GOARCH,
			"cpu":          fmt.Sprintf("%d CPU Cores", runtime.NumCPU()),
			"network":      "Online",
			"screenWidth":  sw,
			"screenHeight": sh,
		})
	case "file_list_request":
		reqPath, _ := msg["path"].(string)
		h.handleFileList(ws, reqPath)
	case "file_pull_request":
		filePath, _ := msg["path"].(string)
		go h.sendDiskFile(ws, filePath)
	case "file_offer":
		h.handleFileOffer(ws, msg)
	case "file_accept":
		tid, _ := msg["transferId"].(string)
		h.mu.Lock()
		out := h.outgoing[tid]
		h.mu.Unlock()
		if out != nil {
			select {
			case out.acceptCh <- struct{}{}:
			default:
			}
		}
	case "file_chunk_ack":
		tid, _ := msg["transferId"].(string)
		h.mu.Lock()
		out := h.outgoing[tid]
		h.mu.Unlock()
		if out != nil {
			select {
			case <-out.ackSem:
			default:
			}
		}
	case "file_complete":
		tid, _ := msg["transferId"].(string)
		h.finalizeIncoming(ws, tid)
	case "file_cancel":
		tid, _ := msg["transferId"].(string)
		h.cancelTransfer(tid)
	}
}

func (h *pcHost) handleFileList(ws *wsClient, reqPath string) {
	home, _ := os.UserHomeDir()
	var target string
	switch strings.ToUpper(strings.TrimSpace(reqPath)) {
	case "", "DRIVES":
		h.sendJSON(ws, map[string]any{
			"type":    "file_list_response",
			"path":    "My Computer (Drives)",
			"parent":  "",
			"entries": nativeListRoots(),
		})
		return
	case "DESKTOP":
		target = filepath.Join(home, "Desktop")
	case "DOWNLOADS":
		target = filepath.Join(home, "Downloads")
	case "PICTURES":
		target = filepath.Join(home, "Pictures")
	case "VIDEOS":
		target = filepath.Join(home, "Videos")
	case "DOCUMENTS":
		target = filepath.Join(home, "Documents")
	default:
		target = filepath.Clean(reqPath)
	}

	dirEntries, err := os.ReadDir(target)
	if err != nil {
		h.sendJSON(ws, map[string]any{"type": "toast", "message": "Folder ဖွင့်၍မရပါ: " + err.Error()})
		return
	}

	entries := make([]fileEntry, 0, len(dirEntries))
	for _, de := range dirEntries {
		info, err := de.Info()
		if err != nil {
			continue
		}
		entries = append(entries, fileEntry{
			Name:  de.Name(),
			Path:  filepath.Join(target, de.Name()),
			IsDir: de.IsDir(),
			Size:  info.Size(),
		})
	}
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].IsDir != entries[j].IsDir {
			return entries[i].IsDir
		}
		return strings.ToLower(entries[i].Name) < strings.ToLower(entries[j].Name)
	})

	parent := filepath.Dir(target)
	if parent == target {
		parent = "DRIVES"
	}
	h.sendJSON(ws, map[string]any{
		"type":    "file_list_response",
		"path":    target,
		"parent":  parent,
		"entries": entries,
	})
}

func (h *pcHost) handleFileOffer(ws *wsClient, msg map[string]any) {
	tid, _ := msg["transferId"].(string)
	rawName, _ := msg["name"].(string)
	name := filepath.Base(strings.ReplaceAll(rawName, "\\", "/"))
	if name == "" || name == "." || name == ".." {
		name = fmt.Sprintf("file_%d", time.Now().Unix())
	}
	totalChunks := int(asFloat(msg["totalChunks"]))
	if totalChunks < 1 {
		totalChunks = 1
	}

	_ = os.MkdirAll(h.saveDir, 0o755)
	destPath := filepath.Join(h.saveDir, name)
	if _, err := os.Stat(destPath); err == nil {
		ext := filepath.Ext(name)
		base := strings.TrimSuffix(name, ext)
		destPath = filepath.Join(h.saveDir, fmt.Sprintf("%s_%d%s", base, time.Now().Unix(), ext))
	}

	f, err := os.Create(destPath)
	if err != nil {
		h.sendJSON(ws, map[string]any{"type": "file_cancel", "transferId": tid, "reason": err.Error()})
		return
	}

	h.mu.Lock()
	h.incoming[tid] = &incomingDiskTransfer{
		id:          tid,
		name:        name,
		totalSize:   int64(asFloat(msg["size"])),
		totalChunks: totalChunks,
		file:        f,
		savedPath:   destPath,
	}
	h.mu.Unlock()

	h.sendJSON(ws, map[string]any{"type": "file_accept", "transferId": tid})
}

func (h *pcHost) handleBinaryChunk(ws *wsClient, data []byte) {
	if len(data) < 7 || data[0] != 0x02 {
		return
	}
	idLen := int(data[1])
	if len(data) < 2+idLen+4 {
		return
	}
	tid := string(data[2 : 2+idLen])
	idx := binary.BigEndian.Uint32(data[2+idLen : 2+idLen+4])
	payload := data[2+idLen+4:]

	h.mu.Lock()
	tr := h.incoming[tid]
	h.mu.Unlock()
	if tr == nil {
		return
	}

	if len(payload) > 0 {
		if _, err := tr.file.Write(payload); err != nil {
			h.cancelTransfer(tid)
			return
		}
	}
	tr.receivedChunks++
	h.sendJSON(ws, map[string]any{"type": "file_chunk_ack", "transferId": tid, "index": idx})
	if tr.receivedChunks >= tr.totalChunks {
		h.finalizeIncoming(ws, tid)
	}
}

func (h *pcHost) finalizeIncoming(ws *wsClient, tid string) {
	h.mu.Lock()
	tr := h.incoming[tid]
	delete(h.incoming, tid)
	h.mu.Unlock()
	if tr == nil {
		return
	}
	_ = tr.file.Close()
	h.sendJSON(ws, map[string]any{
		"type":       "file_complete",
		"transferId": tid,
		"savedPath":  tr.savedPath,
	})
}

func (h *pcHost) cancelTransfer(tid string) {
	h.mu.Lock()
	if in, ok := h.incoming[tid]; ok {
		delete(h.incoming, tid)
		_ = in.file.Close()
	}
	if out, ok := h.outgoing[tid]; ok {
		delete(h.outgoing, tid)
		close(out.cancelCh)
	}
	h.mu.Unlock()
}

func (h *pcHost) cancelAllTransfersLocked() {
	for tid, in := range h.incoming {
		_ = in.file.Close()
		delete(h.incoming, tid)
	}
	for tid, out := range h.outgoing {
		close(out.cancelCh)
		delete(h.outgoing, tid)
	}
}

func (h *pcHost) SendStreamToController(name string, size int64, r io.Reader) error {
	h.mu.Lock()
	ws := h.ws
	active := h.sessionActive
	h.mu.Unlock()
	if !active || ws == nil {
		return fmt.Errorf("no active controller session")
	}
	return h.streamReaderToController(ws, name, size, r)
}

func (h *pcHost) sendDiskFile(ws *wsClient, fullPath string) {
	f, err := os.Open(fullPath)
	if err != nil {
		h.sendJSON(ws, map[string]any{"type": "toast", "message": "ဖိုင်ဖတ်၍မရပါ: " + err.Error()})
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || info.IsDir() {
		return
	}
	_ = h.streamReaderToController(ws, info.Name(), info.Size(), f)
}

func (h *pcHost) streamReaderToController(ws *wsClient, name string, size int64, r io.Reader) error {
	totalChunks := int((size + pcChunkSize - 1) / pcChunkSize)
	if totalChunks < 1 {
		totalChunks = 1
	}
	tid := "p" + randomDigits(9)
	out := &outgoingDiskTransfer{
		id:       tid,
		acceptCh: make(chan struct{}, 1),
		ackSem:   make(chan struct{}, pcMaxInFlight),
		cancelCh: make(chan struct{}),
	}

	h.mu.Lock()
	h.outgoing[tid] = out
	h.mu.Unlock()
	defer func() {
		h.mu.Lock()
		delete(h.outgoing, tid)
		h.mu.Unlock()
	}()

	mimeType := mime.TypeByExtension(filepath.Ext(name))
	if mimeType == "" {
		mimeType = "application/octet-stream"
	}

	h.sendJSON(ws, map[string]any{
		"type":        "file_offer",
		"transferId":  tid,
		"name":        name,
		"size":        size,
		"mime":        mimeType,
		"totalChunks": totalChunks,
		"chunkSize":   pcChunkSize,
	})

	select {
	case <-out.acceptCh:
	case <-out.cancelCh:
		return fmt.Errorf("cancelled")
	case <-time.After(15 * time.Second):
		return fmt.Errorf("accept timeout")
	}

	idBytes := []byte(tid)
	buf := make([]byte, pcChunkSize)
	chunkIdx := uint32(0)

	for {
		n, err := io.ReadFull(r, buf)
		if err == io.EOF {
			if chunkIdx == 0 {
				// 0-byte file
				frame := buildPCChunkFrame(idBytes, 0, nil)
				_ = ws.WriteBinary(frame)
			}
			break
		}
		if err != nil && err != io.ErrUnexpectedEOF {
			h.sendJSON(ws, map[string]any{"type": "file_cancel", "transferId": tid, "reason": err.Error()})
			return err
		}

		select {
		case out.ackSem <- struct{}{}:
		case <-out.cancelCh:
			return fmt.Errorf("cancelled")
		case <-time.After(20 * time.Second):
			return fmt.Errorf("ack timeout")
		}

		frame := buildPCChunkFrame(idBytes, chunkIdx, buf[:n])
		if werr := ws.WriteBinary(frame); werr != nil {
			return werr
		}
		chunkIdx++
		if err == io.ErrUnexpectedEOF {
			break
		}
	}

	h.sendJSON(ws, map[string]any{"type": "file_complete", "transferId": tid})
	return nil
}

func buildPCChunkFrame(idBytes []byte, chunkIdx uint32, payload []byte) []byte {
	frame := make([]byte, 2+len(idBytes)+4+len(payload))
	frame[0] = 0x02
	frame[1] = byte(len(idBytes))
	copy(frame[2:], idBytes)
	binary.BigEndian.PutUint32(frame[2+len(idBytes):], chunkIdx)
	copy(frame[2+len(idBytes)+4:], payload)
	return frame
}

func (h *pcHost) sendJSON(ws *wsClient, obj map[string]any) {
	if ws == nil {
		return
	}
	b, err := json.Marshal(obj)
	if err != nil {
		return
	}
	_ = ws.WriteText(b)
}

func asFloat(v any) float64 {
	if f, ok := v.(float64); ok {
		return f
	}
	return 0
}

func asBool(v any) bool {
	if b, ok := v.(bool); ok {
		return b
	}
	return false
}
