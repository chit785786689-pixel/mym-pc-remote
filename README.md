# MYM-PC Remote Support

A lightweight, consent-based remote support system that lets a technician view and control an Android phone from a PC over the internet.

## Features
- **Live Screen Viewing over Internet**: Streams Android screen frames (MediaProjection API) through a WebSocket Relay Server with selectable Data Saver / Balanced / HD presets.
- **Full Remote Touch & Navigation**: Tap, Long Press, Swipe, Mouse-Wheel Scroll, Back, Home, Recents, Notifications, Quick Settings, Power Menu, and Lock Screen via Android `AccessibilityService`.
- **Text & Clipboard Sync**: Send Myanmar/English Unicode text directly to focused inputs on the phone and sync clipboard contents.
- **Device Info & Apps Inspector**: View model, Android version, battery, free storage, network type, and user-installed apps with quick Launch & App Info shortcuts.
- **Transparent & Consent-First**:
  - Unique 9-digit Device ID + refreshable 6-digit PIN.
  - Explicit on-screen **Allow / Decline** prompt on the phone when a PC connects.
  - Persistent foreground notification with a one-tap **STOP** button at all times.

## Components
1. **Relay Server & PC Web Controller** (`server.js`, `public/index.html`) — Node.js + WebSocket relay deployed on Google Cloud Run (`https://mym-pc-remote-854425412677.asia-east1.run.app`).
2. **Android APK** (`android-app/`) — Pure Java Android app (`minSdk 24`, `targetSdk 34`, ~41 KB, zero external dependencies). Build with `./android-app/build_apk.sh`.
3. **Windows PC Client** (`pc-client/`) — Standalone Go Windows executable (`MYM-PC-Remote.exe`) embedding the controller UI. Build with `./pc-client/build_windows.sh`.
