#!/usr/bin/env python3
"""
全仓通用敏感信息与隐私合规正则审计脚本（CI + 本地发版前门禁）。

默认检测项（0 命中方可通过）：
  - 禁止落库的敏感文件类型（*.keystore / *.pem / *.key / *.apk / .env / *.csv 等）
  - 真实蓝牙 MAC 地址（仅放行显式文档占位符 AA:BB:CC:DD:EE:FF 等）
  - 真实 IPv4 地址（仅放行回环 127.0.0.1 / 0.0.0.0 与 RFC 5737 示例网段）
  - 私钥头、明文本地绝对路径 (/Users/... 或 C:\\Users\\...)
  - 真实 17 位车架号 VIN（仅放行显式 TESTVIN/SAMPLEVIN 测试占位值）
  - 车牌号格式

维护者可通过环境变量 AUDIT_EXTRA_REGEX 或参数 --extra-pattern 追加自定义私密检查正则（不落盘进仓库）。
"""

import argparse
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import List, Tuple

ROOT = Path(__file__).resolve().parent.parent

ALLOWED_MACS = {
    "AA:BB:CC:DD:EE:FF",
    "00:11:22:33:44:55",
    "11:22:33:44:55:66",
}

ALLOWED_IPS = {
    "127.0.0.1",
    "0.0.0.0",
    "192.0.2.1",
    "198.51.100.1",
    "203.0.113.1",
}

ALLOWED_SYNTHETIC_VINS = {
    "TESTVIN0000000001",
    "SAMPLEVIN00000001",
}

FORBIDDEN_FILES_PATTERNS = (
    "*.keystore",
    "*.jks",
    "*.p12",
    "*.pem",
    "*.key",
    "*.apk",
    "*.idsig",
    ".env",
    "*.csv",
)

TEXT_RULES: List[Tuple[str, re.Pattern]] = [
    ("private_key_header", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----")),
    ("hardcoded_local_home_path", re.compile(r"(/Users/[A-Za-z0-9._-]+|C:\\Users\\[A-Za-z0-9._-]+)")),
    ("bluetooth_mac_address", re.compile(r"\b[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}\b")),
    ("ipv4_address", re.compile(r"\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b")),
    ("cn_license_plate", re.compile(r"[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-Z][A-HJ-NP-Z0-9]{5,6}")),
    ("real_vin_candidate", re.compile(r"\b[A-HJ-NPR-Z0-9]{11}\d{6}\b")),
]


def list_repo_files() -> List[Path]:
    res = subprocess.run(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=True,
    )
    return [ROOT / ln.strip() for ln in res.stdout.splitlines() if (ROOT / ln.strip()).is_file()]


def scan_text(source_label: str, text: str, rules: List[Tuple[str, re.Pattern]]) -> List[str]:
    hits: List[str] = []
    if source_label == "scripts/audit_secrets.py":
        return hits

    for line_no, line in enumerate(text.splitlines(), 1):
        for rule_name, pat in rules:
            for m in pat.finditer(line):
                val = m.group(0)
                if rule_name == "bluetooth_mac_address" and val.upper().replace("-", ":") in ALLOWED_MACS:
                    continue
                if rule_name == "ipv4_address" and val in ALLOWED_IPS:
                    continue
                if rule_name == "real_vin_candidate" and val.upper() in ALLOWED_SYNTHETIC_VINS:
                    continue
                if rule_name == "ipv4_address" and re.search(r"(version|oid|rfc|android|sdk)", line, re.I):
                    continue
                hits.append(f"[{rule_name}] {source_label}:{line_no} -> {val!r}")
    return hits


def main() -> int:
    parser = argparse.ArgumentParser(description="全仓敏感信息与隐私正则审计工具")
    parser.add_argument(
        "--extra-pattern",
        action="append",
        default=[],
        help="可选：临时追加不区分大小写的自定义敏感正则（仅本次运行有效，不写入仓库）",
    )
    args = parser.parse_args()

    rules = list(TEXT_RULES)
    env_extra = os.environ.get("AUDIT_EXTRA_REGEX", "").strip()
    extra_list = list(args.extra_pattern) + ([env_extra] if env_extra else [])
    for idx, pat_str in enumerate(extra_list):
        rules.append((f"extra_rule_{idx + 1}", re.compile(pat_str, re.IGNORECASE)))

    files = list_repo_files()
    hits: List[str] = []

    for f in files:
        rel = f.relative_to(ROOT).as_posix()
        for pat in FORBIDDEN_FILES_PATTERNS:
            if f.match(pat):
                hits.append(f"[forbidden_file] {rel} matches {pat}")

    for f in files:
        rel = f.relative_to(ROOT).as_posix()
        try:
            content = f.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        hits.extend(scan_text(rel, content, rules))

    has_head = subprocess.run(
        ["git", "rev-parse", "--verify", "HEAD"], cwd=ROOT, capture_output=True
    ).returncode == 0
    if has_head:
        log_out = subprocess.run(
            ["git", "log", "-p", "--", ".", ":(exclude)scripts/audit_secrets.py"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            errors="replace",
            check=True,
        ).stdout
        added_lines = [
            ln[1:]
            for ln in log_out.splitlines()
            if ln.startswith("+") and not ln.startswith("+++")
        ]
        hits.extend(scan_text("<git-history>", "\n".join(added_lines), rules))

    print(f"Scanned {len(files)} repository files (+ git history check).")
    if hits:
        print(f"❌ SENSITIVE DATA AUDIT FAILED ({len(hits)} hit(s)):", file=sys.stderr)
        for h in hits:
            print("  -", h, file=sys.stderr)
        return 1

    print("✅ SENSITIVE DATA AUDIT PASSED: 0 hits across all files and git history.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
