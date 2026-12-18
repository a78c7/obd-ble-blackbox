#!/usr/bin/env python3
"""
OBDb (https://github.com/OBDb) v3 车型信号集 -> OBD BLE Blackbox `channels.json` 只读转换工具。

纯 Python 标准库零依赖：
- 仅提取纯只读 UDS 0x22 (ReadDataByIdentifier) 且字节对齐（1/2/4 字节）的信号；
- 自动保留每个控制单元的 CAN 发送/接收帧头（tx/rx，例如发动机 7E0/7E8、变速箱 7E1/7E9、电池 BMS 7E4/7EC）；
- 支持直接输出 JSON，或通过 --merge 合并进已有服务端 channels.json。
"""

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional


def _safe_channel_id(raw: str) -> str:
    cleaned = re.sub(r"[^0-9A-Za-z_]+", "_", (raw or "").strip().lower()).strip("_")
    return cleaned[:48]


def _derive_rx_header(tx: str, rax: Optional[str]) -> str:
    if rax and re.fullmatch(r"[0-9A-Fa-f]{3,8}", rax.strip()):
        return rax.strip().upper()
    if re.fullmatch(r"7E[0-7]", tx, re.IGNORECASE):
        return f"{int(tx, 16) + 8:03X}"
    return "7E8"


def convert_obdb_signalset(data: Dict[str, Any], max_channels: int = 32) -> List[Dict[str, Any]]:
    """将 OBDb v3 JSON 信号集转换为本套件兼容的只读 uds_channels 列表。"""
    out: List[Dict[str, Any]] = []
    seen_ids = set()

    for entry in data.get("commands", []):
        if not isinstance(entry, dict):
            continue
        cmd = entry.get("cmd")
        if not isinstance(cmd, dict) or "22" not in cmd:
            continue
        did = str(cmd["22"]).strip().upper()
        if not re.fullmatch(r"[0-9A-F]{4}", did):
            continue

        tx = str(entry.get("hdr") or "7E0").strip().upper()
        if not re.fullmatch(r"[0-9A-F]{3,8}", tx):
            continue
        rx = _derive_rx_header(tx, str(entry.get("rax") or ""))

        for sig in entry.get("signals", []):
            if not isinstance(sig, dict):
                continue
            fmt = sig.get("fmt") or {}
            if not isinstance(fmt, dict):
                continue
            bit_len = int(fmt.get("len", 8))
            bit_off = int(fmt.get("bix", 0))
            endian = str(fmt.get("endian") or "").strip().lower()
            is_le = bool(fmt.get("le")) or endian in ("le", "little", "little_endian")
            byte_off = bit_off // 8
            # 仅导入标准大端、字节对齐的 1/2/4 字节且偏移 <= 64 字节的数值信号，与 Android 解码器严格一致
            if is_le or bit_len not in (8, 16, 32) or (bit_off % 8) != 0 or byte_off < 0 or byte_off > 64:
                continue

            cid = _safe_channel_id(sig.get("id") or sig.get("name") or f"uds_{did}")
            if not cid or cid in seen_ids:
                continue

            mul = float(fmt.get("mul", 1.0))
            div = float(fmt.get("div", 1.0))
            if div == 0.0:
                continue
            scale = round(mul / div, 8)
            offset = float(fmt.get("add", 0.0))
            signed = bool(fmt.get("sign", False))

            ch: Dict[str, Any] = {
                "id": cid,
                "did": did,
                "tx": tx,
                "rx": rx,
                "byte_offset": bit_off // 8,
                "byte_len": bit_len // 8,
                "scale": scale,
                "offset": offset,
                "signed": signed,
            }
            if sig.get("name"):
                ch["name"] = str(sig["name"])
            if fmt.get("unit"):
                ch["unit"] = str(fmt["unit"])
            out.append(ch)
            seen_ids.add(cid)
            if len(out) >= max_channels:
                return out

    return out


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="将 GitHub OBDb v3 车型 JSON 信号集转换为本套件只读 channels.json (uds_channels)"
    )
    parser.add_argument("obdb_json", help="OBDb v3 signalset JSON 文件路径")
    parser.add_argument("--max", type=int, default=24, help="最多导入的通道数量（默认 24，防轮询过慢）")
    parser.add_argument("--merge", help="可选：合并进现有的服务端 channels.json 文件路径")
    parser.add_argument("--out", help="可选：将转换后的 JSON 写入指定文件")
    args = parser.parse_args(argv)

    src = Path(args.obdb_json)
    if not src.is_file():
        print(f"ERROR: 找不到 OBDb 信号集文件: {src}", file=sys.stderr)
        return 1

    try:
        raw = json.loads(src.read_text(encoding="utf-8"))
    except Exception as exc:
        print(f"ERROR: JSON 解析失败: {exc}", file=sys.stderr)
        return 1

    channels = convert_obdb_signalset(raw, max_channels=max(1, args.max))

    if args.merge:
        merge_p = Path(args.merge)
        base = json.loads(merge_p.read_text(encoding="utf-8")) if merge_p.is_file() else {"version": 1, "uds_channels": []}
        existing = {c.get("id"): c for c in base.get("uds_channels", []) if isinstance(c, dict) and c.get("id")}
        for c in channels:
            existing[c["id"]] = c
        base["uds_channels"] = list(existing.values())
        result_obj = base
        target_out = Path(args.out) if args.out else merge_p
        target_out.write_text(json.dumps(result_obj, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"✅ 已合并 {len(channels)} 条 OBDb 只读 UDS 通道至 {target_out}")
        return 0

    result_text = json.dumps({"uds_channels": channels}, ensure_ascii=False, indent=2) + "\n"
    if args.out:
        Path(args.out).write_text(result_text, encoding="utf-8")
        print(f"✅ 已导出 {len(channels)} 条 OBDb 只读 UDS 通道至 {args.out}")
    else:
        print(result_text, end="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
