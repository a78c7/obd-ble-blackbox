#!/usr/bin/env python3
"""
零第三方依赖私有云 OBD 数据接收与动态 UDS 通道下发服务（纯 Python 标准库）。

安全与数据完整性设计：
1. 默认仅监听 127.0.0.1:8791，推荐置于 Nginx / Caddy HTTPS 反向代理之后；
2. 强制通过环境变量 OBD_AUTH_TOKEN 注入鉴权密钥，源码零硬编码密钥；
3. 未携带正确 X-OBD-Token、未知路径或任何非 GET/POST 方法一律静默返回空体 HTTP 404（零指纹暴露）；
4. 强校验完整请求体字节数（防止弱网断连截断覆写完好 CSV），加锁并用临时文件 + os.replace 原子落盘；
5. 严格清洗 X-Trip-Id / X-Probe-Id / X-Device，彻底杜绝路径穿越与超大报文攻击。
"""

import argparse
import datetime
import json
import os
import re
import secrets
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

SERVER_VERSION = "1.0.0"

DEFAULT_CHANNELS: Dict[str, Any] = {
    "version": 1,
    "updated_at": "2026-12-11",
    "poll_interval_ms": 200,
    "upload_interval_sec": 60,
    "channels": [
        {"id": "rpm", "name": "发动机转速", "cmd": "010C", "unit": "rpm", "type": "std_u16_div4"},
        {"id": "map_kpa", "name": "进气歧管绝对压力", "cmd": "0187", "unit": "kPa", "type": "ext_map"},
        {"id": "boost_ctrl", "name": "涡轮增压目标/实际压力", "cmd": "0170", "unit": "kPa", "type": "ext_boost"},
        {"id": "baro_kpa", "name": "大气压力", "cmd": "0133", "unit": "kPa", "type": "std_u8"},
        {"id": "timing_deg", "name": "点火提前角", "cmd": "010E", "unit": "deg", "type": "std_timing"},
        {"id": "iat_c", "name": "进气/中冷后温度", "cmd": "0177", "unit": "C", "type": "ext_temp"},
        {"id": "coolant_c", "name": "冷却液温度", "cmd": "0105", "unit": "C", "type": "std_temp"},
        {"id": "oil_c", "name": "机油温度", "cmd": "015C", "unit": "C", "type": "std_temp"},
        {"id": "egt_c", "name": "三元/排气温度", "cmd": "013C", "unit": "C", "type": "std_cat_temp"},
        {"id": "throttle_pct", "name": "节气门开度", "cmd": "0111", "unit": "%", "type": "std_pct"},
        {"id": "pedal_pct", "name": "油门踏板", "cmd": "0149", "unit": "%", "type": "std_pct"},
        {"id": "load_pct", "name": "计算负荷", "cmd": "0104", "unit": "%", "type": "std_pct"},
        {"id": "speed_kmh", "name": "车速", "cmd": "010D", "unit": "km/h", "type": "std_u8"},
        {"id": "lambda1", "name": "宽域空燃比 Lambda", "cmd": "0134", "unit": "lambda", "type": "std_lambda"},
        {"id": "rail_kpa", "name": "高压油轨压力", "cmd": "016D", "unit": "kPa", "type": "ext_rail"},
        {"id": "tq_pct", "name": "实际扭矩百分比", "cmd": "0162", "unit": "%", "type": "std_torque_pct"},
        {"id": "tq_ref", "name": "参考峰值扭矩", "cmd": "0163", "unit": "Nm", "type": "std_u16"},
        {"id": "stft_b1", "name": "短期燃油修正 B1", "cmd": "0106", "unit": "%", "type": "std_ft"},
        {"id": "ltft_b1", "name": "长期燃油修正 B1", "cmd": "0107", "unit": "%", "type": "std_ft"},
    ],
    # Android 客户端当前读取 uds_channels 动态追加 UDS 0x22 只读列：
    # 示例: {"id": "uds_oil_temp_c", "did": "F45C", "scale": 1.0, "offset": -40.0, "signed": false}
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


def atomic_write_bytes(target: Path, data: bytes) -> None:
    tmp = target.with_name(f".{target.name}.{threading.get_ident()}.tmp")
    tmp.write_bytes(data)
    os.replace(tmp, target)


class ServerConfig:
    def __init__(self, token: str, data_dir: Path, max_body_bytes: int = 10 * 1024 * 1024):
        self.token = token
        self.data_dir = data_dir
        self.trips_dir = data_dir / "trips"
        self.probes_dir = data_dir / "probes"
        self.config_file = data_dir / "channels.json"
        self.max_body_bytes = max_body_bytes
        self.write_lock = threading.Lock()

    def ensure_dirs(self) -> None:
        self.trips_dir.mkdir(parents=True, exist_ok=True)
        self.probes_dir.mkdir(parents=True, exist_ok=True)
        if not self.config_file.exists():
            self.config_file.write_text(
                json.dumps(DEFAULT_CHANNELS, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )


class OBDThreadingServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, server_address: Tuple[str, int], config: ServerConfig, quiet: bool = False):
        self.obd_config = config
        self.quiet = quiet
        super().__init__(server_address, OBDHandler)


class OBDHandler(BaseHTTPRequestHandler):
    server_version = "nginx"
    sys_version = ""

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

    def _send_json(self, code: int, obj: Dict[str, Any]) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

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
        if not self._authorized():
            self._reject_404()
            return

        path = self.path.split("?", 1)[0].rstrip("/") or "/"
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
        # 严格校验完整接收字节数，防止弱网半途断连截断覆写已有完好行程 CSV
        if len(body) != length:
            self._send_json(400, {"ok": False, "error": "incomplete request body"})
            return

        path = self.path.split("?", 1)[0].rstrip("/")
        device = safe_id(self.headers.get("X-Device", "unknown"), "dev")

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
                    atomic_write_bytes(target, existing + body)
                else:
                    atomic_write_bytes(target, body)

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
            return

        if path == "/probe":
            probe_id = safe_id(self.headers.get("X-Probe-Id", ""), "probe")
            target = self.cfg.probes_dir / f"{probe_id}.json"
            with self.cfg.write_lock:
                atomic_write_bytes(target, body)
            self._send_json(200, {"ok": True, "saved": target.name, "bytes": len(body)})
            return

        self._reject_404()


def create_server(
    host: str,
    port: int,
    token: str,
    data_dir: Path,
    max_body_mb: int = 10,
    quiet: bool = False,
) -> OBDThreadingServer:
    if not token:
        raise ValueError("OBD_AUTH_TOKEN is required and must not be empty")
    cfg = ServerConfig(token=token, data_dir=data_dir, max_body_bytes=max_body_mb * 1024 * 1024)
    cfg.ensure_dirs()
    return OBDThreadingServer((host, port), cfg, quiet=quiet)


def main(argv: Optional[list] = None) -> None:
    parser = argparse.ArgumentParser(description="OBD BLE Blackbox 零依赖私有云接收服务端")
    parser.add_argument("--host", default=os.environ.get("OBD_BIND_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("OBD_BIND_PORT", "8791")))
    parser.add_argument("--data-dir", default=os.environ.get("OBD_DATA_DIR", "./data"))
    parser.add_argument("--max-body-mb", type=int, default=int(os.environ.get("OBD_MAX_BODY_MB", "10")))
    args = parser.parse_args(argv)

    token = os.environ.get("OBD_AUTH_TOKEN", "").strip()
    if not token:
        raise SystemExit("ERROR: 必须通过环境变量 OBD_AUTH_TOKEN 设置鉴权密钥。")

    srv = create_server(
        host=args.host,
        port=args.port,
        token=token,
        data_dir=Path(args.data_dir),
        max_body_mb=args.max_body_mb,
    )
    print(
        f"obd-ble-blackbox server v{SERVER_VERSION} listening on {args.host}:{args.port} (data={Path(args.data_dir).resolve()})",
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
