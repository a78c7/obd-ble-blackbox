#!/usr/bin/env python3
"""
OBD BLE Blackbox Python 全链路单元测试套件（纯标准库 unittest，零第三方依赖亦可运行）：
  1) tools/obd_common.py 只读安全围栏、11/29-bit ISO-TP、NRC 0x78 跳过与国六 B 扩展 PID 解码
  2) server/server.py 私有云端 404/200 鉴权闭环、/health、/config、/upload、/probe 与防路径穿越
  3) tools/analyze_obd.py 中英双语体检报告生成、WOT/退点火识别、旧列名兼容与可选明亮浅色 PNG 绘图
"""

import csv
import importlib.util
import json
import math
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
sys.path.insert(0, str(ROOT / "server"))

import analyze_obd  # noqa: E402
import obd_common  # noqa: E402
import server  # noqa: E402


class TestObdCommonProtocol(unittest.TestCase):
    def test_readonly_guard_allows_safe_and_blocks_writes(self) -> None:
        for ok in ("ATZ", "ATSP6", "ATSH7E0", "STI", "01 0C", "010C1", "0170", "03", "09 02", "19 02 FF", "22 F1 87", "10 01"):
            obd_common.assert_readonly_command(ok)

        for bad in (
            "", "04", "10 02", "10 03", "11 01", "14 FF FF FF", "27 01", "2E F1 90 00",
            "31 01 FF 00", "34 00 44", "36 01 AA", "3D 14 00",
            # 安全回归：CR/LF 多指令注入、STPX 原始发帧、ATSD 写 EEPROM
            "01 0C\r04", "ATI\n14 FF FF FF", "221\r04",
            "STPX h:7E0, d:14FFFFFF", "ATSD FF",
        ):
            with self.assertRaises(obd_common.ReadOnlyViolationError, msg=f"应拦截危险命令: {bad!r}"):
                obd_common.assert_readonly_command(bad)

    def test_isotp_pending_skip_and_29bit(self) -> None:
        # 跳过两条 03 7F 22 78 后重组多帧 F187
        raw = (
            "SEARCHING...\r\n"
            "7E8 03 7F 22 78 00 00 00 00\r\n"
            "7E8 10 0E 62 F1 87 30 34 45\r\n"
            "7E8 21 39 30 37 33 30 39 41\r\n"
            "7E8 22 41 00 00 00 00 00 00\r\n>"
        )
        payload = obd_common.parse_isotp_payload(raw, expected_header="7E8")
        self.assertEqual(payload[:3], b"\x62\xF1\x87")
        self.assertEqual(obd_common.bytes_to_readable(payload[3:]), "04E907309AA")

        # 29-bit CAN ID
        p29 = obd_common.parse_isotp_payload("18DAF110 04 41 0C 0F A0\n")
        dec = obd_common.decode_mode01_pid(0x0C, p29)
        self.assertIsNotNone(dec)
        self.assertEqual(dec["value"], 1000.0)

    def test_china6_extended_pids_and_dtc_helpers(self) -> None:
        sup = obd_common.decode_supported_pids(0x00, bytes.fromhex("4100BE3EB813"))
        self.assertIn(0x0C, sup)
        self.assertIn(0x0E, sup)

        d34 = obd_common.decode_mode01_pid(0x34, bytes.fromhex("413480008000"))
        self.assertAlmostEqual(d34["value"], 1.0, places=3)

        d3c = obd_common.decode_mode01_pid(0x3C, bytes.fromhex("413C1D4C"))
        self.assertAlmostEqual(d3c["value"], 710.0, places=1)

        d6d = obd_common.decode_mode01_pid(0x6D, bytes.fromhex("416D0707D007BC4B"))
        self.assertEqual(d6d["target_kpa"], 20000.0)
        self.assertEqual(d6d["actual_kpa"], 19800.0)
        self.assertEqual(d6d["fuel_temp_c"], 35.0)

        d70 = obd_common.decode_mode01_pid(0x70, bytes.fromhex("41700319001860"))
        self.assertAlmostEqual(d70["target_kpa"], 200.0, places=1)
        self.assertAlmostEqual(d70["actual_kpa"], 195.0, places=1)

        d77 = obd_common.decode_mode01_pid(0x77, bytes.fromhex("4177014B"))
        self.assertEqual(d77["value"], 35.0)

        d87 = obd_common.decode_mode01_pid(0x87, bytes.fromhex("4187011860"))
        self.assertAlmostEqual(d87["value"], 195.0, places=1)
        d87_b = obd_common.decode_mode01_pid(0x87, bytes.fromhex("41870200001900"))
        self.assertAlmostEqual(d87_b["value"], 200.0, places=1)

        self.assertEqual(obd_common.parse_obd_dtcs(0x43, bytes.fromhex("43010301")), ["P0301"])
        uds_dtcs = obd_common.parse_uds_1902(bytes.fromhex("5902FF03010009"))
        self.assertEqual(len(uds_dtcs), 1)
        self.assertEqual(uds_dtcs[0]["sae_code"], "P0301")
        self.assertTrue(uds_dtcs[0]["confirmed"])
        self.assertEqual(obd_common.decode_flash_counter(bytes.fromhex("00020002"))["u16_values"], [2, 2])
        self.assertEqual(obd_common.mask_vin("TESTVIN0000000001"), "TESTVIN0000******")


class TestPrivateServerEndpoints(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name)
        self.token = "unit-test-secret-token-for-ci"
        self.srv = server.create_server("127.0.0.1", 0, self.token, self.data_dir, quiet=True)
        self.port = self.srv.server_address[1]
        self.thread = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.srv.shutdown()
        self.srv.server_close()
        self.tmp.cleanup()

    def _req(self, method: str, path: str, headers=None, data: bytes = None):
        url = f"http://127.0.0.1:{self.port}{path}"
        req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, resp.read().decode("utf-8")
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8")
            code = e.code
            e.close()
            return code, body

    def test_404_without_or_wrong_token(self) -> None:
        code, body = self._req("GET", "/health")
        self.assertEqual(code, 404)
        self.assertEqual(body, "")

        code2, _ = self._req("GET", "/config", headers={"X-OBD-Token": "wrong-token"})
        self.assertEqual(code2, 404)

        code3, _ = self._req("POST", "/upload", headers={"X-OBD-Token": "wrong-token"}, data=b"a,b\n1,2\n")
        self.assertEqual(code3, 404)

        # 非 GET/POST 方法同样静默返回 404（不暴露 501 默认 HTML 指纹）
        code4, _ = self._req("PUT", "/upload", headers={"X-OBD-Token": self.token}, data=b"x")
        self.assertEqual(code4, 404)
        code5, _ = self._req("DELETE", "/health", headers={"X-OBD-Token": self.token})
        self.assertEqual(code5, 404)

    def test_full_200_lifecycle_and_path_traversal_defense(self) -> None:
        auth = {"X-OBD-Token": self.token, "X-Device": "TestPhone"}

        code, body = self._req("GET", "/health", headers=auth)
        self.assertEqual(code, 200)
        obj = json.loads(body)
        self.assertTrue(obj["ok"])
        self.assertEqual(obj["trips_count"], 0)

        code, body = self._req("GET", "/config", headers=auth)
        self.assertEqual(code, 200)
        cfg = json.loads(body)
        self.assertIn("uds_channels", cfg)

        # 上传行程（包含恶意路径穿越尝试 ../../evil 应被安全清洗留在 trips/ 内）
        csv_part1 = b"t_sec,rpm,boost_bar\n0.0,750,-0.65\n"
        code, body = self._req(
            "POST",
            "/upload",
            headers={**auth, "X-Trip-Id": "../../trip_demo_01", "X-Upload-Mode": "replace"},
            data=csv_part1,
        )
        self.assertEqual(code, 200)
        saved_name = json.loads(body)["saved"]
        self.assertNotIn("..", saved_name)
        saved_csv = self.data_dir / "trips" / saved_name
        self.assertTrue(saved_csv.is_file())

        # 追加上传
        code, _ = self._req(
            "POST",
            "/upload",
            headers={**auth, "X-Trip-Id": "../../trip_demo_01", "X-Upload-Mode": "append"},
            data=b"0.2,2400,0.42\n",
        )
        self.assertEqual(code, 200)
        self.assertIn("2400,0.42", saved_csv.read_text(encoding="utf-8"))

        # 上传 probe JSON
        probe_payload = json.dumps({"ok": True, "ecus": {"engine_7E0": {}}}).encode("utf-8")
        code, body = self._req(
            "POST",
            "/probe",
            headers={**auth, "X-Probe-Id": "probe_test_01"},
            data=probe_payload,
        )
        self.assertEqual(code, 200)
        self.assertTrue((self.data_dir / "probes" / "probe_test_01.json").is_file())

        # 验证 /health 统计已递增
        code, body = self._req("GET", "/health", headers=auth)
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body)["trips_count"], 1)
        self.assertEqual(json.loads(body)["probes_count"], 1)


class TestAnalyzerAndLightChart(unittest.TestCase):
    def test_analyze_bilingual_and_optional_plot(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            csv_path = Path(tmp) / "synthetic_turbo_trip.csv"
            fields = [
                "t_sec", "timestamp", "rpm", "map_kpa", "baro_kpa", "boost_bar", "boost_target_bar",
                "timing_deg", "iat_c", "coolant_c", "oil_c", "egt_c", "throttle_pct", "pedal_pct",
                "load_pct", "speed_kmh", "lambda1", "rail_kpa", "tq_nm", "stft_b1", "ltft_b1", "burst_mode",
            ]
            with csv_path.open("w", newline="", encoding="utf-8-sig") as f:
                w = csv.DictWriter(f, fieldnames=fields)
                w.writeheader()
                for i in range(60):
                    t = round(i * 0.12, 3)
                    in_pull = 10 <= i < 50
                    rpm = 750 + (i - 10) * 115 if in_pull else 820
                    boost = -0.62 if not in_pull else round(0.15 + 0.85 * math.sin(min((i - 10) / 22.0, 1.0) * math.pi / 2), 3)
                    boost_tgt = boost + 0.03 if in_pull else 0.0
                    ign = 8.0 + (i - 10) * 0.18 if in_pull else 6.0
                    if i == 35:
                        ign -= 4.0  # 注入一次明显退点火测试检测逻辑
                    iat = 27.0 + (i * 0.14)
                    egt = 420.0 + (i * 6.5 if in_pull else 0.0)
                    lam = 0.86 if in_pull else 1.00
                    rail = 18500 + (i * 80 if in_pull else 0)
                    w.writerow({
                        "t_sec": t,
                        "timestamp": f"2026-12-11T12:00:{i:02d}.000",
                        "rpm": rpm,
                        "map_kpa": round(101.3 + boost * 100.0, 1),
                        "baro_kpa": 101.3,
                        "boost_bar": boost,
                        "boost_target_bar": round(boost_tgt, 3),
                        "timing_deg": round(ign, 2),
                        "iat_c": round(iat, 1),
                        "coolant_c": 90.0,
                        "oil_c": 96.0,
                        "egt_c": round(egt, 1),
                        "throttle_pct": 92.0 if in_pull else 14.0,
                        "pedal_pct": 95.0 if in_pull else 0.0,
                        "load_pct": 88.0 if in_pull else 22.0,
                        "speed_kmh": 30 + i if in_pull else 0,
                        "lambda1": lam,
                        "rail_kpa": rail,
                        "tq_nm": 410.0 if in_pull else 32.0,
                        "stft_b1": 0.8,
                        "ltft_b1": -1.56,
                        "burst_mode": 1 if in_pull else 0,
                    })

            md_zh, summary, _ = analyze_obd.analyze_file(csv_path, lang="zh", plot=False)
            self.assertIn("行车 OBD 数据自动体检报告", md_zh)
            self.assertIn("长期燃油修正", md_zh)
            self.assertEqual(summary["rows"], 60)
            self.assertEqual(summary["burst_rows"], 40)
            self.assertGreater(summary["metrics"]["boost_bar"]["max"], 0.9)
            self.assertEqual(len(summary["ign_drops"]), 1)

            md_en, _, _ = analyze_obd.analyze_file(csv_path, lang="en", plot=False)
            self.assertIn("OBD Vehicle Health Report", md_en)
            self.assertIn("Fuel Trim", md_en)

            if importlib.util.find_spec("matplotlib") is not None:
                png_out = Path(tmp) / "trip_chart.png"
                _, _, chart = analyze_obd.analyze_file(csv_path, lang="zh", plot=True, out_png=png_out)
                self.assertIsNotNone(chart)
                self.assertTrue(chart.is_file())
                self.assertGreater(chart.stat().st_size, 20_000)


if __name__ == "__main__":
    unittest.main()
