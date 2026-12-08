# BZ View

Turn two Android phones into a home camera system, similar to Alfred Camera.

* **BZ View Camera** (`:camera`, `com.borislav007.bzview.camera`) runs on Phone 1. It streams live video and shows a pairing QR code.
* **BZ View Viewer** (`:viewer`, `com.borislav007.bzview.viewer`) runs on Phone 2. It scans the QR code and shows the live video.
* **BZ View Viewer for Windows** (`windows/`) is a PC viewer that connects by typing the camera's address, for computers without a camera. See [windows/README.md](windows/README.md).
* **Web viewer** (`web/assets/viewer.html`) is a single page the camera phone serves itself. Open the web address shown on the camera phone (`http://<camera-ip>:8765/?t=<code>`) in any browser on the same Wi-Fi (Windows, Chrome OS, Mac, Linux, iPhone, Android). It has the same LIVE badge, zoom and pan (mouse wheel, pinch, double-tap), Brightness (three levels), **Motion** highlight, camera switch, light (flashlight), full screen and **Snapshot** (button or the `S` key; downloads the current frame as a JPEG). The camera app's **Share web link** button sends the address by any app.
* `:core` holds the shared code: pairing address format, the streaming server and client, QR generation, network helpers.

## How it works (version 1)

Both phones are normally on the same Wi-Fi network (see below for remote access). No server of ours is needed.

* The camera phone runs a foreground service that owns the camera and a small HTTP server on port 8765.
* Video is sent as an MJPEG stream (`GET /stream?t=TOKEN`). Remote controls use `GET /cmd?t=TOKEN&name=...`.
* `GET /?t=TOKEN` returns the web viewer page. It is plain HTTP on the local network, so keep the web address private: anyone who has it can watch.
* The pairing address is `bzview://<ip>:8765/<token>`. The token is random, created on first run, and required for every request.
* The viewer scans the QR code (or the address can be typed in) and remembers the camera. It reconnects automatically.

## Local network first, remote fallback (Tailscale)

At home the viewer connects over Wi-Fi (best quality and stability). Away from home it falls back to a
remote connection through [Tailscale](https://tailscale.com), a free VPN overlay. No server of ours is
involved and traffic is encrypted end to end by WireGuard.

One-time setup:

1. Install Tailscale on the camera phone and on every viewer device (phone, Windows PC) and sign in to the same account.
2. Start streaming on the camera. The camera screen shows "Remote access ready" with its Tailscale address.
3. Pair viewers as usual. The QR code and address now carry the remote address (`bzview://<ip>:8765/<token>?r=<tailscale ip>`).
   Viewers paired earlier learn it automatically the next time they connect over Wi-Fi.

How it behaves:

* Each connection attempt tries the local address first (2 s), then the remote one. The badge shows `LOCAL` or `REMOTE` next to the green dot.
* The same line shows whether the other route is available, polled from the camera every 20 s: "remote ready" (green), "remote down" (amber, the camera is retrying) or "remote needs help" (red, someone must open Tailscale on the camera phone). Nothing is shown for cameras that never used Tailscale. Status line: `remoteState=none|ready|down|assist`.
* The info line has a single dot at its left edge: blue when remote viewing is possible (Tailscale runs on the viewer and the camera reports it is ready, or you are already connected remotely), red when not (on Android, tap the red dot to ask Tailscale to connect and open it). The LOCAL/REMOTE text is green while the live connection is up, orange while connecting or without video, with the clock in white. When the dot is red, a hint below the bar says why and what to do: open or install Tailscale on the viewing device, or open or install it on the camera phone (the camera's `remoteState` of `none`, `down` or `assist` picks the wording). The hint is hidden in full screen on Android and tapping it does the same as tapping the red dot. The app version is at the right edge, shown as "v." plus the last number of the version (version 1.0.17 shows as v.17). The web viewer shows the camera's version, and its dot follows the camera's remote state or the address you opened it on. The camera reports its version as `version=` in its status reply.
* Both Android apps ask Tailscale to connect when they start (the camera also when streaming starts); the viewer tells you if Tailscale is still not running after 8 s.
* While on remote, the viewer checks the local network every 15 s and switches back when you are home again.
* The web viewer is served from one address, so it cannot switch by itself. It shows `LOCAL` or `REMOTE` according to the address it was opened on; the camera screen lists both web links ("Same Wi-Fi" and "Remote"), and the remote one needs Tailscale on that device.

### Keeping Tailscale connected on the camera phone

If remote viewing stops while the home Wi-Fi still works, Tailscale has usually been stopped by Android. On the camera phone:

* Tailscale: Settings > Disable key expiry for this device in the Tailscale admin console (Machines page), otherwise it signs out after 180 days.
* Android Settings > Network > VPN > Tailscale > turn on **Always-on VPN** (leave "Block connections without VPN" off).
* Android Settings > Apps > Tailscale > Battery > **Unrestricted** (Samsung: Battery > Background usage limits > Never sleeping apps; some phones call it "Always allow").
* Same battery setting for BZ View Camera, and keep the phone on its charger.

The camera app watches for this: once Tailscale has worked on the phone, losing it for about a minute raises a "Remote access lost" notification (with Open and Reconnect actions), shows it in the streaming notification, and asks Tailscale to reconnect (at most 6 tries, 5 minutes apart). It cannot fix an expired key or a Tailscale that Android force-stopped; open Tailscale once to recover.

If the automatic reconnects have not worked after about 2 minutes, the camera reports `remoteState=assist` in its status reply and the viewers tell you someone needs to open Tailscale on the camera phone.
## Tapo cameras

`tapo-web/` is a separate local-network web viewer for Tapo cameras (C210, C120 and others). See `tapo-web/README.md`.

## Features in version 1

* Live video from the camera phone to the viewer phone
* QR code pairing (or manual address entry)
* Camera keeps streaming with the screen off (foreground service)
* Remote controls from the viewer: choose the camera or lens, flashlight
* Every lens is offered, not only front/back: on phones with several rear sensors (for example Pixel, Samsung) the camera list shows ultra-wide, wide, telephoto, macro and monochrome lenses with their zoom factor, plus an Auto entry that switches lens by zoom. Labels are worked out from the sensor data, so on some phones a lens may only be labelled by its focal length and id.

## Not yet implemented

Audio and two-way talk, motion detection and alerts, recording and snapshots, viewing over the internet without a VPN (needs a signaling server and relay), TLS encryption on the local network.

## Build

```
gradlew :camera:assembleDebug :viewer:assembleDebug
```

APKs are written to `camera/build/outputs/apk/debug/` and `viewer/build/outputs/apk/debug/`.

* **Motion highlight** (all three viewers: Android, Windows, web): the **Motion** button cycles Off, Low, Med and High (on Android the button shows a person instead of text: standing and dimmed for Off, then walking, jogging and sprinting). While watching, the viewer compares each picture with a quickly adapting background and draws a yellow frame around every area that moves (at most six, merged when they touch). Low only reacts to big, clearly visible movement; High also catches small or faint movement, and can flag grainy pictures in poor light. A sudden change of the whole picture (lights switched, camera moved) is not treated as motion, and a frame stays about half a second after the motion stops so it does not flicker. It is done entirely in the viewer, so nothing changes on the camera and it works over local and remote connections. While you are zoomed in, only the part of the picture on screen is watched (movement off screen is ignored, and the smaller area is looked at in finer detail, so small movement is easier to catch); zooming or panning restarts the comparison, so nothing is flagged while the view is moving. On Android the Motion button is green while detection is off. The frame is drawn into the live picture, so it follows zoom, pan and Bright; snapshots stay the original camera frame without the highlight. The choice is remembered. Off by default.
