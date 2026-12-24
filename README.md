# PacketLoss Monitor

An Android floating HUD utility for real-time monitoring of per-app UDP/TCP packet rates, drops, live ping, EWMA jitter, and server health grading.
changes: single-app picker, Root (iptables) + Non-Root (Local VPN) modes, sustained-traffic IP filtering, live HUD ping/jitter circle, per-game COPY IPs (with the minSamples = 10 threshold), system-bar insets, and the SYSTEM_ALERT_WINDOW / BadTokenException service guard

## Features
- **Live Floating Overlay:** Minimal monospace HUD showing ping, packet drops, server health verdict, and upload/download packet & KB/s rates.
- **Two Monitoring Modes:**
  1. **Root Mode:** Uses `iptables` (`mangle` + `CONNMARK`) and `/proc/net/snmp` kernel UDP drop counters.
  2. **Non-Root Mode:** Uses a local IPv4 loopback `VpnService` (with TCP MSS 1360 clamping) to monitor traffic per app without root access.
- **App Selector:** Pick one or more installed apps to monitor directly from the main screen.
- **Server Health Grading:** Automatically tests active match server IPs and tracks live EWMA jitter (`GOOD`, `FAIR`, `BAD`, or `ICMP BLOCKED`).

## Requirements
- Android device with **Display over other apps** permission enabled.
- Either **Root access** (`su`) for Mode 1, or **VPN permission** for Mode 2.

## Usage
1. Select **Root User** or **Non-Root User** mode.
2. Tap **SELECT APPS TO MONITOR** and choose your target app(s).
3. Tap **START OVERLAY**, grant the overlay/root/VPN prompt, and the HUD will appear at the top of the screen.
4. Tap **STOP OVERLAY** to cleanly tear down the HUD, VPN, or `iptables` rules.

## screeenshots
<img width="1816" height="1436" alt="IMG_20261223_223719" src="https://github.com/user-attachments/assets/7f2c4db0-9d41-48b9-b8e8-c0f4fd57dca0" />
<img width="1440" height="3168" alt="Screenshot_20261224_134640" src="https://github.com/user-attachments/assets/18aa70ee-2892-4d52-9da9-695cf0ca713d" />




## Precaution / Disclaimer
> Diagnostic HUD only. Using VPN-based or root-based traffic monitoring tools is **not guaranteed ban-safe** under competitive game anti-cheat Terms of Service. Always test on a secondary account first and avoid using it on ranked or main accounts.


