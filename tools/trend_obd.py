#!/usr/bin/env python3
"""
OBD BLE Blackbox 多趟行程长期健康趋势分析与明亮浅色绘图工具。

特点：
1. 零第三方依赖核心：扫描 trips/*.csv（与可选 probes/*.json），按时间顺序输出跨趟次健康趋势 Markdown；
2. 追踪 12V 电瓶电压衰减趋势、长期燃油修正 (LTFT) 漂移、增压峰值/退点火稳定性与进气散热温升变化；
3. 启用 --plot 后使用 matplotlib 生成明亮浅色 4 子图长期趋势 PNG 曲线。
"""

import argparse
import json
import re
import statistics
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from analyze_obd import compute_summary, load_trip_rows
from obd_common import parse_isotp_payload, parse_obd_dtcs, parse_uds_1902


def _parse_voltage(raw: Any) -> Optional[float]:
    if raw is None:
        return None
    m = re.search(r"(\d+(?:\.\d+)?)", str(raw))
    return float(m.group(1)) if m else None


def _short_label(name: str) -> str:
    m = re.search(r"(\d{4})(\d{2})(\d{2})[_-](\d{2})(\d{2})", name)
    if m:
        return f"{m.group(2)}-{m.group(3)} {m.group(4)}:{m.group(5)}"
    stem = Path(name).stem
    return stem[-14:] if len(stem) > 14 else stem


def _extract_probe_dtcs(obj: Dict[str, Any]) -> List[str]:
    """同时兼容桌面 ble_probe.py 与 Android 端上传的 probe JSON 故障码提取。"""
    seen: List[str] = []

    def add(code: str) -> None:
        if code and code not in seen:
            seen.append(code)

    if isinstance(obj.get("obd_dtcs"), dict):
        for group in obj["obd_dtcs"].values():
            if isinstance(group, list):
                for c in group:
                    add(str(c))
    if isinstance(obj.get("obd_03_raw"), str):
        for c in parse_obd_dtcs(0x43, parse_isotp_payload(obj["obd_03_raw"])):
            add(c)

    ecu_sources: Dict[str, Any] = {}
    if isinstance(obj.get("ecus"), dict):
        ecu_sources.update(obj["ecus"])
    for key in ("engine_7E0", "tcu_7E1"):
        if isinstance(obj.get(key), dict) and key not in ecu_sources:
            ecu_sources[key] = obj[key]

    for ecu_obj in ecu_sources.values():
        if not isinstance(ecu_obj, dict):
            continue
        if isinstance(ecu_obj.get("uds_dtcs"), list):
            for d in ecu_obj["uds_dtcs"]:
                if isinstance(d, dict) and d.get("sae_code"):
                    add(str(d["sae_code"]))
        if isinstance(ecu_obj.get("uds_active_dtc_raw"), str):
            for d in parse_uds_1902(parse_isotp_payload(ecu_obj["uds_active_dtc_raw"])):
                add(str(d.get("sae_code") or ""))
    return seen


def _apply_sparse_xticks(ax: Any, xs: List[int], labels: List[str], max_ticks: int = 10) -> None:
    """当行程数量较多时自动抽稀并轻度旋转 X 轴标签，避免数十趟记录挤成黑块。"""
    if not xs:
        return
    if len(xs) <= max_ticks:
        ax.set_xticks(xs)
        ax.set_xticklabels(labels, fontsize=9)
        return
    step = max(1, (len(xs) + max_ticks - 1) // max_ticks)
    sel = list(range(0, len(xs), step))
    if sel[-1] != len(xs) - 1:
        sel.append(len(xs) - 1)
    ax.set_xticks([xs[i] for i in sel])
    ax.set_xticklabels([labels[i] for i in sel], fontsize=8.5, rotation=25, ha="right")


def collect_trip_trends(trips_dir: Path, probes_dir: Optional[Path] = None) -> Dict[str, Any]:
    trip_records: List[Dict[str, Any]] = []
    for csv_path in sorted(trips_dir.glob("*.csv")):
        try:
            rows = load_trip_rows(csv_path)
            if len(rows) < 2:
                continue
            s = compute_summary(csv_path, rows)
        except Exception:
            continue
        m = s["metrics"]
        iat = m.get("iat_c")
        trip_records.append(
            {
                "file": csv_path.name,
                "label": _short_label(csv_path.name),
                "rows": s["rows"],
                "duration_s": s["duration_s"],
                "peak_boost_bar": m["boost_bar"]["max"] if m.get("boost_bar") else None,
                "median_ltft_pct": m["ltft_b1"]["median"] if m.get("ltft_b1") else None,
                "max_iat_c": iat["max"] if iat else None,
                "iat_rise_c": round(iat["max"] - iat["min"], 1) if iat else None,
                "max_coolant_c": m["coolant_c"]["max"] if m.get("coolant_c") else None,
                "max_oil_c": m["oil_c"]["max"] if m.get("oil_c") else None,
                "ign_drops_count": len(s["ign_drops"]),
            }
        )

    probe_records: List[Dict[str, Any]] = []
    if probes_dir and probes_dir.is_dir():
        for jp in sorted(probes_dir.glob("*.json")):
            try:
                obj = json.loads(jp.read_text(encoding="utf-8"))
            except Exception:
                continue
            v = _parse_voltage(obj.get("voltage") or (obj.get("adapter") or {}).get("voltage"))
            dtcs = _extract_probe_dtcs(obj)
            probe_records.append(
                {
                    "file": jp.name,
                    "label": _short_label(jp.name),
                    "voltage_v": v,
                    "dtc_count": len(dtcs),
                    "dtcs": dtcs,
                }
            )

    return {"trips": trip_records, "probes": probe_records}


def format_trend_markdown(data: Dict[str, Any], lang: str = "zh") -> str:
    en = lang.lower().startswith("en")
    trips = data["trips"]
    probes = data["probes"]
    lines: List[str] = []

    if en:
        lines.append(f"# Multi-Trip OBD Vehicle Health Trend ({len(trips)} Trips)")
        lines.append("")
        total_min = sum(t["duration_s"] for t in trips) / 60.0
        lines.append(f"- **Analyzed Trips**: `{len(trips)}` | **Total Logged Duration**: `{total_min:.1f} min` | **Probes**: `{len(probes)}`")
    else:
        lines.append(f"# 多趟行车 OBD 长期健康趋势报告（共 {len(trips)} 趟）")
        lines.append("")
        total_min = sum(t["duration_s"] for t in trips) / 60.0
        lines.append(f"- **统计趟数**: `{len(trips)}` 趟 | **累计记录时长**: `{total_min:.1f} 分钟` | **身份/电瓶摸底**: `{len(probes)}` 次")

    lines.append("")
    lines.append("## Per-Trip Summary" if en else "## 一、逐趟核心指标对比")
    lines.append("")
    if en:
        lines.append("| Trip | Dur (s) | Peak Boost (bar) | Med LTFT (%) | Peak IAT (°C) | Coolant (°C) | Oil (°C) | Timing Drops |")
        lines.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
    else:
        lines.append("| 行程 | 时长(秒) | 增压峰值(bar) | 长期油修(%) | 最高进气温(°C) | 水温(°C) | 机油温(°C) | 退点火次数 |")
        lines.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")

    def _fmt(v: Optional[float], spec: str) -> str:
        return spec.format(v) if v is not None else "--"

    for t in trips:
        lines.append(
            f"| {t['label']} | {t['duration_s']:.0f} | {_fmt(t['peak_boost_bar'], '{:.2f}')} | "
            f"{_fmt(t['median_ltft_pct'], '{:+.2f}')} | {_fmt(t['max_iat_c'], '{:.1f}')} | "
            f"{_fmt(t['max_coolant_c'], '{:.0f}')} | {_fmt(t['max_oil_c'], '{:.0f}')} | {t['ign_drops_count']} |"
        )

    lines.append("")
    lines.append("## Longitudinal Health Assessment" if en else "## 二、长期趋势自动研判")
    lines.append("")
    notes: List[str] = []

    volts = [p["voltage_v"] for p in probes if p.get("voltage_v") is not None]
    if volts:
        latest_v = volts[-1]
        drop_v = volts[0] - latest_v if len(volts) >= 2 else 0.0
        if latest_v < 11.9 or drop_v >= 0.45:
            notes.append(
                f"- ⚠️ **12V Battery**: Latest `{latest_v:.2f}V` (range `{min(volts):.2f}–{max(volts):.2f}V`); check battery health."
                if en else
                f"- ⚠️ **电瓶电压趋势**：最新 `{latest_v:.2f}V`（历史区间 `{min(volts):.2f}～{max(volts):.2f}V`），偏低或呈下行趋势，建议检查蓄电池健康度。"
            )
        else:
            notes.append(
                f"- ✅ **12V Battery**: Stable across {len(volts)} checks (`{min(volts):.2f}–{max(volts):.2f}V`, latest `{latest_v:.2f}V`)."
                if en else
                f"- ✅ **电瓶电压趋势**：共 {len(volts)} 次记录保持稳定（`{min(volts):.2f}～{max(volts):.2f}V`，最新 `{latest_v:.2f}V`）。"
            )

    ltfts = [t["median_ltft_pct"] for t in trips if t["median_ltft_pct"] is not None]
    if ltfts:
        avg_ltft = statistics.mean(ltfts)
        drift = abs(ltfts[-1] - ltfts[0]) if len(ltfts) >= 2 else 0.0
        if abs(avg_ltft) > 6.0 or drift > 4.0:
            notes.append(
                f"- ⚠️ **Fuel Trim Drift**: Mean LTFT `{avg_ltft:+.2f}%` (delta `{drift:.2f}%`); inspect intake seal or fuel quality."
                if en else
                f"- ⚠️ **长期燃油修正漂移**：多趟均值 `{avg_ltft:+.2f}%`（首末漂移 `{drift:.2f}%`），建议关注油品、节气门积碳或进气管路密封。"
            )
        else:
            notes.append(
                f"- ✅ **Fuel Trim Stability**: Mean LTFT `{avg_ltft:+.2f}%` across {len(ltfts)} trips (tight within ±5%)."
                if en else
                f"- ✅ **长期燃油修正稳定**：{len(ltfts)} 趟均值 `{avg_ltft:+.2f}%`，空燃比长期闭环一致健康。"
            )

    boosts = [t["peak_boost_bar"] for t in trips if t["peak_boost_bar"] is not None]
    total_drops = sum(t["ign_drops_count"] for t in trips)
    if boosts:
        notes.append(
            f"- ℹ️ **Boost & Knock Summary**: Peak boost range `{min(boosts):.2f}–{max(boosts):.2f} bar`; total sharp timing drops `{total_drops}` across {len(trips)} trips."
            if en else
            f"- ℹ️ **增压与抗爆汇总**：跨趟峰值相对增压 `{min(boosts):.2f}～{max(boosts):.2f} bar`，累计检出高负荷单步退点火 `{total_drops}` 次。"
        )

    all_probe_dtcs: List[str] = []
    for p in probes:
        for c in p.get("dtcs") or []:
            if c not in all_probe_dtcs:
                all_probe_dtcs.append(c)
    if all_probe_dtcs:
        notes.append(
            f"- ⚠️ **Recorded DTCs**: Observed `{len(all_probe_dtcs)}` unique code(s) across probes: `{', '.join(all_probe_dtcs[:8])}`."
            if en else
            f"- ⚠️ **历史故障码记录**：在摸底快照中累计发现 `{len(all_probe_dtcs)}` 个故障码：`{', '.join(all_probe_dtcs[:8])}`，建议结合实车状态排查。"
        )

    if not notes:
        notes.append("- ℹ️ Not enough multi-trip samples yet." if en else "- ℹ️ 有效多趟样本较少，建议积累多趟行车数据后再看趋势。")

    lines.extend(notes)
    lines.append("")
    return "\n".join(lines)


def render_trend_chart(data: Dict[str, Any], out_png: Path, lang: str = "zh") -> Path:
    try:
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError as exc:
        raise RuntimeError("绘图需要安装 matplotlib（pip install matplotlib）。") from exc

    en = lang.lower().startswith("en")
    plt.rcParams["font.sans-serif"] = [
        "PingFang SC", "Hiragino Sans GB", "Noto Sans CJK SC",
        "Microsoft YaHei", "SimHei", "DejaVu Sans",
    ]
    plt.rcParams["axes.unicode_minus"] = False

    trips = data["trips"]
    probes = data["probes"]
    xs = list(range(len(trips)))
    labels = [t["label"] for t in trips]

    fig, axes = plt.subplots(4, 1, figsize=(11.5, 13.0), facecolor="#F8FAFC")
    fig.suptitle(
        f"Multi-Trip OBD Health Trend  ({len(trips)} Trips)" if en else f"多趟行车 OBD 长期健康趋势  （共 {len(trips)} 趟）",
        fontsize=14, fontweight="bold", color="#0F172A", y=0.985,
    )

    for ax in axes:
        ax.set_facecolor("#FFFFFF")
        ax.grid(True, linestyle="--", alpha=0.45, color="#CBD5E1")
        ax.tick_params(colors="#334155")
        ax.spines["top"].set_visible(False)
        ax.spines["right"].set_visible(False)
        ax.spines["left"].set_color("#94A3B8")
        ax.spines["bottom"].set_color("#94A3B8")

    # 子图 1：12V 电瓶电压趋势（无 probe 数据时自动切换为水温/机油温峰值趋势）
    ax0 = axes[0]
    pv = [(i, p["voltage_v"]) for i, p in enumerate(probes) if p.get("voltage_v") is not None]
    if pv:
        ax0.plot([x for x, _ in pv], [y for _, y in pv], "o-", color="#0284C7", linewidth=2.2,
                 label="Battery Voltage (V)" if en else "电瓶电压 (V)")
        ax0.axhline(12.0, color="#DC2626", linestyle=":", alpha=0.7, label="12.0V Warning" if en else "12.0V 警戒线")
        ax0.set_ylabel("Voltage (V)" if en else "电压 (V)", color="#0284C7", fontweight="bold")
        _apply_sparse_xticks(ax0, [x for x, _ in pv], [probes[x]["label"] for x, _ in pv])
        ax0.legend(loc="upper right", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    else:
        cool = [(i, t["max_coolant_c"]) for i, t in enumerate(trips) if t["max_coolant_c"] is not None]
        oil = [(i, t["max_oil_c"]) for i, t in enumerate(trips) if t["max_oil_c"] is not None]
        if cool:
            ax0.plot([x for x, _ in cool], [y for _, y in cool], "o-", color="#0284C7", linewidth=2.0,
                     label="Peak Coolant (°C)" if en else "最高水温 (°C)")
        if oil:
            ax0.plot([x for x, _ in oil], [y for _, y in oil], "s--", color="#EA580C", linewidth=2.0,
                     label="Peak Oil Temp (°C)" if en else "最高机油温 (°C)")
        ax0.set_ylabel("Temp (°C)" if en else "温度 (°C)", color="#0284C7", fontweight="bold")
        _apply_sparse_xticks(ax0, xs, labels)
        if cool or oil:
            ax0.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")

    # 子图 2：长期燃油修正 LTFT 趋势（附 ±5% 绿色健康带）
    ax1 = axes[1]
    lt = [(i, t["median_ltft_pct"]) for i, t in enumerate(trips) if t["median_ltft_pct"] is not None]
    ax1.axhspan(-5.0, 5.0, color="#DCFCE7", alpha=0.55, label="Healthy ±5% Band" if en else "±5% 健康区间")
    if lt:
        ax1.plot([x for x, _ in lt], [y for _, y in lt], "o-", color="#0D9488", linewidth=2.2,
                 label="Median LTFT B1 (%)" if en else "长期燃油修正中位数 (%)")
    ax1.set_ylabel("LTFT (%)" if en else "长期油修 (%)", color="#0D9488", fontweight="bold")
    _apply_sparse_xticks(ax1, xs, labels)
    ax1.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")

    # 子图 3：峰值增压 (bar) 与高负荷退点火次数（主曲线置顶于柱状图之上，右轴采用整数刻度与顶部留白）
    from matplotlib.ticker import MaxNLocator

    ax2 = axes[2]
    bst = [(i, t["peak_boost_bar"]) for i, t in enumerate(trips) if t["peak_boost_bar"] is not None]
    if bst:
        ax2.plot([x for x, _ in bst], [y for _, y in bst], "o-", color="#2563EB", linewidth=2.2,
                 label="Peak Rel. Boost (bar)" if en else "峰值相对增压 (bar)")
    ax2.set_ylabel("Boost (bar)" if en else "增压峰值 (bar)", color="#2563EB", fontweight="bold")
    _apply_sparse_xticks(ax2, xs, labels)
    if bst:
        ax2.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    ax2_r = ax2.twinx()
    drop_counts = [t["ign_drops_count"] for t in trips]
    ax2_r.bar(xs, drop_counts, width=0.28, color="#FECACA", edgecolor="#EF4444",
              alpha=0.55, label="Timing Drops" if en else "退点火次数")
    ax2_r.set_ylim(0, max(2.4, max(drop_counts, default=0) * 1.45 + 0.6))
    ax2_r.yaxis.set_major_locator(MaxNLocator(integer=True))
    ax2_r.set_ylabel("Drops" if en else "退点火次数", color="#DC2626", fontweight="bold")
    ax2_r.spines["top"].set_visible(False)
    ax2_r.legend(loc="upper right", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")
    ax2.set_zorder(ax2_r.get_zorder() + 1)
    ax2.patch.set_visible(False)

    # 子图 4：进气温峰值 (°C) 与温升 (°C)
    ax3 = axes[3]
    iat_m = [(i, t["max_iat_c"]) for i, t in enumerate(trips) if t["max_iat_c"] is not None]
    iat_r = [(i, t["iat_rise_c"]) for i, t in enumerate(trips) if t["iat_rise_c"] is not None]
    if iat_m:
        ax3.plot([x for x, _ in iat_m], [y for _, y in iat_m], "o-", color="#DC2626", linewidth=2.1,
                 label="Peak IAT (°C)" if en else "最高进气温 (°C)")
    if iat_r:
        ax3.plot([x for x, _ in iat_r], [y for _, y in iat_r], "s--", color="#D97706", linewidth=1.8,
                 label="IAT Rise (°C)" if en else "单趟进气温升 (°C)")
    ax3.set_ylabel("Temp (°C)" if en else "温度 (°C)", color="#DC2626", fontweight="bold")
    ax3.set_xlabel("Trips (Chronological)" if en else "行程时间序列", fontsize=11, fontweight="bold", color="#0F172A")
    _apply_sparse_xticks(ax3, xs, labels)
    if iat_m or iat_r:
        ax3.legend(loc="upper left", frameon=True, facecolor="#FFFFFF", edgecolor="#E2E8F0")

    fig.tight_layout(rect=(0.0, 0.0, 1.0, 0.965))
    out_png.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(out_png, dpi=150)
    plt.close(fig)
    return out_png


def analyze_trend_dir(
    trips_dir: Path,
    probes_dir: Optional[Path] = None,
    lang: str = "zh",
    plot: bool = False,
    out_md: Optional[Path] = None,
    out_png: Optional[Path] = None,
) -> Tuple[str, Dict[str, Any], Optional[Path]]:
    data = collect_trip_trends(trips_dir, probes_dir=probes_dir)
    if not data["trips"]:
        raise ValueError(f"目录 {trips_dir} 下未找到有效行程 CSV（至少 2 行数据）。")
    md = format_trend_markdown(data, lang=lang)
    if out_md is not None:
        out_md.parent.mkdir(parents=True, exist_ok=True)
        out_md.write_text(md, encoding="utf-8")
    chart: Optional[Path] = None
    if plot:
        target = out_png or (trips_dir / "obd_health_trend.png")
        chart = render_trend_chart(data, target, lang=lang)
    return md, data, chart


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="OBD BLE Blackbox 多趟行程长期健康趋势体检工具")
    parser.add_argument("trips_dir", help="包含多趟行程 *.csv 的目录路径")
    parser.add_argument("--probes-dir", default="", help="可选：包含 probe_*.json 的目录（用于绘制电瓶电压趋势）")
    parser.add_argument("--lang", choices=("zh", "en"), default="zh", help="报告与图表语言（默认 zh）")
    parser.add_argument("--plot", action="store_true", help="输出明亮浅色 4 子图长期趋势 PNG（需 matplotlib）")
    parser.add_argument("--out-md", help="可选：保存 Markdown 趋势报告路径")
    parser.add_argument("--out-png", help="可选：指定输出 PNG 路径")
    args = parser.parse_args(argv)

    tdir = Path(args.trips_dir)
    if not tdir.is_dir():
        print(f"ERROR: 目录不存在: {tdir}", file=sys.stderr)
        return 1
    pdir = Path(args.probes_dir) if args.probes_dir else None

    try:
        md, _, chart = analyze_trend_dir(
            tdir,
            probes_dir=pdir,
            lang=args.lang,
            plot=args.plot,
            out_md=Path(args.out_md) if args.out_md else None,
            out_png=Path(args.out_png) if args.out_png else None,
        )
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(md)
    if chart:
        print(f"[TREND CHART] {chart}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
