# Scanereyes - Server Implementation Guide

This guide describes the WebSocket protocol used by the **Scanereyes** Android application to communicate with a 3D scanner server (e.g., ESP32 or PC).

---

## Connection Details

- **Protocol:** WebSocket (`ws://`)
- **Port:** `8765`
- **URL Format:** `ws://<SERVER_IP>:8765/`
- **Data Format:** Plain text frames (single word strings, no JSON, no quotes, no trailing newlines, case-sensitive).

---

## WebSocket Messages

### 1. Server → App (Received by App)

| Message | Description |
|---|---|
| `take_photo` | Instructs the phone to capture a photo. Upon receipt, the app triggers focus (if enabled), saves the image to device storage (`Pictures/Scanereyes`), and responds with `photo_taken`. |

*Any other incoming text message is ignored by the app.*

---

### 2. App → Server (Sent by App)

| Message | Description |
|---|---|
| `photo_taken` | Sent by the app immediately after the photo is successfully captured and saved. |
| `photo_error` | Sent instead of `photo_taken` when the photo could not be taken (camera not ready, capture already in progress, or capture/save failure). The server may retry by sending `take_photo` again. |

*Both responses are sent only for photos requested by the server — photos taken manually with the on-screen button are not reported.*

---

## Recommended Server Workflow

1. **Listen for Connection:** Accept WebSocket connection at `ws://<SERVER_IP>:8765`.
2. **Request Photo:** Send the text frame `take_photo`.
3. **Wait for Response:** Wait for `photo_taken` (or `photo_error`) from the app (expected within 10 seconds).
4. **Proceed:** Advance the scanner turntable, wait for vibrations to settle, and send `take_photo` for the next angle.

---

## Connection & Ping

- **Ping/Pong:** The app sends WebSocket pings every 10 seconds. The server must respond to standard RFC 6455 ping frames.
- **Auto-Reconnect:** If the connection drops, the app automatically retries connecting every 3 seconds.

---

## Scanning Session Workflow (App Side)

The app is tuned for photogrammetry (Agisoft Metashape):

- **Always applied:** optical stabilization off, in-camera distortion correction off (Metashape calibrates the lens itself), sharpening off, minimal noise reduction, ZSL off, JPEG quality 100, highest available 4:3 resolution.
- **Lock before scanning:** frame the object, tap it to focus, then press the **lock** button. Focus, exposure and white balance are frozen for the whole session, so every photo has identical optics and colors. When the device supports manual sensor control, ISO is lowered to the minimum and exposure time extended (up to 1/10 s) at the same brightness, for less noise.
- While locked, focus and zoom cannot be changed. Unlock only between scans.
- Screen orientation is locked to the orientation the app was started in.
- **Server:** wait for the turntable to settle before sending `take_photo` — with exposures up to 1/10 s, any vibration will blur the photo.
