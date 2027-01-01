//go:build windows

package main

import (
	"bytes"
	"fmt"
	"image"
	"image/jpeg"
	"os"
	"strings"
	"syscall"
	"unicode/utf16"
	"unsafe"
)

var (
	modUser32   = syscall.NewLazyDLL("user32.dll")
	modGdi32    = syscall.NewLazyDLL("gdi32.dll")
	modKernel32 = syscall.NewLazyDLL("kernel32.dll")

	procSetProcessDPIAware = modUser32.NewProc("SetProcessDPIAware")
	procGetSystemMetrics   = modUser32.NewProc("GetSystemMetrics")
	procGetDC              = modUser32.NewProc("GetDC")
	procReleaseDC          = modUser32.NewProc("ReleaseDC")
	procSetCursorPos       = modUser32.NewProc("SetCursorPos")
	procMouseEvent         = modUser32.NewProc("mouse_event")
	procKeybdEvent         = modUser32.NewProc("keybd_event")
	procSendInput          = modUser32.NewProc("SendInput")
	procOpenClipboard      = modUser32.NewProc("OpenClipboard")
	procCloseClipboard     = modUser32.NewProc("CloseClipboard")
	procEmptyClipboard     = modUser32.NewProc("EmptyClipboard")
	procGetClipboardData   = modUser32.NewProc("GetClipboardData")
	procSetClipboardData   = modUser32.NewProc("SetClipboardData")

	procCreateCompatibleDC     = modGdi32.NewProc("CreateCompatibleDC")
	procCreateCompatibleBitmap = modGdi32.NewProc("CreateCompatibleBitmap")
	procSelectObject           = modGdi32.NewProc("SelectObject")
	procBitBlt                 = modGdi32.NewProc("BitBlt")
	procGetDIBits              = modGdi32.NewProc("GetDIBits")
	procDeleteObject           = modGdi32.NewProc("DeleteObject")
	procDeleteDC               = modGdi32.NewProc("DeleteDC")

	procGlobalAlloc  = modKernel32.NewProc("GlobalAlloc")
	procGlobalLock   = modKernel32.NewProc("GlobalLock")
	procGlobalUnlock = modKernel32.NewProc("GlobalUnlock")
)

const (
	smCxScreen = 0
	smCyScreen = 1
	srcCopy    = 0x00CC0020
	biRGB      = 0
	dibRGBCols = 0

	mouseLeftDown   = 0x0002
	mouseLeftUp     = 0x0004
	mouseRightDown  = 0x0008
	mouseRightUp    = 0x0010
	mouseMiddleDown = 0x0020
	mouseMiddleUp   = 0x0040
	mouseWheel      = 0x0800

	inputKeyboard    = 1
	keyeventfKeyup   = 0x0002
	keyeventfUnicode = 0x0004

	cfUnicodeText = 13
	gmemMoveable  = 0x0002
)

type bitmapInfoHeader struct {
	BiSize          uint32
	BiWidth         int32
	BiHeight        int32
	BiPlanes        uint16
	BiBitCount      uint16
	BiCompression   uint32
	BiSizeImage     uint32
	BiXPelsPerMeter int32
	BiYPelsPerMeter int32
	BiClrUsed       uint32
	BiClrImportant  uint32
}

type bitmapInfo struct {
	BmiHeader bitmapInfoHeader
	BmiColors [1]uint32
}

type keybdInput struct {
	WVk         uint16
	WScan       uint16
	DwFlags     uint32
	Time        uint32
	DwExtraInfo uintptr
}

// 40-byte INPUT struct on 64-bit Windows
type winInput struct {
	Type uint32
	_    uint32
	Ki   keybdInput
	_    [8]byte
}

func initNativePlatform() {
	_, _, _ = procSetProcessDPIAware.Call()
}

func getNativeScreenSize() (int, int) {
	w, _, _ := procGetSystemMetrics.Call(smCxScreen)
	h, _, _ := procGetSystemMetrics.Call(smCyScreen)
	if w <= 0 || h <= 0 {
		return 1920, 1080
	}
	return int(w), int(h)
}

func captureScreenJPEG(scale float64, quality int) ([]byte, int, int, error) {
	sw, sh := getNativeScreenSize()
	hdcScreen, _, _ := procGetDC.Call(0)
	if hdcScreen == 0 {
		return nil, sw, sh, fmt.Errorf("GetDC failed")
	}
	defer procReleaseDC.Call(0, hdcScreen)

	hdcMem, _, _ := procCreateCompatibleDC.Call(hdcScreen)
	if hdcMem == 0 {
		return nil, sw, sh, fmt.Errorf("CreateCompatibleDC failed")
	}
	defer procDeleteDC.Call(hdcMem)

	hBmp, _, _ := procCreateCompatibleBitmap.Call(hdcScreen, uintptr(sw), uintptr(sh))
	if hBmp == 0 {
		return nil, sw, sh, fmt.Errorf("CreateCompatibleBitmap failed")
	}
	defer procDeleteObject.Call(hBmp)

	oldObj, _, _ := procSelectObject.Call(hdcMem, hBmp)
	defer procSelectObject.Call(hdcMem, oldObj)

	ret, _, _ := procBitBlt.Call(hdcMem, 0, 0, uintptr(sw), uintptr(sh), hdcScreen, 0, 0, srcCopy)
	if ret == 0 {
		return nil, sw, sh, fmt.Errorf("BitBlt failed")
	}

	var bi bitmapInfo
	bi.BmiHeader.BiSize = uint32(unsafe.Sizeof(bi.BmiHeader))
	bi.BmiHeader.BiWidth = int32(sw)
	bi.BmiHeader.BiHeight = -int32(sh) // top-down
	bi.BmiHeader.BiPlanes = 1
	bi.BmiHeader.BiBitCount = 32
	bi.BmiHeader.BiCompression = biRGB

	raw := make([]byte, sw*sh*4)
	lines, _, _ := procGetDIBits.Call(
		hdcMem,
		hBmp,
		0,
		uintptr(sh),
		uintptr(unsafe.Pointer(&raw[0])),
		uintptr(unsafe.Pointer(&bi)),
		dibRGBCols,
	)
	if lines == 0 {
		return nil, sw, sh, fmt.Errorf("GetDIBits failed")
	}

	if scale <= 0.25 || scale > 1.0 {
		scale = 0.65
	}
	tw := int(float64(sw) * scale)
	th := int(float64(sh) * scale)
	if tw > 1280 {
		ratio := 1280.0 / float64(tw)
		tw = 1280
		th = int(float64(th) * ratio)
	}
	if tw < 320 {
		tw = 320
	}
	if th < 180 {
		th = 180
	}

	img := image.NewRGBA(image.Rect(0, 0, tw, th))
	for y := 0; y < th; y++ {
		sy := (y * sh) / th
		srcRow := sy * sw * 4
		dstRow := y * img.Stride
		for x := 0; x < tw; x++ {
			sx := (x * sw) / tw
			si := srcRow + sx*4
			di := dstRow + x*4
			img.Pix[di+0] = raw[si+2] // R
			img.Pix[di+1] = raw[si+1] // G
			img.Pix[di+2] = raw[si+0] // B
			img.Pix[di+3] = 255
		}
	}

	if quality < 25 || quality > 92 {
		quality = 58
	}
	var buf bytes.Buffer
	buf.WriteByte(0x01) // v2 screen frame marker
	if err := jpeg.Encode(&buf, img, &jpeg.Options{Quality: quality}); err != nil {
		return nil, sw, sh, err
	}
	return buf.Bytes(), sw, sh, nil
}

func clamp01(v float64) float64 {
	if v < 0 {
		return 0
	}
	if v > 1 {
		return 1
	}
	return v
}

func nativeMouseMove(nx, ny float64) {
	sw, sh := getNativeScreenSize()
	x := int(clamp01(nx) * float64(sw-1))
	y := int(clamp01(ny) * float64(sh-1))
	_, _, _ = procSetCursorPos.Call(uintptr(x), uintptr(y))
}

func nativeMouseDown(nx, ny float64, button string) {
	nativeMouseMove(nx, ny)
	flag := uintptr(mouseLeftDown)
	switch button {
	case "right":
		flag = mouseRightDown
	case "middle":
		flag = mouseMiddleDown
	}
	_, _, _ = procMouseEvent.Call(flag, 0, 0, 0, 0)
}

func nativeMouseUp(nx, ny float64, button string) {
	nativeMouseMove(nx, ny)
	flag := uintptr(mouseLeftUp)
	switch button {
	case "right":
		flag = mouseRightUp
	case "middle":
		flag = mouseMiddleUp
	}
	_, _, _ = procMouseEvent.Call(flag, 0, 0, 0, 0)
}

func nativeMouseWheel(nx, ny float64, deltaY int) {
	nativeMouseMove(nx, ny)
	_, _, _ = procMouseEvent.Call(mouseWheel, 0, 0, uintptr(int32(deltaY)), 0)
}

func sendVK(vk uint16, up bool) {
	var flags uintptr
	if up {
		flags = keyeventfKeyup
	}
	_, _, _ = procKeybdEvent.Call(uintptr(vk), 0, flags, 0)
}

func tapVK(vk uint16) {
	sendVK(vk, false)
	sendVK(vk, true)
}

func nativeTypeText(text string) {
	u16 := utf16.Encode([]rune(text))
	for _, code := range u16 {
		if code == '\n' {
			tapVK(0x0D)
			continue
		}
		var inputs [2]winInput
		inputs[0].Type = inputKeyboard
		inputs[0].Ki.WScan = code
		inputs[0].Ki.DwFlags = keyeventfUnicode
		inputs[1].Type = inputKeyboard
		inputs[1].Ki.WScan = code
		inputs[1].Ki.DwFlags = keyeventfUnicode | keyeventfKeyup
		_, _, _ = procSendInput.Call(2, uintptr(unsafe.Pointer(&inputs[0])), unsafe.Sizeof(inputs[0]))
	}
}

func mapKeyToVK(key string) uint16 {
	switch key {
	case "Backspace":
		return 0x08
	case "Tab":
		return 0x09
	case "Enter":
		return 0x0D
	case "Escape":
		return 0x1B
	case " ":
		return 0x20
	case "PageUp":
		return 0x21
	case "PageDown":
		return 0x22
	case "End":
		return 0x23
	case "Home":
		return 0x24
	case "ArrowLeft":
		return 0x25
	case "ArrowUp":
		return 0x26
	case "ArrowRight":
		return 0x27
	case "ArrowDown":
		return 0x28
	case "Insert":
		return 0x2D
	case "Delete":
		return 0x2E
	case "Meta", "OS":
		return 0x5B
	case "F1":
		return 0x70
	case "F2":
		return 0x71
	case "F3":
		return 0x72
	case "F4":
		return 0x73
	case "F5":
		return 0x74
	case "F6":
		return 0x75
	case "F7":
		return 0x76
	case "F8":
		return 0x77
	case "F9":
		return 0x78
	case "F10":
		return 0x79
	case "F11":
		return 0x7A
	case "F12":
		return 0x7B
	}
	if len(key) == 1 {
		c := strings.ToUpper(key)[0]
		if (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') {
			return uint16(c)
		}
	}
	return 0
}

func nativeKeyEvent(key string, ctrl, alt, shift, meta bool) {
	if key == "Control" || key == "Shift" || key == "Alt" {
		return
	}
	// Plain printable character without Ctrl/Alt/Meta -> Unicode input (supports Myanmar!)
	if !ctrl && !alt && !meta && len([]rune(key)) == 1 {
		nativeTypeText(key)
		return
	}
	vk := mapKeyToVK(key)
	if vk == 0 {
		return
	}
	if ctrl {
		sendVK(0x11, false)
	}
	if alt {
		sendVK(0x12, false)
	}
	if shift {
		sendVK(0x10, false)
	}
	if meta {
		sendVK(0x5B, false)
	}
	tapVK(vk)
	if meta {
		sendVK(0x5B, true)
	}
	if shift {
		sendVK(0x10, true)
	}
	if alt {
		sendVK(0x12, true)
	}
	if ctrl {
		sendVK(0x11, true)
	}
}

func nativeKeyCombo(combo string) {
	switch combo {
	case "win":
		tapVK(0x5B)
	case "alt_tab":
		sendVK(0x12, false)
		tapVK(0x09)
		sendVK(0x12, true)
	case "ctrl_c":
		nativeKeyEvent("c", true, false, false, false)
	case "ctrl_v":
		nativeKeyEvent("v", true, false, false, false)
	case "ctrl_a":
		nativeKeyEvent("a", true, false, false, false)
	case "ctrl_z":
		nativeKeyEvent("z", true, false, false, false)
	case "esc":
		tapVK(0x1B)
	case "taskmgr":
		sendVK(0x11, false)
		sendVK(0x10, false)
		tapVK(0x1B)
		sendVK(0x10, true)
		sendVK(0x11, true)
	}
}

func nativeSetClipboard(text string) {
	u16 := utf16.Encode([]rune(text))
	u16 = append(u16, 0)
	sizeBytes := uintptr(len(u16) * 2)

	r, _, _ := procOpenClipboard.Call(0)
	if r == 0 {
		return
	}
	defer procCloseClipboard.Call()
	_, _, _ = procEmptyClipboard.Call()

	hMem, _, _ := procGlobalAlloc.Call(gmemMoveable, sizeBytes)
	if hMem == 0 {
		return
	}
	ptr, _, _ := procGlobalLock.Call(hMem)
	if ptr == 0 {
		return
	}
	dst := unsafe.Slice((*uint16)(unsafe.Pointer(ptr)), len(u16))
	copy(dst, u16)
	_, _, _ = procGlobalUnlock.Call(hMem)
	_, _, _ = procSetClipboardData.Call(cfUnicodeText, hMem)
}

func nativeGetClipboard() string {
	r, _, _ := procOpenClipboard.Call(0)
	if r == 0 {
		return ""
	}
	defer procCloseClipboard.Call()
	hMem, _, _ := procGetClipboardData.Call(cfUnicodeText)
	if hMem == 0 {
		return ""
	}
	ptr, _, _ := procGlobalLock.Call(hMem)
	if ptr == 0 {
		return ""
	}
	defer procGlobalUnlock.Call(hMem)

	var out []uint16
	for i := 0; i < 65536; i++ {
		v := *(*uint16)(unsafe.Pointer(ptr + uintptr(i*2)))
		if v == 0 {
			break
		}
		out = append(out, v)
	}
	return string(utf16.Decode(out))
}

func nativeListRoots() []fileEntry {
	var roots []fileEntry
	for c := 'A'; c <= 'Z'; c++ {
		p := fmt.Sprintf("%c:\\", c)
		if _, err := os.Stat(p); err == nil {
			roots = append(roots, fileEntry{
				Name:  fmt.Sprintf("Drive (%c:)", c),
				Path:  p,
				IsDir: true,
			})
		}
	}
	return roots
}
