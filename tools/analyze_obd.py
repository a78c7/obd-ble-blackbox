#!/usr/bin/env python3
"""
OBD BLE Blackbox 行程 CSV 自动体检分析与明亮浅色绘图工具。

特点：
1. 核心体检报告零第三方依赖（仅 Python 标准库即可输出中文 / 英文 Markdown 报告）；
2. 启用 --plot 后使用 matplotlib 生成明亮高对比度浅色 PNG 曲线图
   （转速、相对增压、点火提前角、中冷后/进气温、排温、宽域空燃比、高压油轨压）；
3. 自动兼容本应用导出的 CSV 列名与常见通用 OBD CSV 列名，并自动识别大油门/高负荷加速段。
"""

import argparse
import csv
import math
import statistics
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple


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


def _pick(row: Dict[str, str], keys: Tuple[str, ...]) -> Optional[float]:
    for k in keys:
        if k in row:
            val = _to_float(row[k])
            if val is not None:
                return val
    return None


def load_trip_rows(path: Path) -> List[Dict[str, Optional[float]]]:
    """读取行程 CSV 并统一归一化为标准字段名。"""
    parsed: List[Dict[str, Optional[float]]] = []
    with path.open("r", encoding="utf-8-sig", errors="replace") as f:
        reader = csv.DictReader(f)
        for idx, raw in enumerate(reader):
            t_sec = _pick(raw, ("t_sec", "time_s", "elapsed_s"))
            if t_sec is None:
                t_sec = float(idx)
            map_kpa = _pick(raw, ("map_kpa", "map_hi_kpa", "pid_0B", "pid_87"))
            baro_kpa = _pick(raw, ("baro_kpa", "pid_33"))
            boost_bar = _pick(raw, ("boost_bar", "boost_rel_bar"))
            if boost_bar is None and map_kpa is not None:
                b0 = baro_kpa if baro_kpa is not None else 101.3
                boost_bar = round((map_kpa - b0) / 100.0, 3)

            row: Dict[str, Optional[float]] = {
                "t_sec": t_sec,
                "rpm": _pick(raw, ("rpm", "pid_0C")),
                "map_kpa": map_kpa,
                "baro_kpa": baro_kpa,
                "boost_bar": boost_bar,
                "boost_target_bar": _pick(raw, ("boost_target_bar",)),
                "timing_deg": _pick(raw, ("timing_deg", "pid_0E")),
                "iat_c": _pick(raw, ("iat_c", "cact_b1s1_c", "pid_77", "pid_68", "pid_0F")),
                "coolant_c": _pick(raw, ("coolant_c", "pid_05")),
                "oil_c": _pick(raw, ("oil_c", "pid_5C")),
                "egt_c": _pick(raw, ("egt_c", "cat_b1s1_c", "pid_3C", "pid_78")),
                "throttle_pct": _pick(raw, ("throttle_pct", "pid_11")),
                "pedal_pct": _pick(raw, ("pedal_pct", "pedal_d_pct", "pid_49")),
                "load_pct": _pick(raw, ("load_pct", "calc_load_pct", "pid_04")),
                "speed_kmh": _pick(raw, ("speed_kmh", "pid_0D")),
                "lambda1": _pick(raw, ("lambda1", "lambda_b1", "pid_34", "pid_24", "pid_44")),
                "rail_kpa": _pick(raw, ("rail_kpa", "pid_6D", "pid_23", "pid_59")),
                "tq_nm": _pick(raw, ("tq_nm", "torque_nm")),
                "stft_b1": _pick(raw, ("stft_b1", "stft_b1_pct", "pid_06")),
                "ltft_b1": _pick(raw, ("ltft_b1", "ltft_b1_pct", "pid_07")),
                "burst_mode": _pick(raw, ("burst_mode",)),
            }
            parsed.append(row)
    return parsed


def _col_vals(rows: List[Dict[str, Optional[float]]], key: str) -> List[float]:
    return [float(r[key]) for r in rows if r.get(key) is not None]


def detect_wot_segment(
    rows: List[Dict[str, Optional[float]]],
    throttle_thresh: float = 70.0,
) -> Optional[Tuple[int, int]]:
    """自动识别转速爬升幅度最大的高负荷/大油门加速段。"""
    best_span: Optional[Tuple[int, int]] = None
    best_gain = -1.0
    n = len(rows)
    i = 0
    while i < n:
        r = rows[i]
        is_hi = (
            (r["throttle_pct"] is not None and r["throttle_pct"] >= throttle_thresh)
            or (r["pedal_pct"] is not None and r["pedal_pct"] >= throttle_thresh)
            or (r["boost_bar"] is not None and r["boost_bar"] >= 0.45)
        )
        if not is_hi:
            i += 1
            continue
        j = i
        while j < n:
            rj = rows[j]
            still = (
                (rj["throttle_pct"] is not None and rj["throttle_pct"] >= throttle_thresh - 10.0)
                or (rj["pedal_pct"] is not None and rj["pedal_pct"] >= throttle_thresh - 10.0)
                or (rj["boost_bar"] is not None and rj["boost_bar"] >= 0.30)
            )
            if not still:
                break
            j += 1
        rpms = [float(x["rpm"]) for x in rows[i:j] if x.get("rpm") is not None]
        if len(rpms) >= 5:
            gain = max(rpms) - min(rpms)
            if gain > best_gain:
                best_gain = gain
                best_span = (i, j)
        i = j + 1
    return best_span


def detect_timing_drops(
    rows: List[Dict[str, Optional[float]]],
    drop_deg: float = -3.0,
) -> List[Tuple[float, float]]:
    """检测高负荷转速上升段中单步点火角骤降（可能提示爆震退点火或换挡减扭）。"""
    drops: List[Tuple[float, float]] = []
    pts = [
        (float(r["rpm"]), float(r["timing_deg"]), r.get("throttle_pct"), r.get("boost_bar"))
        for r in rows
        if r.get("rpm") is not None and r.get("timing_deg") is not None
    ]
    for k in range(1, len(pts)):
        rpm0, ign0, _, _ = pts[k - 1]
        rpm1, ign1, thr1, bst1 = pts[k]
        high_load = (thr1 is not None and thr1 >= 60.0) or (bst1 is not None and bst1 >= 0.35)
        if high_load and rpm1 > rpm0 and (ign1 - ign0) <= drop_deg:
            drops.append((rpm1, round(ign1 - ign0, 2)))
    return drops


def compute_summary(path: Path, rows: List[Dict[str, Optional[float]]]) -> Dict[str, Any]:
    t_vals = _col_vals(rows, "t_sec")
    duration_s = (max(t_vals) - min(t_vals)) if len(t_vals) >= 2 else 0.0
    avg_hz = len(rows) / duration_s if duration_s > 0 else 0.0

    wot_span = detect_wot_segment(rows)
    wot_rows = rows[wot_span[0] : wot_span[1]] if wot_span else []
    ign_drops = detect_timing_drops(wot_rows if wot_rows else rows)

    def stats(key: str) -> Optional[Dict[str, float]]:
        vals = _col_vals(rows, key)
        if not vals:
            return None
        return {
            "min": round(min(vals), 3),
            "median": round(statistics.median(vals), 3),
            "max": round(max(vals), 3),
        }

    burst_rows = [r for r in rows if r.get("burst_mode") == 1.0]
    return {
        "file": path.name,
        "rows": len(rows),
        "duration_s": round(duration_s, 1),
        "avg_hz": round(avg_hz, 2),
        "burst_rows": len(burst_rows),
        "wot_rows": len(wot_rows),
        "wot_span": list(wot_span) if wot_span else None,
        "ign_drops": ign_drops,
        "metrics": {
            k: stats(k)
            for k in (
                "rpm", "boost_bar", "timing_deg", "iat_c", "coolant_c", "oil_c",
                "egt_c", "lambda1", "rail_kpa", "tq_nm", "load_pct", "speed_kmh",
                "stft_b1", "ltft_b1",
            )
        },
    }


def format_report_markdown(summary: Dict[str, Any], lang: str = "zh") -> str:
    en = lang.lower().startswith("en")
    m = summary["metrics"]
    lines: List[str] = []

    if en:
        lines.append(f"# OBD Vehicle Health Report — `{summary['file']}`")
        lines.append("")
        lines.append(
            f"- **Samples**: `{summary['rows']}` rows | **Duration**: `{summary['duration_s']} s` "
            f"| **Avg Rate**: `{summary['avg_hz']} Hz`"
            + (f" | **Burst Samples**: `{summary['burst_rows']}`" if summary["burst_rows"] else "")
        )
    else:
        lines.append(f"# 行车 OBD 数据自动体检报告 — `{summary['file']}`")
        lines.append("")
        lines.append(
            f"- **总采样行数**: `{summary['rows']}` 行 | **行程时长**: `{summary['duration_s']} 秒` "
            f"| **平均采样率**: `{summary['avg_hz']} Hz`"
            + (f" | **加速提频帧数**: `{summary['burst_rows']}` 行" if summary["burst_rows"] else "")
        )

    labels = [
        ("rpm", "Engine RPM", "发动机转速", "rpm", 1),
        ("boost_bar", "Relative Boost", "相对增压压力", "bar", 2),
        ("timing_deg", "Ignition Timing", "点火提前角", "°", 1),
        ("iat_c", "Intake / Post-IC Temp", "进气/中冷后温度", "°C", 1),
        ("coolant_c", "Coolant Temp", "冷却液温度", "°C", 1),
        ("oil_c", "Engine Oil Temp", "机油温度", "°C", 1),
        ("egt_c", "Exhaust / Cat Temp", "排温 / 三元温度", "°C", 1),
        ("lambda1", "Wideband AFR (Lambda)", "宽域空燃比 (Lambda)", "λ", 3),
        ("rail_kpa", "Fuel Rail Pressure", "高压油轨压力", "kPa", 0),
        ("tq_nm", "Estimated Torque", "发动机输出扭矩", "Nm", 1),
        ("load_pct", "Calculated Load", "计算负荷", "%", 1),
        ("speed_kmh", "Vehicle Speed", "车速", "km/h", 0),
        ("stft_b1", "Short-Term Fuel Trim B1", "短期燃油修正 (STFT B1)", "%", 2),
        ("ltft_b1", "Long-Term Fuel Trim B1", "长期燃油修正 (LTFT B1)", "%", 2),
    ]

    lines.append("")
    lines.append("## Core Metrics Summary" if en else "## 一、核心指标极值统计")
    lines.append("")
    if en:
        lines.append("| Metric | Min | Median | Max | Unit |")
        lines.append("| :--- | ---: | ---: | ---: | :--- |")
    else:
        lines.append("| 指标 | 最小值 | 中位数 | 最大值 | 单位 |")
        lines.append("| :--- | ---: | ---: | ---: | :--- |")

    for key, en_name, zh_name, unit, dec in labels:
        st = m.get(key)
        if not st:
            continue
        fmt = f"{{:.{dec}f}}"
        title = en_name if en else zh_name
        lines.append(
            f"| {title} | {fmt.format(st['min'])} | {fmt.format(st['median'])} | {fmt.format(st['max'])} | {unit} |"
        )

    # 自动健康研判
    lines.append("")
    lines.append("## Automated Health Checks" if en else "## 二、自动健康研判")
    lines.append("")
    notes: List[str] = []

    ltft = m.get("ltft_b1")
    if ltft:
        med = ltft["median"]
        if abs(med) <= 5.0:
            notes.append(
                f"- ✅ **Fuel Trim**: Median LTFT `{med:+.2f}%` (within ±5%, healthy air/fuel metering)."
                if en else
                f"- ✅ **长期燃油修正 (LTFT)**：中位数 `{med:+.2f}%`（处于 ±5% 健康区间，无明显进气漏气或喷油偏移）。"
            )
        elif abs(med) <= 10.0:
            notes.append(
                f"- ⚠️ **Fuel Trim**: Median LTFT `{med:+.2f}%` (mild drift; monitor fuel quality / intake seal)."
                if en else
                f"- ⚠️ **长期燃油修正 (LTFT)**：中位数 `{med:+.2f}%`（轻度偏移，建议关注油品、节气门积碳或进气管路）。"
            )
        else:
            notes.append(
                f"- 🚨 **Fuel Trim**: Median LTFT `{med:+.2f}%` (high drift; inspect vacuum leak, MAF/MAP, or injectors)."
                if en else
                f"- 🚨 **长期燃油修正 (LTFT)**：中位数 `{med:+.2f}%`（偏大，建议排查真空/进气管漏气、氧传感器或积碳）。"
            )

    iat = m.get("iat_c")
    if iat:
        rise = iat["max"] - iat["min"]
        if iat["max"] >= 58.0:
            notes.append(
                f"- ⚠️ **Intake Cooling**: Peak IAT `{iat['max']:.1f}°C` (rise `{rise:.1f}°C`), heat-soak timing pull possible."
                if en else
                f"- ⚠️ **进气散热**：进气/中冷后温最高达 `{iat['max']:.1f}°C`（温升 `{rise:.1f}°C`），高温区间易触发热保护退点火。"
            )
        else:
            notes.append(
                f"- ✅ **Intake Cooling**: Peak IAT `{iat['max']:.1f}°C` (rise `{rise:.1f}°C`), cooling margin looks healthy."
                if en else
                f"- ✅ **进气散热**：进气/中冷后温最高 `{iat['max']:.1f}°C`（温升 `{rise:.1f}°C`），中冷散热状态良好。"
            )

    boost = m.get("boost_bar")
    if boost:
        pk = boost["max"]
        if pk < 0.35:
            notes.append(
                f"- ℹ️ **Boost**: Peak relative boost `{pk:.2f} bar` (light load / idle or naturally aspirated operation)."
                if en else
                f"- ℹ️ **增压负荷**：本次最大相对增压 `{pk:.2f} bar`，属于怠速/轻负荷工况（或自然吸气发动机）。"
            )
        else:
            notes.append(
                f"- ✅ **Boost**: Peak relative boost **`{pk:.2f} bar`** (`{pk * 14.5038:.1f} PSI`)."
                if en else
                f"- ✅ **增压峰值**：记录到有效正增压 **`{pk:.2f} bar`**（约 `{pk * 14.5038:.1f} PSI`）。"
            )

    egt = m.get("egt_c")
    if egt:
        if egt["max"] >= 930.0:
            notes.append(
                f"- ⚠️ **Exhaust Temp**: Peak EGT/Catalyst temp `{egt['max']:.0f}°C` (high thermal load)."
                if en else
                f"- ⚠️ **排温监测**：三元/排气温度峰值达 `{egt['max']:.0f}°C`，高负荷热负荷偏高，建议关注富油保护。"
            )
        else:
            notes.append(
                f"- ✅ **Exhaust Temp**: Peak EGT/Catalyst temp `{egt['max']:.0f}°C` (normal operating range)."
                if en else
                f"- ✅ **排温监测**：三元/排气温度峰值 `{egt['max']:.0f}°C`，处于正常热管理区间。"
            )

    drops = summary["ign_drops"]
    if drops:
        detail = ", ".join(f"{r:.0f}rpm({d:+.1f}°)" for r, d in drops[:5])
        notes.append(
            f"- ⚠️ **Ignition Stability**: Detected `{len(drops)}` sharp timing drop(s) under rising-RPM load: `{detail}`."
            if en else
            f"- ⚠️ **高负荷点火稳定性**：在转速上升的高负荷段检出 `{len(drops)}` 处点火角骤降（可能为爆震退点火或换挡减扭）：`{detail}`。"
        )
    elif m.get("timing_deg"):
        notes.append(
            "- ✅ **Ignition Stability**: No sharp single-step timing retard detected during high-load acceleration."
            if en else
            "- ✅ **高负荷点火稳定性**：未检出明显的高负荷单步点火骤降，点火曲线平滑。"
        )

    if not notes:
        notes.append(
            "- ℹ️ Limited telemetry channels present in this CSV."
            if en else
            "- ℹ️ 当前 CSV 可用通道有限，建议在热车行驶后再次采集完整数据。"
        )

    lines.extend(notes)
    lines.append("")
    return "\n".join(lines)


def render_light_chart(
    rows: List[Dict[str, Optional[float]]],
    summary: Dict[str, Any],
    out_png: Path,
    lang: str = "zh",
    x_axis: str = "time",
) -> Path:
    """绘制明亮浅色高对比度 4 子图体检曲线 PNG（仅在启用 --plot 时按需导入 matplotlib）。"""
    try:
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError as exc:
        raise RuntimeError(
            "绘图需要安装 matplotlib（pip install matplotlib）；纯文字报告无需任何依赖。"
        ) from exc

    en = lang.lower().startswith("en")
    plt.rcParams["font.sans-serif"] = [
        "PingFang SC",
        "Hiragino Sans GB",
        "Noto Sans CJK SC",
        "Microsoft YaHei",
        "SimHei",
        "Arial Unicode MS",
        "DejaVu Sans",
    ]
    plt.rcParams["axes.unicode_minus"] = False

    # 如果按 RPM 绘制且检出 WOT 加速段，仅截取加速段避免折返线
    seg = rows
    if x_axis == "rpm" and summary.get("wot_span"):
        s_i, e_i = summary["wot_span"]
        if e_i - s_i >= 5:
            seg = rows[s_i:e_i]

    t0 = next((r["t_sec"] for r in seg if r["t_sec"] is not None), 0.0) or 0.0
    xs = [
        (r["rpm"] if x_axis == "rpm" else ((r["t_sec"] - t0) if r["t_sec"] is not None else float(i)))
        for i, r in enumerate(seg)
    ]

    def series(key: str, scale: float = 1.0) -> Tuple[List[float], List[float]]:
        px: List[float] = []
        py: List[float] = []
        for x, r in zip(xs, seg):
            v = r.get(key)
            if x is not None and v is not None:
                px.append(float(x))
                py.append(float(v) * scale)
        return px, py

    fig, axes = plt.subplots(4, 1, figsize=(11.5, 13.0), sharex=True, facecolor="#F8FAFC")
    title = (
        f"OBD Telemetry Health Chart  |  {summary['file']}  ({summary['rows']} rows, {summary['avg_hz']} Hz)"
        if en else
        f"OBD 行车体检曲线  |  {summary['file']}  ({summary['rows']} 行, {summary['avg_hz']} Hz)"
    )
    fig.suptitle(title, fontsize=14, fontweight="bold", color="#0F172A", y=0.985)

    for ax in axes:
        ax.set_facecolor("#FFFFFF")
        ax.grid(True, linestyle="--", alpha=0.45, color="#CBD5E1")
        ax.tick_params(colors="#334155")
        ax.spines["top"].set_visible(False)
        ax.spines["right"].set_visible(False)
        ax.spines["left"].set_color("#94A3B8")
        ax.spines["bottom"].set_color("#94A3B8")

    # 子图 1：按时间轴绘「转速 & 相对增压」；按转速轴绘「相对增压 & 节气门」避免 RPM vs RPM 斜线
    ax0 = axes[0]
    bx, by = series("boost_bar")
    btx, bty = series("boost_target_bar")
    if x_axis == "rpm":
        thx, thy = series("throttle_pct")
        if bx:
            ax0.plot(bx, by, color="#0D9488", linewidth=2.2, label="Relative Boost (bar)" if en else "相对增压 (bar)")
        if btx:
            ax0.plot(btx, bty, color="#94A3B8", linestyle="--", linewidth=1.4, label="Target Boost" if en else "目标增压")
        ax0.set_ylabel("Boost (bar)" if en else "相对增压 (bar)", color="#0D9488", fontweight="bold")
        if bx or btx:
            ax0.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
        if thx:
            ax0_r = ax0.twinx()
            ax0_r.plot(thx, thy, color="#0284C7", linewidth=1.6, alpha=0.8, label="Throttle (%)" if en else "节气门 (%)")
            ax0_r.set_ylabel("Throttle (%)" if en else "节气门 (%)", color="#0284C7", fontweight="bold")
            ax0_r.set_ylim(0, 108)
            ax0_r.spines["top"].set_visible(False)
            ax0_r.legend(loc="upper right", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    else:
        rx, ry = series("rpm")
        if rx:
            ax0.plot(rx, ry, color="#0284C7", linewidth=2.0, label="Engine RPM" if en else "发动机转速 (rpm)")
        ax0.set_ylabel("RPM" if en else "转速 (rpm)", color="#0284C7", fontweight="bold")
        if rx:
            ax0.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
        if bx:
            ax0_r = ax0.twinx()
            ax0_r.plot(bx, by, color="#0D9488", linewidth=2.2, label="Relative Boost (bar)" if en else "相对增压 (bar)")
            if btx:
                ax0_r.plot(btx, bty, color="#94A3B8", linestyle="--", linewidth=1.4, label="Target Boost" if en else "目标增压")
            ax0_r.set_ylabel("Boost (bar)" if en else "相对增压 (bar)", color="#0D9488", fontweight="bold")
            ax0_r.spines["top"].set_visible(False)
            ax0_r.legend(loc="upper right", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")

    # 子图 2：点火提前角 (°)（同步标注高负荷骤降点）
    ax1 = axes[1]
    ix, iy = series("timing_deg")
    if ix:
        ax1.plot(ix, iy, color="#EA580C", linewidth=2.2, label="Ignition Timing (°)" if en else "点火提前角 (°)")
        drop_xs: List[float] = []
        prev_rpm: Optional[float] = None
        prev_ign: Optional[float] = None
        for x, r in zip(xs, seg):
            rv, iv = r.get("rpm"), r.get("timing_deg")
            if x is None or rv is None or iv is None:
                continue
            hi = (r.get("throttle_pct") is not None and r["throttle_pct"] >= 60.0) or (
                r.get("boost_bar") is not None and r["boost_bar"] >= 0.35
            )
            if prev_rpm is not None and prev_ign is not None and hi and rv > prev_rpm and (iv - prev_ign) <= -3.0:
                drop_xs.append(float(x))
            prev_rpm, prev_ign = rv, iv
        for idx_d, dx in enumerate(drop_xs):
            ax1.axvline(
                dx,
                color="#DC2626",
                linestyle=":",
                linewidth=1.5,
                alpha=0.75,
                label=("Timing Drop" if en else "检出退点火骤降") if idx_d == 0 else None,
            )
        ax1.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    ax1.set_ylabel("Timing (°)" if en else "点火角 (°)", color="#EA580C", fontweight="bold")

    # 子图 3：中冷后/进气温 (°C) & 排温/三元温度 (°C)
    ax2 = axes[2]
    iat_x, iat_y = series("iat_c")
    egt_x, egt_y = series("egt_c")
    if iat_x:
        ax2.plot(iat_x, iat_y, color="#DC2626", linewidth=2.1, label="Intake / Post-IC Temp (°C)" if en else "中冷后/进气温 (°C)")
        ax2.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    ax2.set_ylabel("IAT (°C)" if en else "进气温 (°C)", color="#DC2626", fontweight="bold")
    if egt_x:
        ax2_r = ax2.twinx()
        ax2_r.plot(egt_x, egt_y, color="#B45309", linewidth=1.9, linestyle="-.", label="EGT / Cat Temp (°C)" if en else "排温/三元温 (°C)")
        ax2_r.set_ylabel("EGT (°C)" if en else "排温 (°C)", color="#B45309", fontweight="bold")
        ax2_r.spines["top"].set_visible(False)
        ax2_r.legend(loc="upper right", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")

    # 子图 4：宽域空燃比 (Lambda) & 高压油轨压 (MPa)
    ax3 = axes[3]
    lx, ly = series("lambda1")
    rail_x, rail_y = series("rail_kpa", scale=0.001)
    if lx:
        ax3.plot(lx, ly, color="#7C3AED", linewidth=2.1, label="Wideband Lambda (λ)" if en else "宽域空燃比 (λ)")
        ax3.axhline(1.0, color="#94A3B8", linestyle=":", alpha=0.7)
        ax3.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    ax3.set_ylabel("Lambda (λ)", color="#7C3AED", fontweight="bold")
    if rail_x:
        ax3_r = ax3.twinx()
        ax3_r.plot(rail_x, rail_y, color="#2563EB", linewidth=1.9, linestyle="--", label="Fuel Rail (MPa)" if en else "高压油轨压 (MPa)")
        ax3_r.set_ylabel("Rail (MPa)" if en else "油轨压 (MPa)", color="#2563EB", fontweight="bold")
        ax3_r.spines["top"].set_visible(False)
        ax3_r.legend(loc="upper right", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")

    ax3.set_xlabel(
        ("Engine Speed (RPM)" if x_axis == "rpm" else "Elapsed Time (s)")
        if en else
        ("发动机转速 (RPM)" if x_axis == "rpm" else "行程时间 (秒)"),
        fontsize=11,
        fontweight="bold",
        color="#0F172A",
    )

    fig.tight_layout(rect=(0.0, 0.0, 1.0, 0.965))
    out_png.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(out_png, dpi=150)
    plt.close(fig)
    return out_png


def analyze_file(
    csv_path: Path,
    lang: str = "zh",
    plot: bool = False,
    out_md: Optional[Path] = None,
    out_png: Optional[Path] = None,
    x_axis: str = "time",
) -> Tuple[str, Dict[str, Any], Optional[Path]]:
    rows = load_trip_rows(csv_path)
    if not rows:
        raise ValueError(f"CSV 文件为空或无有效数据行: {csv_path}")
    summary = compute_summary(csv_path, rows)
    report_md = format_report_markdown(summary, lang=lang)

    if out_md is not None:
        out_md.parent.mkdir(parents=True, exist_ok=True)
        out_md.write_text(report_md, encoding="utf-8")

    chart_path: Optional[Path] = None
    if plot:
        target_png = out_png or csv_path.with_name(f"{csv_path.stem}_chart.png")
        chart_path = render_light_chart(rows, summary, target_png, lang=lang, x_axis=x_axis)

    return report_md, summary, chart_path


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="OBD BLE Blackbox 行程 CSV 自动体检分析与明亮浅色绘图工具")
    parser.add_argument("csv_file", help="待分析的行程 CSV 路径")
    parser.add_argument("--lang", choices=("zh", "en"), default="zh", help="报告与图表语言（默认 zh）")
    parser.add_argument("--plot", action="store_true", help="生成明亮浅色多子图 PNG 体检曲线（需 matplotlib）")
    parser.add_argument("--x-axis", choices=("time", "rpm"), default="time", help="曲线横轴类型（默认 time）")
    parser.add_argument("--out-md", help="可选：将 Markdown 报告保存至指定路径")
    parser.add_argument("--out-png", help="可选：指定输出 PNG 曲线图路径")
    args = parser.parse_args(argv)

    csv_path = Path(args.csv_file)
    if not csv_path.is_file():
        print(f"ERROR: 找不到 CSV 文件: {csv_path}", file=sys.stderr)
        return 1

    try:
        md, _, chart = analyze_file(
            csv_path,
            lang=args.lang,
            plot=args.plot,
            out_md=Path(args.out_md) if args.out_md else None,
            out_png=Path(args.out_png) if args.out_png else None,
            x_axis=args.x_axis,
        )
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    print(md)
    if chart:
        print(f"[CHART] {chart}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
