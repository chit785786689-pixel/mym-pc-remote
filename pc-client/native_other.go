//go:build !windows

package main

import (
	"bytes"
	"image"
	"image/color"
	"image/jpeg"
)

func initNativePlatform() {}

func getNativeScreenSize() (int, int) { return 1280, 720 }

func captureScreenJPEG(scale float64, quality int) ([]byte, int, int, error) {
	img := image.NewRGBA(image.Rect(0, 0, 640, 360))
	bg := color.RGBA{15, 23, 42, 255}
	for y := 0; y < 360; y++ {
		for x := 0; x < 640; x++ {
			img.SetRGBA(x, y, bg)
		}
	}
	var buf bytes.Buffer
	buf.WriteByte(0x01)
	if err := jpeg.Encode(&buf, img, &jpeg.Options{Quality: 60}); err != nil {
		return nil, 1280, 720, err
	}
	return buf.Bytes(), 1280, 720, nil
}

func nativeMouseMove(nx, ny float64)                       {}
func nativeMouseDown(nx, ny float64, button string)        {}
func nativeMouseUp(nx, ny float64, button string)          {}
func nativeMouseWheel(nx, ny float64, deltaY int)          {}
func nativeTypeText(text string)                           {}
func nativeKeyEvent(key string, c, a, s, m bool)           {}
func nativeKeyCombo(combo string)                          {}
func nativeSetClipboard(text string)                       {}
func nativeGetClipboard() string                           { return "" }
func nativeListRoots() []fileEntry {
	return []fileEntry{{Name: "Root (/)", Path: "/", IsDir: true}}
}
