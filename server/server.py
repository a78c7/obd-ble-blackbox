#!/usr/bin/env python3
"""
零第三方依赖私有云 OBD 数据接收、动态 UDS 通道下发与可选 Webhook 摘要推送服务（纯 Python 标准库）。

安全与数据完整性设计：
1. 默认仅监听 127.0.0.1:8791，推荐置于 Nginx / Caddy HTTPS 反向代理之后；
2. 强制通过环境变量 OBD_AUTH_TOKEN 注入鉴权密钥，源码零硬编码密钥；
3. 未携带正确 X-OBD-Token、未知路径或任何非 GET/POST 方法一律静默返回空体 HTTP 404（零指纹暴露）；
4. 强校验完整请求体字节数（防止弱网断连截断覆写完好 CSV），加锁并用临时文件 + os.replace 原子落盘；
5. 严格清洗 X-Trip-Id / X-Probe-Id / X-Device，彻底杜绝路径穿越与超大报文攻击；
6. 可选配置 OBD_WEBHOOK_URL（仅放行 http/https）在后台守护线程异步推送行程/摸底 JSON 摘要，绝不阻塞 Android 端响应。
"""

import argparse
import csv
import datetime
import io
import json
import math
import os
import queue
import re
import secrets
import statistics
import threading
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

SERVER_VERSION = "1.2.0"
SAFE_TRIP_FILE_RE = re.compile(r"^[0-9A-Za-z._-]{1,80}\.csv$")
SAFE_PROBE_FILE_RE = re.compile(r"^[0-9A-Za-z._-]{1,80}\.json$")


def _find_viewer_html() -> Optional[Path]:
    here = Path(__file__).resolve().parent
    for cand in (here / "viewer.html", here.parent / "viewer" / "index.html"):
        if cand.is_file():
            return cand
    return None

DEFAULT_CHANNELS: Dict[str, Any] = {
    "version": 1,
    "updated_at": "2026-12-17",
    "_note": "Android 客户端读取下方 uds_channels 数组动态追加只读 UDS 0x22 列（标准 OBD Mode 01 通道由车端位图自动协商）。",
    # 示例: {"id": "uds_oil_temp_c", "did": "F45C", "tx": "7E0", "rx": "7E8", "byte_offset": 0, "byte_len": 1, "scale": 1.0, "offset": -40.0, "signed": false}
    "uds_channels": [],
}


def safe_id(raw: str, prefix: str) -> str:
    """将外部传入的 ID 严格净化为安全文件名，防路径穿越。"""
    cleaned = re.sub(r"[^0-9A-Za-z._-]", "", raw or "")
    cleaned = cleaned.replace("..", "").strip("._-")[:64]
    if not cleaned:
        ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        cleaned = f"{prefix}_{ts}"
    return cleaned


def normalize_webhook_url(raw: str) -> str:
    """仅放行合法的 http:// 或 https:// Webhook 地址，拒绝 file:// 等非 HTTP 协议。"""
    url = (raw or "").strip()
    if not url:
        return ""
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme.lower() not in ("http", "https") or not parsed.netloc:
        return ""
    return url


def atomic_write_bytes(target: Path, data: bytes) -> None:
    tmp = target.with_name(f".{target.name}.{threading.get_ident()}.tmp")
    tmp.write_bytes(data)
    os.replace(tmp, target)


def _to_float(v: Optional[str]) -> Optional[float]:
    if v is None:
        return None
    s = str(v).strip()
    if not s or s.lower() in ("none", "nan", "null", "--"):
        return None
    try:
        val = float(s)
        return None if math.isnan(val) or math.isinf(val) else val
    except ValueError:
        return None


def _pick_float(row: Dict[str, str], keys: Tuple[str, ...]) -> Optional[float]:
    for k in keys:
        if k in row:
            val = _to_float(row[k])
            if val is not None:
                return val
    return None


def summarize_trip_csv(csv_bytes: bytes, trip_id: str, device: str) -> Optional[Dict[str, Any]]:
    """
    轻量纯标准库行程 CSV 摘要计算（供 trip_uploaded Webhook 推送）。
    若 CSV 无实质数据（少于 2 行有效记录或无任何数值遥测）返回 None，避免空包噪声。
    """
    try:
        text = csv_bytes.decode("utf-8-sig", errors="replace")
        reader = csv.DictReader(io.StringIO(text))
        if not reader.fieldnames:
            return None
    except Exception:
        return None

    rows: List[Dict[str, Optional[float]]] = []
    has_telemetry = False
    for idx, raw in enumerate(reader):
        if not raw or all((v is None or str(v).strip() == "") for v in raw.values()):
            continue
        t_sec = _pick_float(raw, ("t_sec", "time_s", "elapsed_s"))
        map_kpa = _pick_float(raw, ("map_kpa", "map_hi_kpa", "pid_0B", "pid_87"))
        baro_kpa = _pick_float(raw, ("baro_kpa", "pid_33"))
        boost_bar = _pick_float(raw, ("boost_bar", "boost_rel_bar"))
        if boost_bar is None and map_kpa is not None:
            b0 = baro_kpa if baro_kpa is not None else 101.3
            boost_bar = round((map_kpa - b0) / 100.0, 3)

        item: Dict[str, Optional[float]] = {
            "t_sec": t_sec if t_sec is not None else float(idx),
            "rpm": _pick_float(raw, ("rpm", "pid_0C")),
            "boost_bar": boost_bar,
            "timing_deg": _pick_float(raw, ("timing_deg", "pid_0E")),
            "iat_c": _pick_float(raw, ("iat_c", "cact_b1s1_c", "pid_77", "pid_68", "pid_0F")),
            "coolant_c": _pick_float(raw, ("coolant_c", "pid_05")),
            "oil_c": _pick_float(raw, ("oil_c", "pid_5C")),
            "throttle_pct": _pick_float(raw, ("throttle_pct", "pid_11")),
            "ltft_b1": _pick_float(raw, ("ltft_b1", "ltft_b1_pct", "pid_07")),
        }
        if any(item[k] is not None for k in ("rpm", "boost_bar", "timing_deg", "iat_c", "coolant_c", "oil_c", "ltft_b1")):
            has_telemetry = True
        rows.append(item)

    # 过滤空包 / 仅表头 / 单行占位文件，避免无意义 Webhook 噪声
    if len(rows) < 2 or not has_telemetry:
        return None

    def vals(key: str) -> List[float]:
        return [float(r[key]) for r in rows if r.get(key) is not None]

    t_vals = vals("t_sec")
    duration_s = round(max(t_vals) - min(t_vals), 1) if len(t_vals) >= 2 else 0.0
    boosts = vals("boost_bar")
    iats = vals("iat_c")
    coolants = vals("coolant_c")
    oils = vals("oil_c")
    ltfts = vals("ltft_b1")

    peak_boost_bar = round(max(boosts), 3) if boosts else None
    max_iat_c = round(max(iats), 1) if iats else None
    max_coolant_c = round(max(coolants), 1) if coolants else None
    max_oil_c = round(max(oils), 1) if oils else None
    median_ltft_pct = round(statistics.median(ltfts), 2) if ltfts else None

    # 高负荷转速上升段单步点火角骤降计数（<= -3.0°）
    ign_drops_count = 0
    prev_rpm: Optional[float] = None
    prev_ign: Optional[float] = None
    for r in rows:
        rv, iv = r.get("rpm"), r.get("timing_deg")
        if rv is None or iv is None:
            continue
        hi_load = (r.get("throttle_pct") is not None and r["throttle_pct"] >= 60.0) or (
            r.get("boost_bar") is not None and r["boost_bar"] >= 0.35
        )
        if prev_rpm is not None and prev_ign is not None and hi_load and rv > prev_rpm and (iv - prev_ign) <= -3.0:
            ign_drops_count += 1
        prev_rpm, prev_ign = rv, iv

    alerts: List[str] = []
    if max_coolant_c is not None and max_coolant_c >= 108.0:
        alerts.append(f"High coolant temp: {max_coolant_c:.1f}°C")
    if max_oil_c is not None and max_oil_c >= 125.0:
        alerts.append(f"High oil temp: {max_oil_c:.1f}°C")
    if max_iat_c is not None and max_iat_c >= 58.0:
        alerts.append(f"High intake temp (IAT): {max_iat_c:.1f}°C")
    if median_ltft_pct is not None and abs(median_ltft_pct) > 10.0:
        alerts.append(f"LTFT fuel trim drift: {median_ltft_pct:+.2f}%")
    if ign_drops_count > 0:
        alerts.append(f"Detected {ign_drops_count} sharp ignition timing drop(s) under load")

    return {
        "event": "trip_uploaded",
        "timestamp": datetime.datetime.now().isoformat(timespec="seconds"),
        "trip_id": trip_id,
        "device": device,
        "rows": len(rows),
        "duration_s": duration_s,
        "peak_boost_bar": peak_boost_bar,
        "max_iat_c": max_iat_c,
        "max_coolant_c": max_coolant_c,
        "max_oil_c": max_oil_c,
        "median_ltft_pct": median_ltft_pct,
        "ign_drops_count": ign_drops_count,
        "alerts": alerts,
        "ok": len(alerts) == 0,
    }


def _decode_sae_dtc(hi: int, lo: int) -> str:
    prefix = ("P", "C", "B", "U")[(hi >> 6) & 0x03]
    return f"{prefix}{(hi >> 4) & 0x03}{hi & 0x0F:X}{lo:02X}"


def _extract_raw_obd03_dtcs(raw: str) -> List[str]:
    if not raw or "NO DATA" in raw.upper():
        return []
    out: List[str] = []
    for ln in re.split(r"[\r\n]+", raw):
        hx = re.sub(r"[^0-9A-Fa-f]", "", ln).upper()
        if len(hx) < 7:
            continue
        body_hex = hx[3:] if len(hx) % 2 == 1 else (hx[8:] if len(hx) >= 10 and hx[0] in ("0", "1") else "")
        if not body_hex or len(body_hex) % 2 != 0:
            continue
        b = bytes.fromhex(body_hex)
        if not b:
            continue
        # 去单帧 PCI 字节
        if (b[0] >> 4) == 0 and 1 <= b[0] <= 7 and len(b) >= 1 + b[0]:
            b = b[1 : 1 + b[0]]
        if len(b) >= 4 and b[0] == 0x43:
            body = b[2:] if (len(b) - 2) % 2 == 0 else b[1:]
            for i in range(0, len(body) - 1, 2):
                if body[i] != 0 or body[i + 1] != 0:
                    out.append(_decode_sae_dtc(body[i], body[i + 1]))
    return out


def _extract_raw_uds1902_dtcs(raw: str) -> List[str]:
    if not raw or "NO DATA" in raw.upper():
        return []
    out: List[str] = []
    buf = bytearray()
    total_len: Optional[int] = None
    for ln in re.split(r"[\r\n]+", raw):
        hx = re.sub(r"[^0-9A-Fa-f]", "", ln).upper()
        if len(hx) < 7:
            continue
        body_hex = hx[3:] if len(hx) % 2 == 1 else (hx[8:] if len(hx) >= 10 and hx[0] in ("0", "1") else "")
        if not body_hex or len(body_hex) % 2 != 0:
            continue
        b = bytes.fromhex(body_hex)
        if not b:
            continue
        pci = (b[0] >> 4) & 0x0F
        if pci == 0 and 1 <= b[0] <= 7 and len(b) >= 1 + b[0]:
            sf = b[1 : 1 + b[0]]
            if len(sf) >= 3 and sf[0] == 0x7F and sf[2] == 0x78:
                continue
            buf = bytearray(sf)
            total_len = len(sf)
            break
        elif pci == 1 and len(b) >= 2:
            total_len = ((b[0] & 0x0F) << 8) | b[1]
            buf.extend(b[2:])
        elif pci == 2:
            buf.extend(b[1:])
    payload = bytes(buf[:total_len]) if total_len is not None else bytes(buf)
    if len(payload) >= 7 and payload[0] == 0x59 and payload[1] == 0x02:
        idx = 3
        while idx + 3 < len(payload):
            b0, b1, b2 = payload[idx], payload[idx + 1], payload[idx + 2]
            if b0 or b1 or b2:
                out.append(_decode_sae_dtc(b0, b1))
            idx += 4
    return out


def summarize_probe_json(raw_bytes: bytes, probe_id: str, device: str) -> Optional[Dict[str, Any]]:
    """
    从 Android 黑匣子或桌面 ble_probe.py 上传的摸底 JSON 中提取只读摘要（供 probe_uploaded Webhook 推送）。
    """
    try:
        data = json.loads(raw_bytes.decode("utf-8", errors="replace"))
    except Exception:
        return None
    if not isinstance(data, dict):
        return None

    voltage_str = str(
        data.get("voltage")
        or (data.get("adapter", {}) if isinstance(data.get("adapter"), dict) else {}).get("voltage")
        or ""
    ).strip()
    m_v = re.search(r"(\d+(?:\.\d+)?)", voltage_str)
    voltage_v = float(m_v.group(1)) if m_v else None

    ecus_summary: Dict[str, Dict[str, str]] = {}
    dtcs_seen: List[str] = []

    def add_dtc(code: str) -> None:
        if code and code not in dtcs_seen:
            dtcs_seen.append(code)

    # 兼容 Android 顶层 engine_7E0/tcu_7E1 以及桌面端 ecus.{engine_7E0,tcu_7E1}
    ecu_sources: Dict[str, Any] = {}
    if isinstance(data.get("ecus"), dict):
        ecu_sources.update(data["ecus"])
    for key in ("engine_7E0", "tcu_7E1"):
        if isinstance(data.get(key), dict) and key not in ecu_sources:
            ecu_sources[key] = data[key]

    for ecu_key, ecu_obj in ecu_sources.items():
        if not isinstance(ecu_obj, dict):
            continue
        info: Dict[str, str] = {}
        # Android 格式字段
        for field in ("part_no", "sw_ver", "hw_no", "odx_name"):
            if ecu_obj.get(field):
                info[field] = str(ecu_obj[field])
        # 桌面 ble_probe.py 格式字段 (ids.F187.text ...)
        if isinstance(ecu_obj.get("ids"), dict):
            did_map = {"F187": "part_no", "F189": "sw_ver", "F191": "hw_no", "F19E": "odx_name"}
            for did, field in did_map.items():
                entry = ecu_obj["ids"].get(did)
                if isinstance(entry, dict) and entry.get("text"):
                    info.setdefault(field, str(entry["text"]))
        if info:
            ecus_summary[ecu_key] = info

        if isinstance(ecu_obj.get("uds_dtcs"), list):
            for d in ecu_obj["uds_dtcs"]:
                if isinstance(d, dict) and d.get("sae_code"):
                    add_dtc(str(d["sae_code"]))
        if isinstance(ecu_obj.get("uds_active_dtc_raw"), str):
            for c in _extract_raw_uds1902_dtcs(ecu_obj["uds_active_dtc_raw"]):
                add_dtc(c)

    if isinstance(data.get("obd_dtcs"), dict):
        for group in data["obd_dtcs"].values():
            if isinstance(group, list):
                for c in group:
                    add_dtc(str(c))
    if isinstance(data.get("obd_03_raw"), str):
        for c in _extract_raw_obd03_dtcs(data["obd_03_raw"]):
            add_dtc(c)

    alerts: List[str] = []
    if voltage_v is not None and voltage_v < 11.8:
        alerts.append(f"Low battery voltage: {voltage_v:.2f}V")
    if dtcs_seen:
        alerts.append(f"Detected {len(dtcs_seen)} DTC(s): {', '.join(dtcs_seen[:5])}")

    return {
        "event": "probe_uploaded",
        "timestamp": datetime.datetime.now().isoformat(timespec="seconds"),
        "probe_id": probe_id,
        "device": device,
        "voltage": voltage_str,
        "voltage_v": voltage_v,
        "dtc_count": len(dtcs_seen),
        "dtcs": dtcs_seen,
        "ecus": ecus_summary,
        "alerts": alerts,
        "ok": len(alerts) == 0,
    }


class ServerConfig:
    def __init__(
        self,
        token: str,
        data_dir: Path,
        max_body_bytes: int = 10 * 1024 * 1024,
        webhook_url: str = "",
        webhook_secret: str = "",
        webhook_timeout: float = 5.0,
        enable_ui: bool = True,
    ):
        self.token = token
        self.data_dir = data_dir
        self.trips_dir = data_dir / "trips"
        self.probes_dir = data_dir / "probes"
        self.config_file = data_dir / "channels.json"
        self.max_body_bytes = max_body_bytes
        self.webhook_url = normalize_webhook_url(webhook_url)
        self.webhook_secret = (webhook_secret or "").strip()
        self.webhook_timeout = max(0.5, float(webhook_timeout))
        self.enable_ui = bool(enable_ui)
        self.viewer_html_path = _find_viewer_html()
        self.write_lock = threading.Lock()
        self._wh_lock = threading.Lock()
        self._wh_queue: "queue.Queue[Tuple[Any, bool]]" = queue.Queue(maxsize=256)
        self._wh_worker_started = False

    def ensure_webhook_worker(self) -> None:
        with self._wh_lock:
            if self._wh_worker_started:
                return
            self._wh_worker_started = True
            threading.Thread(
                target=_webhook_queue_loop,
                args=(self,),
                name="ObdWebhookWorker",
                daemon=True,
            ).start()

    def ensure_dirs(self) -> None:
        self.trips_dir.mkdir(parents=True, exist_ok=True)
        self.probes_dir.mkdir(parents=True, exist_ok=True)
        if not self.config_file.exists():
            self.config_file.write_text(
                json.dumps(DEFAULT_CHANNELS, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )


def _webhook_queue_loop(cfg: ServerConfig) -> None:
    """单工作线程顺序消费有界 Webhook 队列，避免批量补传时瞬间并发线程打爆下游。"""
    while True:
        payload_or_fn, quiet = cfg._wh_queue.get()
        payload: Optional[Dict[str, Any]] = None
        try:
            payload = payload_or_fn() if callable(payload_or_fn) else payload_or_fn
            if not payload:
                continue
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers = {
                "Content-Type": "application/json; charset=utf-8",
                "User-Agent": f"obd-ble-blackbox-server/{SERVER_VERSION}",
            }
            if cfg.webhook_secret:
                headers["X-OBD-Webhook-Secret"] = cfg.webhook_secret
            req = urllib.request.Request(cfg.webhook_url, data=body, headers=headers, method="POST")
            with urllib.request.urlopen(req, timeout=cfg.webhook_timeout) as resp:
                resp.read(256)
        except Exception as exc:
            if not quiet:
                ev = payload.get("event") if isinstance(payload, dict) else "unknown"
                ts = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
                print(f"[{ts}] [webhook] delivery failed ({ev}): {exc}", flush=True)
        finally:
            cfg._wh_queue.task_done()


def dispatch_webhook_async(
    cfg: ServerConfig,
    payload_or_fn: Any,
    quiet: bool = False,
) -> None:
    """投递至有界后台队列异步生成摘要并 POST 至下游 Webhook，绝不阻塞主请求，队列满时丢弃保护内存。"""
    if not cfg.webhook_url or payload_or_fn is None:
        return
    cfg.ensure_webhook_worker()
    try:
        cfg._wh_queue.put_nowait((payload_or_fn, quiet))
    except queue.Full:
        if not quiet:
            ts = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
            print(f"[{ts}] [webhook] queue full, dropping oldest/new event", flush=True)


class OBDThreadingServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, server_address: Tuple[str, int], config: ServerConfig, quiet: bool = False):
        self.obd_config = config
        self.quiet = quiet
        super().__init__(server_address, OBDHandler)


class OBDHandler(BaseHTTPRequestHandler):
    server_version = "nginx"
    sys_version = ""
    timeout = 30

    def send_error(self, code: int, message: Optional[str] = None, explain: Optional[str] = None) -> None:
        """统一覆写默认 HTML 错误页，确保 TRACE/PROPFIND/畸形方法同样返回空体 404，零服务指纹暴露。"""
        self._reject_404()

    @property
    def cfg(self) -> ServerConfig:
        return self.server.obd_config  # type: ignore[attr-defined]

    def log_message(self, fmt: str, *args: Any) -> None:
        if getattr(self.server, "quiet", False):
            return
        ts = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
        print(f"[{ts}] {self.address_string()} {fmt % args}", flush=True)

    def _authorized(self) -> bool:
        token = self.cfg.token
        if not token:
            return False
        supplied = self.headers.get("X-OBD-Token", "")
        return secrets.compare_digest(supplied, token)

    def _send_bytes(self, code: int, body: bytes, content_type: str) -> None:
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _send_json(self, code: int, obj: Dict[str, Any]) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self._send_bytes(code, body, "application/json; charset=utf-8")

    def _reject_404(self) -> None:
        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()

    # 所有非 GET/POST 方法一律静默返回 404，避免暴露 Python 501 默认 HTML 页面指纹
    def do_HEAD(self) -> None:
        self._reject_404()

    def do_PUT(self) -> None:
        self._reject_404()

    def do_DELETE(self) -> None:
        self._reject_404()

    def do_OPTIONS(self) -> None:
        self._reject_404()

    def do_PATCH(self) -> None:
        self._reject_404()

    def do_GET(self) -> None:
        path = self.path.split("?", 1)[0].rstrip("/") or "/"

        # 静态登录壳页 /ui 不含任何车辆数据，实际所有 /api/ui/* 数据接口均严格要求 X-OBD-Token
        if path == "/ui":
            if self.cfg.enable_ui and self.cfg.viewer_html_path and self.cfg.viewer_html_path.is_file():
                self._send_bytes(200, self.cfg.viewer_html_path.read_bytes(), "text/html; charset=utf-8")
                return
            self._reject_404()
            return

        if not self._authorized():
            self._reject_404()
            return

        if path in ("/", "/health"):
            trips = sorted(p.name for p in self.cfg.trips_dir.glob("*.csv"))
            probes = sorted(p.name for p in self.cfg.probes_dir.glob("*.json"))
            self._send_json(
                200,
                {
                    "ok": True,
                    "version": SERVER_VERSION,
                    "trips_count": len(trips),
                    "latest_trips": trips[-5:],
                    "probes_count": len(probes),
                    "latest_probes": probes[-5:],
                },
            )
            return

        if path == "/config":
            try:
                cfg_data = json.loads(self.cfg.config_file.read_text(encoding="utf-8"))
            except Exception:
                cfg_data = DEFAULT_CHANNELS
            self._send_json(200, cfg_data)
            return

        if path == "/api/ui/files":
            trips = sorted((p.name for p in self.cfg.trips_dir.glob("*.csv")), reverse=True)[:200]
            probes = sorted((p.name for p in self.cfg.probes_dir.glob("*.json")), reverse=True)[:200]
            self._send_json(200, {"ok": True, "trips": trips, "probes": probes})
            return

        if path.startswith("/api/ui/trip/"):
            fname = urllib.parse.unquote(path[len("/api/ui/trip/"):])
            if not SAFE_TRIP_FILE_RE.fullmatch(fname) or ".." in fname:
                self._reject_404()
                return
            target = (self.cfg.trips_dir / fname).resolve()
            if target.parent != self.cfg.trips_dir.resolve() or not target.is_file():
                self._reject_404()
                return
            self._send_bytes(200, target.read_bytes(), "text/csv; charset=utf-8")
            return

        if path.startswith("/api/ui/probe/"):
            fname = urllib.parse.unquote(path[len("/api/ui/probe/"):])
            if not SAFE_PROBE_FILE_RE.fullmatch(fname) or ".." in fname:
                self._reject_404()
                return
            target = (self.cfg.probes_dir / fname).resolve()
            if target.parent != self.cfg.probes_dir.resolve() or not target.is_file():
                self._reject_404()
                return
            self._send_bytes(200, target.read_bytes(), "application/json; charset=utf-8")
            return

        self._reject_404()

    def do_POST(self) -> None:
        if not self._authorized():
            self._reject_404()
            return

        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send_json(400, {"ok": False, "error": "invalid content-length"})
            return

        if length <= 0 or length > self.cfg.max_body_bytes:
            self._send_json(413, {"ok": False, "error": "payload size out of range"})
            return

        body = self.rfile.read(length)
        if len(body) != length:
            self._send_json(400, {"ok": False, "error": "incomplete request body"})
            return

        path = self.path.split("?", 1)[0].rstrip("/")
        device = safe_id(self.headers.get("X-Device", "unknown"), "dev")
        quiet = getattr(self.server, "quiet", False)

        if path == "/upload":
            trip_id = safe_id(self.headers.get("X-Trip-Id", ""), "trip")
            mode = (self.headers.get("X-Upload-Mode", "replace") or "replace").lower()
            target = self.cfg.trips_dir / f"{trip_id}.csv"
            meta_path = self.cfg.trips_dir / f"{trip_id}.meta.json"

            with self.cfg.write_lock:
                if mode == "append" and target.exists():
                    existing = target.read_bytes()
                    if len(existing) + len(body) > self.cfg.max_body_bytes:
                        self._send_json(413, {"ok": False, "error": "trip file size limit exceeded"})
                        return
                    full_csv_bytes = existing + body
                    atomic_write_bytes(target, full_csv_bytes)
                else:
                    full_csv_bytes = body
                    atomic_write_bytes(target, full_csv_bytes)

                size_now = target.stat().st_size
                meta = {
                    "trip_id": trip_id,
                    "device": device,
                    "updated_at": datetime.datetime.now().isoformat(timespec="seconds"),
                    "bytes": size_now,
                }
                atomic_write_bytes(
                    meta_path,
                    (json.dumps(meta, ensure_ascii=False, indent=2) + "\n").encode("utf-8"),
                )

            self._send_json(200, {"ok": True, "saved": target.name, "bytes": size_now})
            trip_state = (self.headers.get("X-Trip-State", "final") or "final").strip().lower()
            if self.cfg.webhook_url and trip_state != "active":
                dispatch_webhook_async(
                    self.cfg,
                    lambda b=full_csv_bytes, tid=trip_id, dev=device: summarize_trip_csv(b, tid, dev),
                    quiet=quiet,
                )
            return

        if path == "/probe":
            probe_id = safe_id(self.headers.get("X-Probe-Id", ""), "probe")
            target = self.cfg.probes_dir / f"{probe_id}.json"
            with self.cfg.write_lock:
                atomic_write_bytes(target, body)
            self._send_json(200, {"ok": True, "saved": target.name, "bytes": len(body)})
            if self.cfg.webhook_url:
                dispatch_webhook_async(
                    self.cfg,
                    lambda b=body, pid=probe_id, dev=device: summarize_probe_json(b, pid, dev),
                    quiet=quiet,
                )
            return

        self._reject_404()


def create_server(
    host: str,
    port: int,
    token: str,
    data_dir: Path,
    max_body_mb: int = 10,
    quiet: bool = False,
    webhook_url: str = "",
    webhook_secret: str = "",
    webhook_timeout: float = 5.0,
    enable_ui: bool = True,
) -> OBDThreadingServer:
    if not token:
        raise ValueError("OBD_AUTH_TOKEN is required and must not be empty")
    cfg = ServerConfig(
        token=token,
        data_dir=data_dir,
        max_body_bytes=max_body_mb * 1024 * 1024,
        webhook_url=webhook_url,
        webhook_secret=webhook_secret,
        webhook_timeout=webhook_timeout,
        enable_ui=enable_ui,
    )
    cfg.ensure_dirs()
    return OBDThreadingServer((host, port), cfg, quiet=quiet)


def main(argv: Optional[list] = None) -> None:
    parser = argparse.ArgumentParser(description="OBD BLE Blackbox 零依赖私有云接收服务端")
    parser.add_argument("--host", default=os.environ.get("OBD_BIND_HOST") or "127.0.0.1")
    parser.add_argument("--port", type=int, default=int(os.environ.get("OBD_BIND_PORT") or "8791"))
    parser.add_argument("--data-dir", default=os.environ.get("OBD_DATA_DIR") or "./data")
    parser.add_argument("--max-body-mb", type=int, default=int(os.environ.get("OBD_MAX_BODY_MB") or "10"))
    parser.add_argument("--webhook-url", default=os.environ.get("OBD_WEBHOOK_URL") or "")
    parser.add_argument("--webhook-timeout", type=float, default=float(os.environ.get("OBD_WEBHOOK_TIMEOUT") or "5"))
    parser.add_argument("--disable-ui", action="store_true", default=(os.environ.get("OBD_ENABLE_UI", "1").strip() in ("0", "false", "False")))
    args = parser.parse_args(argv)

    token = os.environ.get("OBD_AUTH_TOKEN", "").strip()
    if not token:
        raise SystemExit("ERROR: 必须通过环境变量 OBD_AUTH_TOKEN 设置鉴权密钥。")

    webhook_secret = os.environ.get("OBD_WEBHOOK_SECRET", "").strip()
    srv = create_server(
        host=args.host,
        port=args.port,
        token=token,
        data_dir=Path(args.data_dir),
        max_body_mb=args.max_body_mb,
        webhook_url=args.webhook_url,
        webhook_secret=webhook_secret,
        webhook_timeout=args.webhook_timeout,
        enable_ui=not args.disable_ui,
    )
    wh_note = "enabled" if srv.obd_config.webhook_url else "disabled"
    print(
        f"obd-ble-blackbox server v{SERVER_VERSION} listening on {args.host}:{args.port} "
        f"(data={Path(args.data_dir).resolve()}, webhook={wh_note})",
        flush=True,
    )
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()


if __name__ == "__main__":
    main()
