#!/usr/bin/env python3
"""
跨平台（macOS / Linux / Windows）桌面端 BLE OBD 纯只读摸底工具。

核心特性：
1. 强制只读安全围栏（obd_common.assert_readonly_command）：所有发送指令逐条白名单校验，绝不写入 ECU；
2. 兼容主流 BLE OBD 透传串口 UUID (18F0/2AF0/2AF1、FFF0/FFF1/FFF2、Nordic UART、Microchip 及动态探测)；
3. 自动抓取发动机 ECU (7E0->7E8) 与变速箱 TCU (7E1->7E9) 身份证、ASAM/ODX 字典名、刷写计数、
   标准/UDS 故障码及全量 Mode 01 支持位图与实时快照（含国六 B / 欧六扩展 PID）；
4. 支持 --mask-vin 自动打码 VIN 后 6 位，便于安全分享排查报告。
"""

import argparse
import asyncio
import datetime
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

try:
    from bleak import BleakClient, BleakScanner
except ImportError:
    BleakClient = None  # type: ignore[assignment]
    BleakScanner = None  # type: ignore[assignment]

from obd_common import (
    KNOWN_UART_PROFILES,
    assert_readonly_command,
    bytes_to_readable,
    decode_flash_counter,
    decode_mode01_pid,
    decode_mode02_pid,
    decode_readiness_0101,
    decode_supported_pids,
    mask_vin,
    parse_isotp_payload,
    parse_obd_dtcs,
    parse_uds_1902,
)

# 常见标准 UDS 0x22 身份与刷写计数 DID（纯只读查询）
UDS_ID_DIDS: List[Tuple[str, str]] = [
    ("F187", "ECU Spare Part Number (备件号)"),
    ("F189", "ECU Software Version (软件版本)"),
    ("F191", "ECU Hardware Part Number (硬件零件号)"),
    ("F1A3", "ECU Hardware Version (硬件版本)"),
    ("F197", "System Name (系统/发动机代号)"),
    ("F19E", "ASAM/ODX Identifier (ODX 字典名)"),
    ("F1A2", "ASAM/ODX Version (ODX 版本)"),
    ("F190", "VIN (车架号)"),
    ("F18C", "ECU Serial Number (序列号)"),
    ("0407", "Programming Counter (刷写计数器 0407)"),
    ("0408", "Successful Programming Counter (成功刷写计数 0408)"),
    ("F15B", "Fingerprint Record (编程指纹记录)"),
]

SNAPSHOT_PIDS: List[int] = [
    0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11,
    0x23, 0x24, 0x33, 0x34, 0x3C, 0x42, 0x44, 0x46, 0x49, 0x59, 0x5C,
    0x62, 0x63, 0x68, 0x6D, 0x70, 0x77, 0x78, 0x87,
]


class BLEElm327:
    """带硬性只读安全围栏的 BLE ELM327/STN 会话客户端。"""

    def __init__(self, client: Any, notify_uuid: str, write_uuid: str, write_with_response: bool):
        self.client = client
        self.notify_uuid = notify_uuid
        self.write_uuid = write_uuid
        self.write_with_response = write_with_response
        self._buf = bytearray()
        self._done = asyncio.Event()

    async def start(self) -> None:
        await self.client.start_notify(self.notify_uuid, self._on_notify)

    async def stop(self) -> None:
        try:
            await self.client.stop_notify(self.notify_uuid)
        except Exception:
            pass

    def _on_notify(self, _sender: Any, data: bytearray) -> None:
        self._buf.extend(data)
        if b">" in self._buf:
            self._done.set()

    async def cmd(self, text: str, timeout: float = 3.0) -> str:
        safe_cmd = assert_readonly_command(text)
        self._buf.clear()
        self._done.clear()
        payload = (safe_cmd + "\r").encode("ascii")
        for i in range(0, len(payload), 20):
            chunk = payload[i : i + 20]
            try:
                await self.client.write_gatt_char(
                    self.write_uuid, chunk, response=self.write_with_response
                )
            except Exception:
                self.write_with_response = not self.write_with_response
                await self.client.write_gatt_char(
                    self.write_uuid, chunk, response=self.write_with_response
                )
        try:
            await asyncio.wait_for(self._done.wait(), timeout=timeout)
        except asyncio.TimeoutError:
            pass
        raw = self._buf.decode("latin-1", errors="ignore")
        raw = raw.replace("\r", "\n").replace(">", "").strip()
        return "\n".join(ln.strip() for ln in raw.splitlines() if ln.strip())


async def scan_obd_adapters(timeout: float = 8.0, name_filter: str = "") -> List[Tuple[int, int, Any, str, List[str]]]:
    if BleakScanner is None:
        raise RuntimeError("请先安装 bleak: pip install bleak")
    devices = await BleakScanner.discover(timeout=timeout, return_adv=True)
    known_svcs = {p[0].lower() for p in KNOWN_UART_PROFILES}
    candidates = []
    filt = name_filter.strip().lower()
    for _addr, (dev, adv) in devices.items():
        name = (dev.name or adv.local_name or "").strip()
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        low = name.lower()
        if filt and filt not in low:
            continue
        score = 0
        if "vlinker" in low:
            score += 100
        if "obdlink" in low or "vgate" in low or "veepeak" in low or "carista" in low:
            score += 80
        if "obd" in low or "elm327" in low or "ios-vlink" in low:
            score += 50
        if any(u in known_svcs for u in uuids):
            score += 60
        if filt:
            score += 50
        if score > 0:
            candidates.append((score, adv.rssi or -999, dev, name or "(Unnamed BLE)", uuids))
    candidates.sort(key=lambda x: (x[0], x[1]), reverse=True)
    return candidates


def resolve_uart_chars(client: Any) -> Tuple[str, str, bool]:
    all_chars = {}
    for svc in client.services:
        for ch in svc.characteristics:
            all_chars[ch.uuid.lower()] = ch

    for _svc_u, notify_u, write_u in KNOWN_UART_PROFILES:
        if notify_u in all_chars and write_u in all_chars:
            wch = all_chars[write_u]
            use_resp = "write-without-response" not in wch.properties
            return notify_u, write_u, use_resp

    # 动态兜底：在同一 GATT Service 内匹配成对的 notify/indicate + write 特征，避免跨服务错配
    for svc in client.services:
        if svc.uuid.lower().startswith(("00001800", "00001801", "0000180a", "0000180f")):
            continue
        notify_u = None
        write_u = None
        use_resp = False
        for ch in svc.characteristics:
            props = set(ch.properties)
            if not notify_u and ("notify" in props or "indicate" in props):
                notify_u = ch.uuid
            if not write_u and ("write-without-response" in props or "write" in props):
                write_u = ch.uuid
                use_resp = "write-without-response" not in props
        if notify_u and write_u:
            return notify_u, write_u, use_resp
    raise RuntimeError("未找到可用的 BLE 串口 Notify/Write 特征通道。")


async def probe_ecu_uds(
    elm: BLEElm327,
    tx_hdr: str,
    rx_hdr: str,
    label: str,
    do_mask_vin: bool = False,
) -> Dict[str, Any]:
    res: Dict[str, Any] = {"label": label, "tx": tx_hdr, "rx": rx_hdr, "ids": {}, "uds_dtcs": []}
    await elm.cmd(f"ATSH {tx_hdr}")
    await elm.cmd(f"ATCRA {rx_hdr}")

    for did, desc in UDS_ID_DIDS:
        raw = await elm.cmd(f"22 {did[:2]} {did[2:]}", timeout=3.0)
        payload = parse_isotp_payload(raw, expected_header=rx_hdr)
        if len(payload) >= 3 and payload[0] == 0x62 and payload[1] == int(did[:2], 16) and payload[2] == int(did[2:], 16):
            val_bytes = payload[3:]
            text = bytes_to_readable(val_bytes)
            hex_str = " ".join(f"{x:02X}" for x in val_bytes)
            if did == "F190" and do_mask_vin:
                text = mask_vin(text)
                hex_str = "(masked)"
            entry: Dict[str, Any] = {"desc": desc, "text": text, "hex": hex_str}
            if did in ("0407", "0408"):
                entry["flash_counter"] = decode_flash_counter(val_bytes)
            res["ids"][did] = entry

    raw_dtc = await elm.cmd("19 02 FF", timeout=3.5)
    payload_dtc = parse_isotp_payload(raw_dtc, expected_header=rx_hdr)
    res["uds_dtcs"] = parse_uds_1902(payload_dtc)
    return res


def render_probe_markdown(report: Dict[str, Any]) -> str:
    lines = [
        f"# BLE OBD Read-Only Vehicle Probe Report ({report['timestamp']})",
        "",
        "> Pure Read-Only Query Report — No ECU write/clear/flash commands were sent.",
        "",
        f"- **Adapter**: `{report['adapter'].get('ati', '')}` / `{report['adapter'].get('sti', '')}`",
        f"- **Battery Voltage**: `{report['adapter'].get('voltage', '')}` | **Protocol**: `{report['adapter'].get('protocol', '')}`",
        f"- **Supported Mode 01 PIDs**: `{len(report.get('supported_mode01_pids', []))}` PIDs",
        "",
        "## 1. Engine ECM & Transmission TCM Identification (UDS 0x22)",
    ]
    for ecu_key in ("engine_7E0", "tcu_7E1"):
        ecu = report.get("ecus", {}).get(ecu_key, {})
        lines.append(f"### {ecu.get('label', ecu_key)} (`{ecu.get('tx', '')}`)")
        ids = ecu.get("ids", {})
        if not ids:
            lines.append("- No UDS response (ensure ignition ON or engine running).")
        else:
            for did, info in ids.items():
                extra = ""
                if "flash_counter" in info and info["flash_counter"].get("u16_values"):
                    extra = f" | counters={info['flash_counter']['u16_values']}"
                lines.append(f"- `{did}` {info['desc']}: `{info['text']}`{extra}")
        dtcs = ecu.get("uds_dtcs", [])
        lines.append(f"- **UDS DTCs**: `{len(dtcs)}`")
        for d in dtcs:
            lines.append(
                f"  - `{d['sae_code']}` (raw `{d['raw_hex']}`, status `{d['status']}`, active={d['active']}, confirmed={d['confirmed']})"
            )

    lines.append("")
    lines.append("## 2. Emissions Readiness (Mode 01 01) & Standard OBD-II DTCs (Mode 03 / 07 / 0A)")
    rd = report.get("readiness")
    if isinstance(rd, dict) and rd:
        lines.append(
            f"- **MIL (Check Engine Light)**: `{'ON' if rd.get('mil_on') else 'OFF'}` | "
            f"**Stored DTC Count**: `{rd.get('dtc_count', 0)}` | "
            f"**Monitors Ready**: `{'YES' if rd.get('all_ready') else 'INCOMPLETE'}`"
        )
        inc = rd.get("incomplete_monitors", [])
        if inc:
            lines.append(f"- **Incomplete Monitors**: `{', '.join(inc)}`")
    for k in ("confirmed", "pending", "permanent"):
        codes = report.get("obd_dtcs", {}).get(k, [])
        lines.append(f"- **{k}**: `{', '.join(codes) if codes else 'None'}`")

    ff = report.get("freeze_frame", {})
    if ff:
        lines.append("")
        lines.append("## 3. Freeze Frame Snapshot (Mode 02)")
        for pid_hex, item in ff.items():
            lines.append(f"- `{pid_hex}` {item['name']}: **{item['value']} {item['unit']}**".rstrip())

    lines.append("")
    lines.append("## 4. Mode 01 Live Snapshot")
    for pid_hex, item in report.get("mode01_snapshot", {}).items():
        if "value" in item:
            lines.append(f"- `{pid_hex}` {item['name']}: **{item['value']} {item['unit']}**")

    lines.append("")
    return "\n".join(lines)


async def run_probe(args: argparse.Namespace) -> int:
    if BleakClient is None or BleakScanner is None:
        print("ERROR: 缺少依赖 bleak，请执行: pip install bleak", file=sys.stderr)
        return 1

    target_dev = None
    target_name = args.address or ""

    if args.address:
        target_dev = args.address
    else:
        print(f"[1/5] 正在扫描附近的 BLE OBD 适配器（等待 {args.timeout:.0f} 秒）...")
        candidates = await scan_obd_adapters(timeout=args.timeout, name_filter=args.name)
        if not candidates:
            print("❌ 未发现 BLE OBD 适配器。请确认盒子已插电亮灯且系统蓝牙已授权。")
            return 1
        for score, rssi, dev, name, _uuids in candidates[:8]:
            print(f"   - {name:24s} | addr={dev.address} | RSSI={rssi} dBm | score={score}")
        if args.scan_only:
            return 0
        target_dev = candidates[0][2]
        target_name = candidates[0][3]

    print(f"[2/5] 正在连接 {target_name} ...")
    report: Dict[str, Any] = {
        "timestamp": datetime.datetime.now().isoformat(timespec="seconds"),
        "device": {"name": target_name},
        "adapter": {},
        "mode09": {},
        "ecus": {},
        "readiness": {},
        "obd_dtcs": {},
        "freeze_frame": {},
        "supported_mode01_pids": [],
        "mode01_snapshot": {},
    }

    async with BleakClient(target_dev, timeout=15.0) as client:
        notify_u, write_u, use_resp = resolve_uart_chars(client)
        print(f"   已匹配 GATT 串口通道: notify={notify_u} write={write_u}")
        elm = BLEElm327(client, notify_u, write_u, use_resp)
        await elm.start()

        print("[3/5] 初始化 ELM327 / STN 只读会话...")
        report["adapter"]["atz"] = await elm.cmd("ATZ", timeout=3.0)
        await asyncio.sleep(0.3)
        for init_cmd in ("ATE0", "ATL0", "ATS0", "ATH1", "ATCAF1"):
            await elm.cmd(init_cmd)
        proto_cmd = {"can11_500": "ATSP6", "can29_500": "ATSP7", "auto": "ATSP0"}[args.protocol]
        await elm.cmd(proto_cmd)
        # 放宽超时以完整等待 UDS 7F 22 78 (Response Pending) 之后的真实响应
        await elm.cmd("ATSTFF")
        await elm.cmd("ATAT0")

        report["adapter"]["ati"] = await elm.cmd("ATI")
        report["adapter"]["sti"] = await elm.cmd("STI")
        report["adapter"]["voltage"] = await elm.cmd("ATRV")
        report["adapter"]["protocol"] = await elm.cmd("ATDP")
        print(f"   适配器: {report['adapter']['ati']} | 电压={report['adapter']['voltage']}")

        print("[4/5] 读取 Mode 09 / 故障码与 ECU & TCU UDS 身份证...")
        for pid, name in (("02", "VIN"), ("04", "CALID"), ("06", "CVN"), ("0A", "ECU_NAME")):
            raw = await elm.cmd(f"09 {pid}", timeout=3.0)
            payload = parse_isotp_payload(raw)
            if len(payload) >= 3 and payload[0] == 0x49 and payload[1] == int(pid, 16):
                body = payload[3:]
                text = bytes_to_readable(body)
                hex_str = " ".join(f"{x:02X}" for x in body)
                if name == "VIN" and args.mask_vin:
                    text = mask_vin(text)
                    hex_str = "(masked)"
                report["mode09"][name] = {"text": text, "hex": hex_str}

        # Mode 01 01 排放就绪状态与故障灯状态（年检/二手车体检核心）
        raw_0101 = await elm.cmd("01 01", timeout=2.5)
        rd = decode_readiness_0101(parse_isotp_payload(raw_0101))
        if rd:
            report["readiness"] = rd

        for mode, label in (("03", "confirmed"), ("07", "pending"), ("0A", "permanent")):
            raw = await elm.cmd(mode, timeout=3.0)
            payload = parse_isotp_payload(raw)
            report["obd_dtcs"][label] = parse_obd_dtcs(int(mode, 16) + 0x40, payload)

        # 若亮故障灯或存在故障码，顺带纯只读读取 Mode 02 冻结帧上下文（记录故障发生瞬间的工况）
        has_dtc = bool(rd and (rd.get("mil_on") or rd.get("dtc_count", 0) > 0)) or any(
            report["obd_dtcs"].get(k) for k in ("confirmed", "pending")
        )
        if has_dtc:
            for ff_pid in (0x02, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0F):
                raw_ff = await elm.cmd(f"02 {ff_pid:02X} 00", timeout=2.0)
                dec_ff = decode_mode02_pid(ff_pid, parse_isotp_payload(raw_ff))
                if dec_ff:
                    report["freeze_frame"][f"0x{ff_pid:02X}"] = dec_ff

        # 先检测当前车辆是否为 11-bit CAN (7E8 响应)，避免 --protocol auto 在 29-bit 车型上错发 11-bit ATSH 7E0/7DF
        probe_0100 = await elm.cmd("01 00", timeout=2.5)
        is_11bit = (args.protocol == "can11_500") or (
            args.protocol == "auto" and bool(parse_isotp_payload(probe_0100, expected_header="7E8"))
        )

        if is_11bit:
            report["ecus"]["engine_7E0"] = await probe_ecu_uds(
                elm, "7E0", "7E8", "Engine Control Module (ECM)", do_mask_vin=args.mask_vin
            )
            report["ecus"]["tcu_7E1"] = await probe_ecu_uds(
                elm, "7E1", "7E9", "Transmission Control Module (TCM)", do_mask_vin=args.mask_vin
            )
            await elm.cmd("ATSH 7DF")
            await elm.cmd("ATCRA")

        print("[5/5] 扫描全量 Mode 01 支持位图并采集当前只读快照...")
        await elm.cmd("ATAT2")
        supported: List[int] = []
        for base in (0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0):
            raw = await elm.cmd(f"01 {base:02X}", timeout=2.5)
            payload = parse_isotp_payload(raw)
            part = decode_supported_pids(base, payload)
            if not part:
                break
            supported.extend(sorted(part))
            if (base + 0x20) not in part:
                break
        report["supported_mode01_pids"] = [f"0x{p:02X}" for p in supported]

        for pid in SNAPSHOT_PIDS:
            if pid not in supported:
                continue
            raw = await elm.cmd(f"01 {pid:02X}", timeout=1.8)
            payload = parse_isotp_payload(raw)
            dec = decode_mode01_pid(pid, payload)
            if dec:
                report["mode01_snapshot"][f"0x{pid:02X}"] = dec

        await elm.stop()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    json_path = out_dir / f"probe_{ts}.json"
    md_path = out_dir / f"probe_{ts}.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(render_probe_markdown(report), encoding="utf-8")
    print(f"\n✅ 纯只读摸底完成！\n   JSON: {json_path}\n   报告: {md_path}")
    return 0


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="跨平台 BLE OBD 纯只读 ECU/TCU 身份证与 Mode 01 位图摸底工具")
    parser.add_argument("--scan-only", action="store_true", help="仅扫描附近 BLE OBD 设备，不连接")
    parser.add_argument("--address", default="", help="直接指定 BLE MAC (Linux/Windows) 或 UUID (macOS)")
    parser.add_argument("--name", default="", help="按蓝牙名称关键字过滤设备（如 vLinker）")
    parser.add_argument("--timeout", type=float, default=8.0, help="蓝牙扫描超时秒数（默认 8）")
    parser.add_argument(
        "--protocol",
        choices=("can11_500", "can29_500", "auto"),
        default="can11_500",
        help="CAN 总线协议（默认 can11_500，通用兼容可选 auto）",
    )
    parser.add_argument("--mask-vin", action="store_true", help="保存报告时对 VIN 后 6 位脱敏打码")
    parser.add_argument("--out-dir", default="./reports", help="报告输出目录（默认 ./reports）")
    args = parser.parse_args(argv)
    return asyncio.run(run_probe(args))


if __name__ == "__main__":
    sys.exit(main())
