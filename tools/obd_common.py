#!/usr/bin/env python3
"""
纯标准库 OBD-II / UDS 只读协议公共模块（供 ble_probe.py 与单元测试共用）。

特性：
1. 硬性只读命令白名单 (assert_readonly_command)，彻底拦截任何写入/刷写/清码/解锁指令；
2. 兼容 11-bit (7E8) 与 29-bit (18DAF110) CAN ISO-TP 单帧/多帧重组，自动跳过 UDS 7F xx 78 Pending 帧；
3. 完整支持经典 OBD-II 与国六 B / 欧六扩展 Mode 01 PID (0x34/0x3C/0x62+0x63/0x68/0x6D/0x70/0x77/0x78/0x87)；
4. 内置 Mode 09 / Mode 03-07-0A / UDS 0x19 02 / UDS 0x22 / 刷写计数器解析。
"""

import re
from typing import Any, Dict, List, Optional, Set, Tuple

# 主流 BLE OBD 透传串口 UUID 候选（按优先级匹配）
KNOWN_UART_PROFILES: List[Tuple[str, str, str]] = [
    # 1. Vgate vLinker MC+ / FD+ / BM+ 标准 18F0 透传通道
    (
        "000018f0-0000-1000-8000-00805f9b34fb",
        "00002af0-0000-1000-8000-00805f9b34fb",  # Notify (RX)
        "00002af1-0000-1000-8000-00805f9b34fb",  # Write  (TX)
    ),
    # 2. 通用 ELM327 / Vgate BLE FFF0 通道
    (
        "0000fff0-0000-1000-8000-00805f9b34fb",
        "0000fff1-0000-1000-8000-00805f9b34fb",
        "0000fff2-0000-1000-8000-00805f9b34fb",
    ),
    # 3. Nordic UART Service (NUS)
    (
        "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
        "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
        "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
    ),
    # 4. Microchip / ISSC 透传
    (
        "49535343-fe7d-4ae5-8fa9-9fafd205e455",
        "49535343-1e4d-4bd9-ba61-23c647249616",
        "49535343-8841-43f4-a8d4-ecbe34729bb3",
    ),
    # 5. STN 单特征双向透传
    (
        "e7810a71-73ae-499d-8c15-faa9aef0c3f2",
        "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
        "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
    ),
]

EXACT_AT_ST = {
    "ATZ", "ATWS", "ATD", "ATI", "ATRV", "ATDP", "ATDPN", "ATAL", "ATNL", "ATPC",
    "ATBI", "AT@1", "AT@2", "ATCRA",
    "STI", "STDI", "STSN", "STSL", "STFCP",
}

PARAM_AT_ST_PATTERNS = (
    re.compile(r"^AT[ELSH][01]$"),          # ATE0/1, ATL0/1, ATS0/1, ATH0/1 (封杀 ATSD)
    re.compile(r"^ATAT[012]$"),
    re.compile(r"^ATCAF[01]$"),
    re.compile(r"^ATCFC[01]$"),
    re.compile(r"^ATSP[0-9A-C]$"),
    re.compile(r"^ATTP[0-9A-C]$"),
    re.compile(r"^ATST[0-9A-F]{2}$"),
    re.compile(r"^ATSH[0-9A-F]{3,8}$"),
    re.compile(r"^ATCRA[0-9A-F]{3,8}$"),
    re.compile(r"^STP[0-9]{2}$"),           # 严格 STN 协议切换 (封杀 STPX 任意发帧)
    re.compile(r"^STCSEGR[01]$"),
    re.compile(r"^STCSEGT[01]$"),
    re.compile(r"^STPTOT[0-9A-F]{1,4}$"),
    re.compile(r"^STPTRX[0-9A-F]{1,4}$"),
)

# 严格只读十六进制 OBD / UDS 服务首字节白名单
ALLOWED_HEX_SERVICES = {"01", "02", "03", "06", "07", "09", "0A", "19", "22", "3E"}
ALLOWED_FRAME_HINT_SERVICES = {"01", "06", "09", "22"}


class ReadOnlyViolationError(ValueError):
    """拦截任何非只读/写入/清码/刷写指令的安全异常。"""


def assert_readonly_command(cmd: str) -> str:
    """校验待发送指令严格位于只读白名单内并返回不含控制字符的单行指令，否则抛出 ReadOnlyViolationError。"""
    if not cmd:
        raise ReadOnlyViolationError("空命令被只读安全围栏拦截")
    if any(ord(ch) < 0x20 or ord(ch) >= 0x7F for ch in cmd):
        raise ReadOnlyViolationError("包含非法控制字符/换行符的命令被只读安全围栏拦截")

    trimmed = cmd.strip().upper()
    if not trimmed:
        raise ReadOnlyViolationError("空命令被只读安全围栏拦截")
    compact = trimmed.replace(" ", "")

    if compact.startswith("AT") or compact.startswith("ST"):
        if compact in EXACT_AT_ST or any(pat.match(compact) for pat in PARAM_AT_ST_PATTERNS):
            return compact
        raise ReadOnlyViolationError(f"未在严格只读白名单中的 AT/ST 命令被拦截: {trimmed}")

    if not re.fullmatch(r"[0-9A-F]+", compact) or len(compact) < 2:
        raise ReadOnlyViolationError(f"非法十六进制 OBD/UDS 命令: {trimmed}")

    if len(compact) % 2 == 1:
        if compact[:2] not in ALLOWED_FRAME_HINT_SERVICES or compact[-1] == "0":
            raise ReadOnlyViolationError(f"非法奇数长度命令: {trimmed}")

    sid = compact[:2]
    if sid == "10":
        if compact == "1001":
            return compact
        raise ReadOnlyViolationError(f"非默认诊断会话命令被拦截: {trimmed}")

    if sid not in ALLOWED_HEX_SERVICES:
        raise ReadOnlyViolationError(f"高危/非只读服务 0x{sid} 被只读安全围栏拦截: {trimmed}")

    return compact


def _is_response_pending(frame: bytes) -> bool:
    if len(frame) >= 4 and (frame[0] & 0xF0) == 0x00 and frame[1] == 0x7F and frame[3] == 0x78:
        return True
    return len(frame) >= 3 and frame[0] == 0x7F and frame[2] == 0x78


def parse_can_frames(raw_text: str) -> Dict[str, bytes]:
    """
    解析开启 ATH1 后的 CAN ISO-TP 单帧与多帧文本，返回 {can_id: payload_bytes}。
    支持 11-bit (如 7E8/7E9) 与 29-bit (如 18DAF110) CAN ID，自动跳过 UDS 7F xx 78 Pending 帧。
    """
    if not raw_text:
        return {}

    ignore_tokens = (
        "SEARCHING", "NO DATA", "STOPPED", "UNABLE TO CONNECT",
        "BUS INIT", "CAN ERROR", "BUFFER FULL", "OK", "?", ">",
    )

    by_can: Dict[str, List[bytes]] = {}
    for ln in re.split(r"[\r\n]+", raw_text):
        ln = ln.replace(">", "").strip().upper()
        if not ln:
            continue
        if any(ln.startswith(tok) or ln == tok for tok in ignore_tokens):
            continue

        hex_only = re.sub(r"[^0-9A-F]", "", ln)
        if len(hex_only) < 5:
            continue

        if len(hex_only) % 2 == 1:
            can_id = hex_only[:3]
            body_hex = hex_only[3:]
        elif len(hex_only) >= 10 and hex_only[0] in ("0", "1"):
            # 合法 29-bit CAN ID 范围 0x00000000..0x1FFFFFFF，首十六进制位必为 0 或 1
            can_id = hex_only[:8]
            body_hex = hex_only[8:]
        else:
            continue

        if not body_hex or len(body_hex) % 2 != 0:
            continue
        by_can.setdefault(can_id, []).append(bytes.fromhex(body_hex))

    results: Dict[str, bytes] = {}
    for can_id, frames in by_can.items():
        filtered = [fr for fr in frames if not _is_response_pending(fr)]
        if not filtered:
            continue

        first = filtered[0]
        pci_type = (first[0] & 0xF0) >> 4

        if pci_type == 0x1 and len(first) >= 2:
            total_len = ((first[0] & 0x0F) << 8) | first[1]
            buf = bytearray(first[2:])
            for cf in filtered[1:]:
                if cf and ((cf[0] & 0xF0) >> 4) == 0x2:
                    buf.extend(cf[1:])
            if total_len > 0 and len(buf) >= total_len:
                results[can_id] = bytes(buf[:total_len])
        elif pci_type == 0x0 and 1 <= first[0] <= 7 and len(first) >= 1 + first[0]:
            sf_len = first[0] & 0x0F
            results[can_id] = first[1 : 1 + sf_len]
        elif len(filtered) == 1 and first[0] in (0x41, 0x43, 0x47, 0x49, 0x4A, 0x59, 0x62):
            results[can_id] = first

    return results


def parse_isotp_payload(raw_text: str, expected_header: Optional[str] = None) -> bytes:
    """便捷封装：按期望 CAN ID 提取重组后的负载字节；未指定时优先返回 7E8 或 18DAF110。"""
    frames = parse_can_frames(raw_text)
    if not frames:
        return b""
    if expected_header:
        return frames.get(expected_header.upper(), b"")
    for preferred in ("7E8", "18DAF110"):
        if preferred in frames:
            return frames[preferred]
    return next(iter(frames.values()))


def _u16(b: bytes, i: int = 0) -> int:
    return (b[i] << 8) | b[i + 1]


def decode_supported_pids(base_pid: int, payload: bytes) -> Set[int]:
    if len(payload) < 6 or payload[0] != 0x41 or payload[1] != base_pid:
        return set()
    bits = int.from_bytes(payload[2:6], "big")
    return {base_pid + i + 1 for i in range(32) if bits & (1 << (31 - i))}


def decode_mode01_pid(pid: int, payload: bytes) -> Optional[Dict[str, Any]]:
    """统一解码经典与国六 B / 欧六扩展 Mode 01 PID，返回结构化字典。"""
    if len(payload) < 3 or payload[0] != 0x41 or payload[1] != pid:
        return None
    d = payload[2:]

    simple_specs: Dict[int, Tuple[str, str, int, Any]] = {
        0x04: ("Engine Load", "%", 1, lambda b: round(b[0] * 100.0 / 255.0, 1)),
        0x05: ("Coolant Temp", "°C", 1, lambda b: float(b[0] - 40)),
        0x06: ("STFT B1", "%", 1, lambda b: round((b[0] - 128) * 100.0 / 128.0, 2)),
        0x07: ("LTFT B1", "%", 1, lambda b: round((b[0] - 128) * 100.0 / 128.0, 2)),
        0x08: ("STFT B2", "%", 1, lambda b: round((b[0] - 128) * 100.0 / 128.0, 2)),
        0x09: ("LTFT B2", "%", 1, lambda b: round((b[0] - 128) * 100.0 / 128.0, 2)),
        0x0B: ("Intake MAP", "kPa", 1, lambda b: float(b[0])),
        0x0C: ("Engine RPM", "rpm", 2, lambda b: round(_u16(b) / 4.0, 1)),
        0x0D: ("Vehicle Speed", "km/h", 1, lambda b: float(b[0])),
        0x0E: ("Timing Advance", "°", 1, lambda b: round(b[0] / 2.0 - 64.0, 2)),
        0x0F: ("Intake Air Temp", "°C", 1, lambda b: float(b[0] - 40)),
        0x10: ("MAF", "g/s", 2, lambda b: round(_u16(b) / 100.0, 2)),
        0x11: ("Throttle Position", "%", 1, lambda b: round(b[0] * 100.0 / 255.0, 1)),
        0x23: ("Fuel Rail Gauge", "kPa", 2, lambda b: float(_u16(b) * 10)),
        0x24: ("Wideband Lambda (V)", "λ", 2, lambda b: round(_u16(b) * 2.0 / 65536.0, 4)),
        0x33: ("Barometric Pressure", "kPa", 1, lambda b: float(b[0])),
        0x34: ("Wideband Lambda (I)", "λ", 2, lambda b: round(_u16(b) * 2.0 / 65536.0, 4)),
        0x3C: ("Catalyst Temp B1S1", "°C", 2, lambda b: round(_u16(b) / 10.0 - 40.0, 1)),
        0x42: ("Control Module Voltage", "V", 2, lambda b: round(_u16(b) / 1000.0, 2)),
        0x43: ("Absolute Load", "%", 2, lambda b: round(_u16(b) * 100.0 / 255.0, 1)),
        0x44: ("Commanded Lambda", "λ", 2, lambda b: round(_u16(b) * 2.0 / 65536.0, 4)),
        0x45: ("Relative Throttle", "%", 1, lambda b: round(b[0] * 100.0 / 255.0, 1)),
        0x46: ("Ambient Air Temp", "°C", 1, lambda b: float(b[0] - 40)),
        0x49: ("Accelerator Pedal D", "%", 1, lambda b: round(b[0] * 100.0 / 255.0, 1)),
        0x59: ("Fuel Rail Abs", "kPa", 2, lambda b: float(_u16(b) * 10)),
        0x5C: ("Engine Oil Temp", "°C", 1, lambda b: float(b[0] - 40)),
        0x61: ("Driver Demand Torque", "%", 1, lambda b: float(b[0] - 125)),
        0x62: ("Actual Engine Torque", "%", 1, lambda b: float(b[0] - 125)),
        0x63: ("Reference Torque", "Nm", 2, lambda b: float(_u16(b))),
    }
    if pid in simple_specs:
        name, unit, min_len, fn = simple_specs[pid]
        if len(d) < min_len:
            return None
        return {"name": name, "value": fn(d), "unit": unit, "raw": d.hex(" ").upper()}

    # SAE J1979 扩展多字段 PID
    mask = d[0]
    body = d[1:]
    if pid == 0x68 and len(body) >= 1:
        val = float(body[0] - 40) if (mask & 0x01) else (float(body[1] - 40) if (mask & 0x02) and len(body) >= 2 else None)
        if val is not None:
            return {"name": "Extended IAT", "value": val, "unit": "°C", "raw": d.hex(" ").upper()}
    if pid == 0x6D and len(body) >= 2:
        info: Dict[str, Any] = {"name": "Fuel Pressure Control", "unit": "kPa", "raw": d.hex(" ").upper()}
        if (mask & 0x01) and len(body) >= 2:
            info["target_kpa"] = float(_u16(body, 0) * 10)
        if (mask & 0x02) and len(body) >= 4:
            info["actual_kpa"] = float(_u16(body, 2) * 10)
        if (mask & 0x04) and len(body) >= 5:
            info["fuel_temp_c"] = float(body[4] - 40)
        info["value"] = info.get("actual_kpa", info.get("target_kpa"))
        if info["value"] is not None:
            return info
    if pid == 0x70 and len(body) >= 2:
        info = {"name": "Boost Pressure Control", "unit": "kPa", "raw": d.hex(" ").upper()}
        if (mask & 0x01) and len(body) >= 2:
            info["target_kpa"] = round(_u16(body, 0) * 0.03125, 2)
        if (mask & 0x02) and len(body) >= 4:
            info["actual_kpa"] = round(_u16(body, 2) * 0.03125, 2)
        info["value"] = info.get("actual_kpa", info.get("target_kpa"))
        if info["value"] is not None:
            return info
    if pid == 0x77 and len(body) >= 1:
        val = float(body[0] - 40) if (mask & 0x01) else (float(body[1] - 40) if (mask & 0x02) and len(body) >= 2 else None)
        if val is not None:
            return {"name": "Charge Air Cooler Temp (CACT)", "value": val, "unit": "°C", "raw": d.hex(" ").upper()}
    if pid in (0x78, 0x79) and len(body) >= 2:
        for idx in range(4):
            if (mask & (1 << idx)) and len(body) >= (idx + 1) * 2:
                val = round(_u16(body, idx * 2) * 0.1 - 40.0, 1)
                return {"name": f"EGT Bank {'1' if pid == 0x78 else '2'} S{idx + 1}", "value": val, "unit": "°C", "raw": d.hex(" ").upper()}
    if pid == 0x87 and len(body) >= 2:
        if (mask & 0x01) and len(body) >= 2:
            val = round(_u16(body, 0) * 0.03125, 2)
            return {"name": "Extended Intake MAP", "value": val, "unit": "kPa", "raw": d.hex(" ").upper()}
        if (mask & 0x02) and len(body) >= 4:
            val = round(_u16(body, 2) * 0.03125, 2)
            return {"name": "Extended Intake MAP B", "value": val, "unit": "kPa", "raw": d.hex(" ").upper()}
    return None


def bytes_to_readable(data: bytes) -> str:
    if not data:
        return ""
    printable = sum(1 for x in data if 32 <= x <= 126)
    if printable >= len(data) * 0.75:
        return data.decode("ascii", errors="replace").strip("\x00 ")
    return " ".join(f"{x:02X}" for x in data)


def mask_vin(vin: str) -> str:
    """对 17 位 VIN 后 6 位脱敏，方便在社区/Issue 中安全分享报告。"""
    s = (vin or "").strip()
    if len(s) >= 11:
        return s[:-6] + "******"
    return s


def decode_obd_dtc(hi: int, lo: int) -> str:
    prefix = ("P", "C", "B", "U")[(hi >> 6) & 0x03]
    d1 = (hi >> 4) & 0x03
    d2 = hi & 0x0F
    return f"{prefix}{d1}{d2:X}{lo:02X}"


def parse_obd_dtcs(expected_resp: int, payload: bytes) -> List[str]:
    if len(payload) < 2 or payload[0] != expected_resp:
        return []
    body = payload[2:] if (len(payload) - 2) % 2 == 0 else payload[1:]
    out: List[str] = []
    for i in range(0, len(body) - 1, 2):
        hi, lo = body[i], body[i + 1]
        if hi == 0 and lo == 0:
            continue
        out.append(decode_obd_dtc(hi, lo))
    return out


def parse_uds_1902(payload: bytes) -> List[Dict[str, Any]]:
    if len(payload) < 3 or payload[0] != 0x59 or payload[1] != 0x02:
        return []
    dtcs: List[Dict[str, Any]] = []
    idx = 3
    while idx + 3 < len(payload):
        b0, b1, b2, st = payload[idx : idx + 4]
        if not (b0 == 0 and b1 == 0 and b2 == 0):
            dtcs.append(
                {
                    "raw_hex": f"{b0:02X}{b1:02X}{b2:02X}",
                    "sae_code": decode_obd_dtc(b0, b1),
                    "sub_byte": f"{b2:02X}",
                    "status": f"0x{st:02X}",
                    "confirmed": bool(st & 0x08),
                    "pending": bool(st & 0x04),
                    "active": bool(st & 0x01),
                }
            )
        idx += 4
    return dtcs


def decode_flash_counter(data: bytes) -> Dict[str, Any]:
    u16_list = [_u16(data, i) for i in range(0, len(data) - 1, 2)] if len(data) >= 2 else []
    return {"raw_hex": data.hex(" ").upper(), "u16_values": u16_list}


def decode_readiness_0101(payload: bytes) -> Optional[Dict[str, Any]]:
    """解析 Mode 01 PID 0x01（MIL 故障灯状态、已存故障码数与年检排放监测就绪状态）。"""
    if len(payload) < 6 or payload[0] != 0x41 or payload[1] != 0x01:
        return None
    a, b, c, d = payload[2], payload[3], payload[4], payload[5]
    mil_on = bool(a & 0x80)
    dtc_count = a & 0x7F
    is_diesel = bool(b & 0x08)

    cont_names = ("Misfire", "Fuel System", "Components")
    non_cont_names = (
        ("NMHC Catalyst", "NOx/SCR Monitor", "Reserved", "Boost Pressure",
         "Reserved2", "Exhaust Gas Sensor", "PM Filter", "EGR/VVT System")
        if is_diesel else
        ("Catalyst", "Heated Catalyst", "Evaporative System", "Secondary Air System",
         "A/C Refrigerant", "Oxygen Sensor", "Oxygen Sensor Heater", "EGR/VVT System")
    )

    supported: List[str] = []
    incomplete: List[str] = []
    for bit, name in enumerate(cont_names):
        if b & (1 << bit):
            supported.append(name)
            if b & (1 << (bit + 4)):
                incomplete.append(name)
    for bit, name in enumerate(non_cont_names):
        if name.startswith("Reserved"):
            continue
        if c & (1 << bit):
            supported.append(name)
            if d & (1 << bit):
                incomplete.append(name)

    return {
        "mil_on": mil_on,
        "dtc_count": dtc_count,
        "engine_type": "compression_ignition" if is_diesel else "spark_ignition",
        "supported_monitors": supported,
        "incomplete_monitors": incomplete,
        "all_ready": (len(incomplete) == 0) and (not mil_on),
    }


def decode_mode02_pid(pid: int, payload: bytes) -> Optional[Dict[str, Any]]:
    """解析 Mode 02 冻结帧单通道响应 (42 <pid> <frame_no> <data...>)。"""
    if len(payload) < 4 or payload[0] != 0x42 or payload[1] != pid:
        return None
    if pid == 0x02 and len(payload) >= 5:
        code = decode_obd_dtc(payload[3], payload[4])
        return {"name": "Freeze Frame DTC", "value": code, "unit": "", "raw": payload[3:5].hex(" ").upper()}
    # 复用 Mode 01 解码公式（把 42 <pid> <frame> <data> 重排为 41 <pid> <data>）
    return decode_mode01_pid(pid, bytes([0x41, pid]) + payload[3:])

