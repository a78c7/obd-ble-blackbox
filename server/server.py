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

SERVER_VERSION = "1.3.2"
UI_INDEX_VERSION = 1
UI_INDEX_MAX_ITEMS = 2000
SAFE_TRIP_FILE_RE = re.compile(r"^[0-9A-Za-z._-]{1,80}\.csv$")
SAFE_PROBE_FILE_RE = re.compile(r"^[0-9A-Za-z._-]{1,80}\.json$")
FILENAME_TS_RE = re.compile(r"(\d{4})(\d{2})(\d{2})[_-](\d{2})(\d{2})(\d{2})")
FILENAME_TS_MIN_RE = re.compile(r"(\d{4})(\d{2})(\d{2})[_-](\d{2})(\d{2})")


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


def _timestamp_from_filename(name: str) -> str:
    m = FILENAME_TS_RE.search(name or "")
    if m:
        return f"{m.group(1)}-{m.group(2)}-{m.group(3)}T{m.group(4)}:{m.group(5)}:{m.group(6)}"
    m2 = FILENAME_TS_MIN_RE.search(name or "")
    if m2:
        return f"{m2.group(1)}-{m2.group(2)}-{m2.group(3)}T{m2.group(4)}:{m2.group(5)}:00"
    return ""


def _clamp(v: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, v))


def _js_round(v: float) -> int:
    """与前端 Math.round 对齐（仅用于非负速度缩略曲线/里程展示），避免细微差异。"""
    return int(math.floor(v + 0.5))


def _detect_slips_ui(rows: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """与 viewer/index.html detectSlips() 口径一致：阿克曼转弯轮差剔除 + ESP 减扭识别。"""
    hits: List[Dict[str, Any]] = []
    for i, r in enumerate(rows):
        w = [r["wl_fl_kmh"], r["wl_fr_kmh"], r["wl_rl_kmh"], r["wl_rr_kmh"]]
        has_w = all(v is not None and 0.0 <= v <= 350.0 for v in w)
        ped = r["pedal_pct"] if r["pedal_pct"] is not None else (r["throttle_pct"] if r["throttle_pct"] is not None else 0.0)
        rpm = r["rpm"] if r["rpm"] is not None else 0.0
        w_hit = False
        score = 0.0
        if has_w:
            fl, fr, rl, rr = w
            lr_asym = abs((fl - fr) - (rl - rr))
            lr_avg = abs((fl - fr) + (rl - rr)) / 2.0
            axle_diff = abs((fl + fr) / 2.0 - (rl + rr) / 2.0)
            axle_ex = max(0.0, axle_diff - (0.65 * lr_avg + 0.6))
            score = max(lr_asym, axle_ex)
            spd = r["speed_kmh"] if r["speed_kmh"] is not None else ((fl + fr + rl + rr) / 4.0)
            if spd <= 15.0:
                one_spin = min(w) <= 1.5 and max(w) >= 4.0 and score >= 2.0
                if (ped >= 15.5 or rpm >= 950.0) and (lr_asym >= 2.2 or axle_ex >= 2.2 or one_spin):
                    w_hit = True
            else:
                th = max(2.6, 0.06 * max(spd, 20.0))
                if score >= th and (axle_ex >= 2.4 or lr_asym >= th or ped >= 25.0):
                    w_hit = True
        esp_hit = False
        if i > 0 and r["tq_limit_nm"] is not None and r["tq_limit_nm"] <= 750.0 and (ped >= 18.0 or rpm >= 1050.0):
            prev = rows[i - 1]
            if prev["tq_limit_nm"] is not None and (prev["tq_limit_nm"] - r["tq_limit_nm"]) >= 150.0:
                up = r["gear"] is not None and prev["gear"] is not None and r["gear"] > prev["gear"]
                if not up:
                    esp_hit = True
        if w_hit or esp_hit:
            hits.append(
                {
                    "t": r["t"],
                    "ts": (r["ts"] or "")[11:19],
                    "wHit": w_hit,
                    "espHit": esp_hit,
                    "score": round(score, 2),
                    "spd": r["speed_kmh"] if r["speed_kmh"] is not None else 0.0,
                    "tql": r["tq_limit_nm"],
                    "w": [round(float(x), 1) for x in w] if has_w else None,
                }
            )
    merged: List[Dict[str, Any]] = []
    for h in hits:
        if merged and h["t"] - merged[-1]["end"] <= 2.5:
            last = merged[-1]
            last["end"] = h["t"]
            last["n"] += 1
            if h["score"] > last["score"]:
                last["score"] = h["score"]
                last["w"] = h["w"]
                last["at"] = h["t"]
                last["spd"] = h["spd"]
            if h["espHit"]:
                last["espHit"] = True
            if h["tql"] is not None and (last["minTql"] is None or h["tql"] < last["minTql"]):
                last["minTql"] = h["tql"]
        else:
            merged.append(
                {
                    "start": h["t"],
                    "end": h["t"],
                    "at": h["t"],
                    "ts": h["ts"],
                    "score": h["score"],
                    "spd": h["spd"],
                    "w": h["w"],
                    "espHit": h["espHit"],
                    "wHit": h["wHit"],
                    "minTql": h["tql"],
                    "n": 1,
                }
            )
    return merged


def _detect_knock_ui(rows: List[Dict[str, Any]]) -> Dict[str, Any]:
    """与 viewer/index.html detectKnock() 口径一致：支持多缸 kr1..6 与高负荷退点火回退。"""
    kr_keys = ("kr1", "kr2", "kr3", "kr4", "kr5", "kr6")
    worst = 0.0
    worst_cyl: Optional[str] = None
    worst_t: Optional[float] = None
    events = 0
    in_ev = False
    hit_cyls = set()
    has_direct_kr = False
    for r in rows:
        vals = [(k, r[k]) for k in kr_keys if r[k] is not None]
        if not vals:
            continue
        has_direct_kr = True
        for k, v in vals:
            if v <= -2.25:
                hit_cyls.add(k)
        vals.sort(key=lambda kv: kv[1])
        cyl, v = vals[0]
        if v < worst:
            worst = v
            worst_cyl = cyl
            worst_t = r["t"]
        if v <= -2.25:
            if not in_ev:
                events += 1
                in_ev = True
        else:
            in_ev = False

    timing_drops = 0
    worst_drop = 0.0
    drop_t: Optional[float] = None
    for i in range(1, len(rows)):
        a, b = rows[i - 1], rows[i]
        if a["rpm"] is None or b["rpm"] is None or a["timing_deg"] is None or b["timing_deg"] is None:
            continue
        hi_load = (b["throttle_pct"] is not None and b["throttle_pct"] >= 60.0) or (
            b["boost_bar"] is not None and b["boost_bar"] >= 0.35
        )
        d = b["timing_deg"] - a["timing_deg"]
        if hi_load and b["rpm"] > a["rpm"] and d <= -3.0:
            timing_drops += 1
            if d < worst_drop:
                worst_drop = d
                drop_t = b["t"]

    return {
        "direct": has_direct_kr,
        "worst": round(worst if has_direct_kr else worst_drop, 2),
        "events": events if has_direct_kr else timing_drops,
        "cyl": worst_cyl if has_direct_kr else "timing",
        "cyls": sorted(hit_cyls),
        "multi": len(hit_cyls) >= 2,
        "at": worst_t if has_direct_kr else drop_t,
    }


def _detect_accel_ui(rows: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """与 viewer/index.html detectAccel() 口径一致：0-100 / 60-120 / 100-160 线性插值。"""
    bands = (("0-100", 0.0, 100.0, 3.0, 22.0), ("60-120", 60.0, 120.0, 2.0, 20.0), ("100-160", 100.0, 160.0, 2.5, 26.0))

    def interp(r0: Dict[str, Any], r1: Dict[str, Any], target: float) -> float:
        s0, s1 = r0["speed_kmh"], r1["speed_kmh"]
        if s1 == s0:
            return float(r1["t"])
        return float(r0["t"]) + _clamp((target - s0) / (s1 - s0), 0.0, 1.0) * (float(r1["t"]) - float(r0["t"]))

    out: List[Dict[str, Any]] = []
    for label, lo, hi, min_s, max_s in bands:
        best: Optional[Dict[str, Any]] = None
        for i in range(1, len(rows)):
            sp0, sp1 = rows[i - 1]["speed_kmh"], rows[i]["speed_kmh"]
            if sp0 is None or sp1 is None or (rows[i]["t"] - rows[i - 1]["t"]) > 3.0:
                continue
            cond = (sp0 <= 1.0 and sp1 > 1.0) if lo == 0.0 else (sp0 < lo and sp1 >= lo)
            if not cond:
                continue
            t0 = float(rows[i - 1]["t"]) if lo == 0.0 else interp(rows[i - 1], rows[i], lo)
            pk = sp1
            for j in range(i, len(rows)):
                sj = rows[j]["speed_kmh"]
                if sj is None or (j > i and rows[j]["t"] - rows[j - 1]["t"] > 3.0) or (rows[j]["t"] - t0) > max_s or sj < pk - 8.0:
                    break
                if sj > pk:
                    pk = sj
                if sj >= hi:
                    t1 = interp(rows[j - 1], rows[j], hi)
                    sec = round(t1 - t0, 1)
                    if min_s <= sec <= max_s and (best is None or sec < best["sec"]):
                        best = {"band": label, "sec": sec, "start": round(t0, 2), "end": round(t1, 2)}
                    break
        if best is not None:
            out.append(best)
    return out


def build_trip_ui_summary(csv_bytes: bytes, fname: str) -> Optional[Dict[str, Any]]:
    """
    生成供 /api/ui/summary 与离线看板共用的轻量行程摘要（不含原始逐行数组）。
    所有字段与阈值均与 viewer/index.html summarizeTrip() 严格对齐。
    """
    try:
        text = csv_bytes.decode("utf-8-sig", errors="replace")
        reader = csv.DictReader(io.StringIO(text))
        if not reader.fieldnames:
            return None
    except Exception:
        return None

    col_keys = (
        "rpm", "speed_kmh", "boost_bar", "boost_target_bar", "timing_deg", "iat_c", "coolant_c", "oil_c",
        "atf_c", "egt_c", "lambda1", "throttle_pct", "pedal_pct", "ltft_b1", "stft_b1",
        "tq_nm", "tq_limit_nm", "gear", "rail_kpa", "gpf_ash_pct", "gpf_soot_pct",
        "kr1", "kr2", "kr3", "kr4", "kr5", "kr6",
        "wl_fl_kmh", "wl_fr_kmh", "wl_rl_kmh", "wl_rr_kmh",
    )
    rows: List[Dict[str, Any]] = []
    avail_set = set()
    odo_vals: List[float] = []

    for idx, raw in enumerate(reader):
        if not raw or all((v is None or str(v).strip() == "") for v in raw.values()):
            continue
        t_val = _pick_float(raw, ("t_sec", "time_s", "elapsed_s"))
        map_kpa = _pick_float(raw, ("map_kpa", "map_hi_kpa", "pid_0B", "pid_87"))
        baro_kpa = _pick_float(raw, ("baro_kpa", "pid_33"))
        b0 = baro_kpa if baro_kpa is not None else 101.3
        boost = _pick_float(raw, ("boost_bar", "boost_rel_bar"))
        if boost is None and map_kpa is not None:
            boost = round((map_kpa - b0) / 100.0, 3)

        r: Dict[str, Any] = {
            "t": t_val if t_val is not None else float(idx),
            "ts": (raw.get("timestamp") or "").strip(),
            "rpm": _pick_float(raw, ("rpm", "pid_0C")),
            "speed_kmh": _pick_float(raw, ("speed_kmh", "pid_0D")),
            "boost_bar": boost,
            "boost_target_bar": _pick_float(raw, ("boost_target_bar",)),
            "timing_deg": _pick_float(raw, ("timing_deg", "pid_0E")),
            "iat_c": _pick_float(raw, ("iat_c", "cact_b1s1_c", "pid_77", "pid_68", "pid_0F")),
            "coolant_c": _pick_float(raw, ("coolant_c", "pid_05")),
            "oil_c": _pick_float(raw, ("oil_c", "pid_5C")),
            "atf_c": _pick_float(raw, ("atf_c", "tcu_oil_temp")),
            "egt_c": _pick_float(raw, ("egt_c", "pid_3C", "pid_78")),
            "lambda1": _pick_float(raw, ("lambda1", "pid_34")),
            "throttle_pct": _pick_float(raw, ("throttle_pct", "pid_11")),
            "pedal_pct": _pick_float(raw, ("pedal_pct", "pid_49")),
            "ltft_b1": _pick_float(raw, ("ltft_b1", "ltft_b1_pct", "pid_07")),
            "stft_b1": _pick_float(raw, ("stft_b1", "pid_06")),
            "tq_nm": _pick_float(raw, ("tq_nm", "pid_62")),
            "tq_limit_nm": _pick_float(raw, ("tq_limit_nm",)),
            "gear": _pick_float(raw, ("gear",)),
            "rail_kpa": _pick_float(raw, ("rail_kpa", "pid_23")),
            "gpf_ash_pct": _pick_float(raw, ("gpf_ash_pct",)),
            "gpf_soot_pct": _pick_float(raw, ("gpf_soot_pct",)),
            "kr1": _pick_float(raw, ("kr1",)),
            "kr2": _pick_float(raw, ("kr2",)),
            "kr3": _pick_float(raw, ("kr3",)),
            "kr4": _pick_float(raw, ("kr4",)),
            "kr5": _pick_float(raw, ("kr5",)),
            "kr6": _pick_float(raw, ("kr6",)),
            "wl_fl_kmh": _pick_float(raw, ("wl_fl_kmh",)),
            "wl_fr_kmh": _pick_float(raw, ("wl_fr_kmh",)),
            "wl_rl_kmh": _pick_float(raw, ("wl_rl_kmh",)),
            "wl_rr_kmh": _pick_float(raw, ("wl_rr_kmh",)),
        }
        odo_v = _pick_float(raw, ("odometer_km",))
        if odo_v is not None and odo_v >= 0:
            odo_vals.append(odo_v)
        for ck in col_keys:
            if r[ck] is not None:
                avail_set.add(ck)
        rows.append(r)

    if len(rows) < 2:
        return None

    def vals(key: str) -> List[float]:
        return [float(r[key]) for r in rows if r[key] is not None]

    def max_of(key: str) -> Optional[float]:
        vs = vals(key)
        return max(vs) if vs else None

    dur = max(0.0, float(rows[-1]["t"]) - float(rows[0]["t"]))
    spds = vals("speed_kmh")
    max_spd = max(spds) if spds else 0.0
    moving = max_spd >= 5.0

    # 梯形积分估算单趟行驶里程（过滤 >5s 断档防假里程）
    distance_km: Optional[float] = None
    if spds:
        dist_acc = 0.0
        integrated_any = False
        for i in range(1, len(rows)):
            dt = float(rows[i]["t"]) - float(rows[i - 1]["t"])
            sp0, sp1 = rows[i - 1]["speed_kmh"], rows[i]["speed_kmh"]
            if 0.0 < dt <= 5.0 and sp0 is not None and sp1 is not None and 0.0 <= sp0 <= 350.0 and 0.0 <= sp1 <= 350.0:
                dist_acc += ((sp0 + sp1) * 0.5) * (dt / 3600.0)
                integrated_any = True
        distance_km = round(dist_acc, 2) if integrated_any else 0.0

    spark: List[int] = []
    if len(spds) >= 2 and max_spd >= 5.0:
        pts = min(26, len(spds))
        for k in range(pts):
            a = int((k * len(spds)) / pts)
            b = max(a + 1, int(((k + 1) * len(spds)) / pts))
            spark.append(_js_round(max(spds[a:b])))

    ltft_vals = vals("ltft_b1")
    ltft_med = round(statistics.median(ltft_vals), 2) if ltft_vals else None
    ts_str = rows[0]["ts"] or _timestamp_from_filename(fname)
    trip_id = re.sub(r"\.csv$", "", fname, flags=re.IGNORECASE)
    avail_cols = [ck for ck in col_keys if ck in avail_set]
    slips = _detect_slips_ui(rows)
    knock = _detect_knock_ui(rows)
    accel = _detect_accel_ui(rows)

    return {
        "id": trip_id,
        "name": fname,
        "ts": ts_str,
        "duration": round(dur, 1),
        "distance_km": distance_km,
        "odo_start": round(odo_vals[0], 1) if odo_vals else None,
        "odo_end": round(odo_vals[-1], 1) if odo_vals else None,
        "n": len(rows),
        "moving": moving,
        "availCols": avail_cols,
        "peaks": {
            "speed_kmh": max_of("speed_kmh"),
            "boost_bar": max_of("boost_bar"),
            "rpm": max_of("rpm"),
            "oil_c": max_of("oil_c"),
            "coolant_c": max_of("coolant_c"),
            "iat_c": max_of("iat_c"),
            "atf_c": max_of("atf_c"),
            "gpf_ash_pct": max_of("gpf_ash_pct"),
            "gpf_soot_pct": max_of("gpf_soot_pct"),
            "tq_nm": max_of("tq_nm"),
        },
        "ltft": ltft_med,
        "slips": slips,
        "knock": knock,
        "accel": accel,
        "spark": spark,
        "summaryOnly": True,
    }


def _extract_probe_common(data: Dict[str, Any]) -> Tuple[str, Optional[float], Dict[str, Dict[str, str]], List[str], Optional[float], Optional[float], Optional[float], Optional[float], str]:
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
        c = str(code or "").strip().upper()
        if c and c != "P0000" and c not in dtcs_seen:
            dtcs_seen.append(c)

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
        for field in ("part_no", "sw_ver", "hw_no", "odx_name"):
            if ecu_obj.get(field):
                info[field] = str(ecu_obj[field])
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

    if isinstance(data.get("dtcs"), list):
        for c in data["dtcs"]:
            add_dtc(str(c))
    if isinstance(data.get("obd_dtcs"), dict):
        for group in data["obd_dtcs"].values():
            if isinstance(group, list):
                for c in group:
                    add_dtc(str(c))
    obd03_raw = str(data.get("obd_03_raw") or "")
    if obd03_raw:
        for c in _extract_raw_obd03_dtcs(obd03_raw):
            add_dtc(c)

    eng = ecu_sources.get("engine_7E0") if isinstance(ecu_sources.get("engine_7E0"), dict) else {}
    tcu = ecu_sources.get("tcu_7E1") if isinstance(ecu_sources.get("tcu_7E1"), dict) else {}
    odo = _to_float(eng.get("odometer_km") if eng.get("odometer_km") is not None else data.get("odometer_km"))
    gpf_ash = _to_float(eng.get("gpf_ash_pct"))
    gpf_soot = _to_float(eng.get("gpf_soot_pct"))
    atf_c = _to_float(tcu.get("atf_c"))
    return voltage_str, voltage_v, ecus_summary, dtcs_seen, odo, gpf_ash, gpf_soot, atf_c, obd03_raw


def build_probe_ui_summary(raw_bytes: bytes, fname: str) -> Optional[Dict[str, Any]]:
    """生成供 /api/ui/summary 与离线看板共用的轻量摸底摘要（含完整去重 DTC 码列表）。"""
    try:
        data = json.loads(raw_bytes.decode("utf-8", errors="replace"))
    except Exception:
        return None
    if not isinstance(data, dict):
        return None
    _, voltage_v, _, dtcs, odo, gpf_ash, gpf_soot, atf_c, obd03_raw = _extract_probe_common(data)
    valid_v = round(voltage_v, 2) if (voltage_v is not None and 6.0 <= voltage_v <= 18.0) else None
    ts_str = str(data.get("ts") or data.get("timestamp") or "").strip() or _timestamp_from_filename(fname)
    return {
        "name": fname,
        "ts": ts_str,
        "voltage_v": valid_v,
        "odometer": odo,
        "gpf_ash": gpf_ash,
        "gpf_soot": gpf_soot,
        "atf_c": atf_c,
        "hasDtc": len(dtcs) > 0,
        "dtcs": dtcs,
        "rawDtc": obd03_raw.strip()[:60],
    }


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

    voltage_str, voltage_v, ecus_summary, dtcs_seen, _, _, _, _, _ = _extract_probe_common(data)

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
        self.ui_index_file = data_dir / ".ui_index.json"
        self.max_body_bytes = max_body_bytes
        self.webhook_url = normalize_webhook_url(webhook_url)
        self.webhook_secret = (webhook_secret or "").strip()
        self.webhook_timeout = max(0.5, float(webhook_timeout))
        self.enable_ui = bool(enable_ui)
        self.viewer_html_path = _find_viewer_html()
        self.write_lock = threading.Lock()
        self.index_lock = threading.Lock()
        self._ui_index_cache: Optional[Dict[str, Any]] = None
        self._wh_lock = threading.Lock()
        self._wh_queue: "queue.Queue[Tuple[Any, bool]]" = queue.Queue(maxsize=256)
        self._wh_worker_started = False

    def _load_ui_index_unlocked(self) -> Dict[str, Any]:
        if self._ui_index_cache is not None:
            return self._ui_index_cache
        idx: Dict[str, Any] = {"version": UI_INDEX_VERSION, "trips": {}, "probes": {}}
        if self.ui_index_file.is_file():
            try:
                loaded = json.loads(self.ui_index_file.read_text(encoding="utf-8"))
                if (
                    isinstance(loaded, dict)
                    and loaded.get("version") == UI_INDEX_VERSION
                    and isinstance(loaded.get("trips"), dict)
                    and isinstance(loaded.get("probes"), dict)
                ):
                    idx = loaded
            except Exception:
                pass
        self._ui_index_cache = idx
        return idx

    def invalidate_ui_index(self, bucket: str, fname: str) -> None:
        """上传覆盖或追加后立即淘汰对应缓存项，避免粗粒度文件系统时钟返回旧摘要。"""
        with self.index_lock:
            idx = self._load_ui_index_unlocked()
            b = idx.get(bucket)
            if isinstance(b, dict) and fname in b:
                del b[fname]

    def build_ui_summary_payload(self) -> Dict[str, Any]:
        """构建 /api/ui/summary 响应（按 size + mtime_ns 增量复用磁盘/内存缓存，零重扫）。"""
        with self.index_lock:
            idx = self._load_ui_index_unlocked()
            trips_cache: Dict[str, Any] = idx["trips"]
            probes_cache: Dict[str, Any] = idx["probes"]
            dirty = False

            all_trip_files = sorted(
                (p for p in self.trips_dir.glob("*.csv") if SAFE_TRIP_FILE_RE.fullmatch(p.name)),
                key=lambda p: p.name,
                reverse=True,
            )
            all_probe_files = sorted(
                (p for p in self.probes_dir.glob("*.json") if SAFE_PROBE_FILE_RE.fullmatch(p.name)),
                key=lambda p: p.name,
                reverse=True,
            )
            trip_total = len(all_trip_files)
            probe_total = len(all_probe_files)
            trip_files = all_trip_files[:UI_INDEX_MAX_ITEMS]
            probe_files = all_probe_files[:UI_INDEX_MAX_ITEMS]
            truncated = (trip_total > UI_INDEX_MAX_ITEMS) or (probe_total > UI_INDEX_MAX_ITEMS)

            valid_trip_names = {p.name for p in all_trip_files}
            valid_probe_names = {p.name for p in all_probe_files}
            for k in list(trips_cache.keys()):
                if k not in valid_trip_names:
                    del trips_cache[k]
                    dirty = True
            for k in list(probes_cache.keys()):
                if k not in valid_probe_names:
                    del probes_cache[k]
                    dirty = True

            trips_out: List[Dict[str, Any]] = []
            for p in trip_files:
                try:
                    st = p.stat()
                except OSError:
                    continue
                if st.st_size <= 0 or st.st_size > self.max_body_bytes:
                    continue
                ent = trips_cache.get(p.name)
                if (
                    isinstance(ent, dict)
                    and ent.get("size") == st.st_size
                    and ent.get("mtime_ns") == st.st_mtime_ns
                    and "summary" in ent
                ):
                    summary = ent["summary"]
                else:
                    try:
                        summary = build_trip_ui_summary(p.read_bytes(), p.name)
                    except Exception:
                        summary = None
                    trips_cache[p.name] = {
                        "size": st.st_size,
                        "mtime_ns": st.st_mtime_ns,
                        "summary": summary,
                    }
                    dirty = True
                if isinstance(summary, dict):
                    trips_out.append(summary)

            probes_out: List[Dict[str, Any]] = []
            for p in probe_files:
                try:
                    st = p.stat()
                except OSError:
                    continue
                if st.st_size <= 0 or st.st_size > self.max_body_bytes:
                    continue
                ent = probes_cache.get(p.name)
                if (
                    isinstance(ent, dict)
                    and ent.get("size") == st.st_size
                    and ent.get("mtime_ns") == st.st_mtime_ns
                    and "summary" in ent
                ):
                    summary = ent["summary"]
                else:
                    try:
                        summary = build_probe_ui_summary(p.read_bytes(), p.name)
                    except Exception:
                        summary = None
                    probes_cache[p.name] = {
                        "size": st.st_size,
                        "mtime_ns": st.st_mtime_ns,
                        "summary": summary,
                    }
                    dirty = True
                if isinstance(summary, dict):
                    probes_out.append(summary)

            if dirty:
                try:
                    payload_bytes = json.dumps(idx, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
                    atomic_write_bytes(self.ui_index_file, payload_bytes)
                except OSError:
                    pass

        trips_out.sort(key=lambda x: (x.get("ts") or x.get("id") or ""), reverse=True)
        probes_out.sort(key=lambda x: (x.get("ts") or x.get("name") or ""))
        return {
            "ok": True,
            "schema_v": UI_INDEX_VERSION,
            "version": SERVER_VERSION,
            "trips_total": trip_total,
            "probes_total": probe_total,
            "truncated": truncated,
            "trips": trips_out,
            "probes": probes_out,
        }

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

        if path == "/api/ui/summary":
            self._send_json(200, self.cfg.build_ui_summary_payload())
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
            self.cfg.invalidate_ui_index("trips", target.name)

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
            self.cfg.invalidate_ui_index("probes", target.name)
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
