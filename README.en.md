# OBD BLE Blackbox

[![CI](https://github.com/a78c7/obd-ble-blackbox/actions/workflows/ci.yml/badge.svg)](https://github.com/a78c7/obd-ble-blackbox/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/a78c7/obd-ble-blackbox?label=APK%20Release)](https://github.com/a78c7/obd-ble-blackbox/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-0284C7.svg)](./LICENSE)

**Ultra-Light Zero-Standby-Drain Android BLE OBD Blackbox + Zero-Dependency Private Cloud Receiver & Automated Telemetry Health Suite**

[简体中文文档 (README.md)](./README.md) · [Download Latest APK (Releases)](https://github.com/a78c7/obd-ble-blackbox/releases/latest) · [Release Notes (RELEASE_NOTES.md)](./RELEASE_NOTES.md) · [MIT License](./LICENSE)

---

> **🛡️ Safety Guarantee: 100% Read-Only Queries — Never Writes to Your ECU**
>
> Both the Android app (`ReadOnlyGuard.java`) and the desktop tool (`tools/obd_common.py`) enforce a **hard protocol-level read-only whitelist** right above Bluetooth transport:
> - **Allowed only**: safe adapter config (`AT`/`ST`) and read-only queries (OBD Mode `01`/`02`/`03`/`06`/`07`/`09`/`0A`, UDS `0x19`/`0x22`/`0x3E`, and default session `10 01`).
> - **Hard-blocked before transmission**: clearing DTCs (`04`/`14`), programming/extended sessions (`10 02`/`10 03`), ECU resets (`11`), security unlock (`27`), writing data/memory (`2E`/`3D`), I/O or routine control (`2F`/`31`), and flashing transfers (`34`/`35`/`36`/`37`). It is structurally incapable of modifying ECU coding or incrementing flash counters.

---

## Key Highlights

- **True Zero-Drain Hardware Wake**: Once you leave the car and finish saving/syncing, the foreground service and notification **exit completely** (0 lingering processes, 0 notifications). Only your bound adapter's MAC filter stays offloaded to the Bluetooth controller via `BluetoothLeScanner + PendingIntent`, waking automatically within **3–5 seconds** when you enter the car — with zero dependency on car head-unit Bluetooth.
- **Pure Local Mode + Built-in Offline Dashboard + Optional Zero-Dependency Cloud**:
  - **Instant Phone Viewing**: A self-contained bilingual offline dashboard ([viewer/index.html](./viewer/index.html)) is bundled right inside the ~104 KB APK — tap **Trip Dashboard (Offline)** after any drive to inspect interactive charts, plain-language health advice (knock retard, battery, LTFT, temps, GPF, Ackermann-filtered wheel slip), and local maintenance countdowns with zero standby drain.
  - **Desktop Drag-and-Drop**: Export any CSV via system share and drag it straight into `viewer/index.html` in any browser (100% client-side, zero uploads, includes a synthetic demo trip button).
  - **Optional Private Cloud**: Toggle Cloud Sync in Settings for automatic uploads, `JobScheduler` offline retry, dynamic `channels.json` UDS expansion, and built-in `/ui` access (all `/api/ui/*` data endpoints strictly require `X-OBD-Token` and return empty `404` otherwise).
- **Modern Euro-6 / China-6b Extended PIDs + Classic OBD-II**:
  - Full ISO-TP single/multi-frame decoding for `0x34` (wideband current Lambda), `0x3C`/`0x78` (catalyst/EGT), `0x62+0x63` (torque Nm), `0x68` (extended IAT), `0x6D` (multi-frame fuel rail pressure control), `0x70` (target + actual boost pressure), `0x77` (charge air cooler temp CACT), and `0x87` (high-res MAP).
  - Automatically skips UDS NRC `7F xx 78` (Response Pending) frames and never appends frame-truncating suffixes to multi-frame extended PIDs (`>= 0x60`).
  - **Multi-PID Batch Polling + WOT Burst Mode**: Auto-negotiates SAE J1979 multi-PID Mode 01 batch requests (up to 6 fixed-length PIDs per CAN transaction for 2–4× higher Hz, with automatic single-PID fallback on older ECUs), and prioritizes core power/knock/AFR telemetry during heavy throttle or positive boost pulls.
- **OBDb Community Signalset Bridge & Longitudinal Health Trends**: Supports multi-ECU UDS `0x22` routing (`tx`/`rx` headers such as TCU `7E1` or EV BMS `7E4`) with `tools/import_obdb.py` to import [OBDb](https://github.com/OBDb) v3 vehicle JSON profiles; `tools/trend_obd.py` tracks 12V battery voltage, LTFT drift, and boost/IAT health across weeks of driving.
- **Minimal Native Code, Auto EN/ZH Bilingual UI, 2-Second Zero-Gradle Build**: Pure Android SDK Java with native `strings.xml` locale switching, on-device **Last Trip Summary** card, pure Python stdlib receiver, bilingual Markdown health reports, and bright high-contrast PNG charts.

---

## Architecture

```mermaid
flowchart LR
    OBD["OBD Adapter (BLE / SPP)"] -->|"Hardware MAC Filter Wake (3-5s)"| WAKE["BluetoothLeScanner + PendingIntent"]
    WAKE -->|"Starts Short-Lived Foreground Service"| SVC["Android Blackbox Service (Read-Only Guard)"]
    SVC -->|"Exits to 0-Drain Standby After Trip"| WAKE
    SVC -->|"Pure Local Mode: One-Tap Share"| LOCAL["Local trips/*.csv"]
    SVC -->|"Cloud Mode: HTTPS + JobScheduler Retry"| SRV["Zero-Dep Python Receiver (404 Without Token)"]
    SRV -->|"Serves channels.json Dynamic UDS DIDs"| SVC
    LOCAL -->|"Health Report & Chart"| ANA["tools/analyze_obd.py (Markdown + Light PNG)"]
    SRV -->|"Batch Analysis"| ANA
```

---

## Telemetry Health Chart Preview

![OBD Telemetry Health Chart Preview](./docs/sample-telemetry-en.png)

> *Generated from synthetic test data via `python3 tools/analyze_obd.py --lang en --plot` — illustrating RPM/Boost, Ignition Timing (with automatic timing-drop markers), Post-IC IAT/EGT, and Wideband Lambda/Fuel Rail Pressure.*

---

## Compatible OBD Adapters

| Adapter | Transport | BLE UART UUID | Notes |
| :--- | :--- | :--- | :--- |
| **Vgate vLinker MC+** | BLE + Classic SPP | `18F0 / 2AF0 / 2AF1` | **Highly Recommended (field-verified)**. Rock-solid auto-sleep (battery-safe), full ISO-TP multi-frame & STN support |
| **Vgate vLinker FD+ / BM+** | BLE + SPP | `18F0 / 2AF0 / 2AF1` | Recommended; uses the same `18F0` transparent BLE UART profile |
| **OBDLink CX / MX+** | BLE / SPP | Transparent BLE / SPP | Recommended; reliable STN chipset and low-power sleep |
| **Generic BLE ELM327** | BLE | `FFF0 / FFF1 / FFF2` or `Nordic UART` | Supported via built-in UUID table + dynamic characteristic fallback |
| Ultra-cheap ELM327 v2.1 clones | Classic BT / buggy FW | — | **Not recommended**: often lack proper sleep (battery drain) and drop multi-frame ISO-TP packets |

---

## Quick Start

### Option A: Pure Local Mode (Zero Server Setup)

1. Download and install the signed APK from [GitHub Releases](https://github.com/a78c7/obd-ble-blackbox/releases/latest) (or build locally in 2 seconds), then grant Nearby Bluetooth & Notification permissions.
2. Plug your OBD adapter into the vehicle, turn ignition ON, open **Settings & Device (设置与设备) → Scan & Bind BLE OBD Adapter (扫描并绑定 BLE OBD 盒子)**, pick your adapter, and tap **Save (保存配置并应用)**.
3. Drive normally — the app wakes, logs CSV automatically, and disconnects cleanly after engine-off so both phone and OBD adapter sleep. Tap **Trip Dashboard (Offline)** right inside the app for instant charts & advice, or tap **Export Local Trips** and drag your CSV into [`viewer/index.html`](./viewer/index.html) on desktop (or use the CLI tools below):

```bash
# Zero-dependency English health summary (use --lang zh for Chinese)
python3 tools/analyze_obd.py trip_20261211_120000.csv --lang en

# Optional bright light-mode 4-panel PNG telemetry plot (requires matplotlib)
python3 tools/analyze_obd.py trip_20261211_120000.csv --lang en --plot

# Multi-trip longitudinal health trend report & chart (12V battery, LTFT drift, boost & IAT)
python3 tools/trend_obd.py ./trips --probes-dir ./probes --lang en --plot

# Import any GitHub OBDb v3 vehicle signalset into read-only channels.json
python3 tools/import_obdb.py default.json --merge server/data/channels.json
```

### Option B: Self-Hosted Private Cloud Sync

1. Start the zero-dependency Python receiver via Docker Compose (or `server/deploy/obd-blackbox.service`):

```bash
cd server
cp .env.example .env
python3 -c "import secrets; print(secrets.token_hex(32))"   # put into OBD_AUTH_TOKEN
docker compose up -d
```

2. Place it behind an HTTPS reverse proxy using `server/deploy/nginx.conf.example`. Any request without a valid `X-OBD-Token` (or non-GET/POST probes) silently returns an empty **HTTP 404**. To add custom read-only UDS `0x22` channels, edit `uds_channels` inside `channels.json` in your server data volume (see `server/channels.example.json`).
3. Enable **Private Cloud Auto-Upload (启用私有云自动上传)** in Android Settings, enter your HTTPS URL & Token, and tap **Test Connection (保存并测试服务器连通性)** until you see `HTTP 200`.

### Optional: Generic Webhook Summary Output (Home Assistant / n8n / Custom Alerts)

The Python receiver includes a **zero-dependency asynchronous Webhook dispatcher**. Set the following optional variables in `server/.env` (leave blank to disable completely; downstream failures never block `/upload` HTTP 200):

```env
OBD_WEBHOOK_URL=https://ha.example.com/api/webhook/obd-blackbox-summary
OBD_WEBHOOK_SECRET=your-optional-webhook-secret
OBD_WEBHOOK_TIMEOUT=5
```

- **`trip_uploaded`**: fired asynchronously after a substantive trip CSV (≥ 2 telemetry rows) is saved, containing `trip_id`, `device`, `rows`, `duration_s`, `peak_boost_bar`, `max_iat_c`, `max_coolant_c`, `max_oil_c`, `median_ltft_pct`, `ign_drops_count`, `alerts`, and `ok`.
- **`probe_uploaded`**: fired asynchronously after a read-only probe JSON is saved, containing `probe_id`, `device`, `voltage`, `voltage_v`, `dtc_count`, `dtcs`, `ecus`, `alerts`, and `ok`.

Example **Home Assistant** Webhook automation:

```yaml
alias: OBD Blackbox Health Alert
trigger:
  - platform: webhook
    webhook_id: obd-blackbox-summary
    allowed_methods:
      - POST
    local_only: false
condition:
  - condition: template
    value_template: >
      {{ trigger.headers.get('X-OBD-Webhook-Secret') == 'your-optional-webhook-secret'
         and trigger.json.ok == false }}
action:
  - service: notify.mobile_app_your_phone
    data:
      title: "OBD Health Alert ({{ trigger.json.event }})"
      message: >
        {{ trigger.json.device }} reported: {{ trigger.json.alerts | join('; ') }}
mode: queued
```

---

## Android 14 / 15 Background & Battery Whitelist

While hardware BLE filtering itself consumes negligible power, aggressive vendor battery managers can block background broadcast wakeups. Exclude the app once (the main dashboard displays a one-tap shortcut until exempted):

- **Pixel / AOSP / Samsung One UI**: Allow Unrestricted battery usage (on Samsung also ensure the app is excluded from *Deep sleeping apps*).
- **Xiaomi HyperOS / MIUI**: Set Battery Saver to *No restrictions* and enable *Autostart*.
- **Huawei / Honor / OPPO / vivo**: Enable *Autostart* and *Allow background activity*.

---

## Desktop Read-Only Vehicle Probe (`tools/ble_probe.py`)

Works on macOS, Linux, and Windows via `bleak`:

```bash
pip install bleak
python3 tools/ble_probe.py --scan-only
python3 tools/ble_probe.py --mask-vin
```

---

## 2-Second Zero-Gradle Build & Tests

Requires JDK 17 and Android SDK (`platforms;android-34`, `build-tools;34.0.0`):

```bash
bash scripts/run_java_tests.sh
python3 -m unittest discover -s tests/python -v
bash scripts/build_apk.sh
```

## License

Licensed under the [MIT License](./LICENSE). Always test safely and never interact with your phone while driving.
