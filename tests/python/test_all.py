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
import socket
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
sys.path.insert(0, str(ROOT / "server"))

import analyze_obd  # noqa: E402
import import_obdb  # noqa: E402
import obd_common  # noqa: E402
import server  # noqa: E402
import trend_obd  # noqa: E402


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

        # 29-bit CAN ID（含非 18 前缀）
        p29 = obd_common.parse_isotp_payload("18DAF110 04 41 0C 0F A0\n")
        dec = obd_common.decode_mode01_pid(0x0C, p29)
        self.assertIsNotNone(dec)
        self.assertEqual(dec["value"], 1000.0)

        p29_alt = obd_common.parse_isotp_payload("14DAF110 04 41 0C 0F A0\n", expected_header="14DAF110")
        self.assertEqual(obd_common.decode_mode01_pid(0x0C, p29_alt)["value"], 1000.0)

        # 残缺多帧（声明 14 字节但丢失续帧）必须安全丢弃，不能返回截断负载
        self.assertEqual(obd_common.parse_isotp_payload("7E8 10 0E 62 F1 87 30 34 45\r\n", expected_header="7E8"), b"")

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

        # 非 GET/POST 及生僻方法 (TRACE/PROPFIND) 同样静默返回空体 404（不暴露 501 默认 HTML 指纹）
        code4, body4 = self._req("PUT", "/upload", headers={"X-OBD-Token": self.token}, data=b"x")
        self.assertEqual((code4, body4), (404, ""))
        code5, body5 = self._req("DELETE", "/health", headers={"X-OBD-Token": self.token})
        self.assertEqual((code5, body5), (404, ""))
        code6, body6 = self._req("TRACE", "/health", headers={"X-OBD-Token": self.token})
        self.assertEqual((code6, body6), (404, ""))
        code7, body7 = self._req("PROPFIND", "/health")
        self.assertEqual((code7, body7), (404, ""))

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

        # 验证内置只读看板 /ui 壳页与严格鉴权的 /api/ui/* 数据接口
        code_ui, body_ui = self._req("GET", "/ui")
        self.assertEqual(code_ui, 200)
        self.assertIn("OBD", body_ui)
        self.assertEqual(self._req("GET", "/api/ui/files")[0], 404)
        self.assertEqual(self._req("GET", f"/api/ui/trip/{saved_name}")[0], 404)
        self.assertEqual(self._req("GET", "/api/ui/trip/..%2F..%2Fetc%2Fpasswd", headers=auth)[0], 404)
        self.assertEqual(self._req("GET", "/api/ui/probe/..%2Fsecret.json", headers=auth)[0], 404)

        code_f, body_f = self._req("GET", "/api/ui/files", headers=auth)
        self.assertEqual(code_f, 200)
        flist = json.loads(body_f)
        self.assertIn(saved_name, flist["trips"])
        self.assertIn("probe_test_01.json", flist["probes"])

        code_t, body_t = self._req("GET", f"/api/ui/trip/{saved_name}", headers=auth)
        self.assertEqual(code_t, 200)
        self.assertIn("2400,0.42", body_t)

        code_p, body_p = self._req("GET", "/api/ui/probe/probe_test_01.json", headers=auth)
        self.assertEqual(code_p, 200)
        self.assertTrue(json.loads(body_p)["ok"])


class TestServerWebhookDispatch(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp.name)
        self.token = "unit-test-webhook-auth-token"
        self.webhook_secret = "unit-test-webhook-secret"
        self.received = []
        self.event_lock = threading.Lock()
        self.received_event = threading.Event()

        parent = self

        class MockWebhookHandler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                return

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length)
                with parent.event_lock:
                    parent.received.append(
                        {
                            "secret": self.headers.get("X-OBD-Webhook-Secret", ""),
                            "payload": json.loads(raw.decode("utf-8")),
                        }
                    )
                    parent.received_event.set()
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"OK")

        self.wh_srv = HTTPServer(("127.0.0.1", 0), MockWebhookHandler)
        self.wh_port = self.wh_srv.server_address[1]
        self.wh_thread = threading.Thread(target=self.wh_srv.serve_forever, daemon=True)
        self.wh_thread.start()

        self.srv = server.create_server(
            "127.0.0.1",
            0,
            self.token,
            self.data_dir,
            quiet=True,
            webhook_url=f"http://127.0.0.1:{self.wh_port}/hook",
            webhook_secret=self.webhook_secret,
            webhook_timeout=2.0,
        )
        self.port = self.srv.server_address[1]
        self.thread = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.srv.shutdown()
        self.srv.server_close()
        self.wh_srv.shutdown()
        self.wh_srv.server_close()
        self.tmp.cleanup()

    def _post(self, port: int, path: str, headers, data: bytes):
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}{path}", data=data, method="POST", headers=headers
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def test_trip_and_probe_webhooks_and_empty_noise_filter(self) -> None:
        auth = {"X-OBD-Token": self.token, "X-Device": "WebhookTestPhone"}

        # 1) 拒绝非 HTTP/HTTPS 协议 URL
        self.assertEqual(server.normalize_webhook_url("file:///etc/passwd"), "")

        # 2) 空包/仅表头 CSV 与行驶中备份 (X-Trip-State: active) 不应触发 Webhook 刷屏
        code, _ = self._post(
            self.port,
            "/upload",
            {**auth, "X-Trip-Id": "trip_empty"},
            b"t_sec,rpm,boost_bar\n",
        )
        self.assertEqual(code, 200)
        self.assertFalse(self.received_event.wait(0.2))

        trip_csv = (
            "t_sec,rpm,boost_bar,timing_deg,iat_c,coolant_c,oil_c,throttle_pct,ltft_b1\n"
            "0.0,2200,0.45,10.0,45.0,91.0,98.0,85.0,-2.34\n"
            "1.0,3600,0.92,12.5,52.0,92.0,101.0,92.0,-2.34\n"
            "2.0,4800,1.05,8.0,61.5,93.0,104.0,95.0,-2.34\n"
        ).encode("utf-8")
        code, _ = self._post(
            self.port,
            "/upload",
            {**auth, "X-Trip-Id": "trip_wh_01", "X-Trip-State": "active"},
            trip_csv,
        )
        self.assertEqual(code, 200)
        self.assertFalse(self.received_event.wait(0.2))

        # 3) 熄火封存终版 (X-Trip-State: final 或省略) 应异步触发一次 trip_uploaded 摘要与 Secret 头
        code, _ = self._post(
            self.port,
            "/upload",
            {**auth, "X-Trip-Id": "trip_wh_01", "X-Trip-State": "final"},
            trip_csv,
        )
        self.assertEqual(code, 200)
        self.assertTrue(self.received_event.wait(3.0))

        with self.event_lock:
            item = self.received[-1]
            self.received_event.clear()
        self.assertEqual(item["secret"], self.webhook_secret)
        p = item["payload"]
        self.assertEqual(p["event"], "trip_uploaded")
        self.assertEqual(p["trip_id"], "trip_wh_01")
        self.assertEqual(p["device"], "WebhookTestPhone")
        self.assertEqual(p["rows"], 3)
        self.assertEqual(p["duration_s"], 2.0)
        self.assertAlmostEqual(p["peak_boost_bar"], 1.05, places=2)
        self.assertAlmostEqual(p["max_iat_c"], 61.5, places=1)
        self.assertAlmostEqual(p["max_coolant_c"], 93.0, places=1)
        self.assertAlmostEqual(p["max_oil_c"], 104.0, places=1)
        self.assertAlmostEqual(p["median_ltft_pct"], -2.34, places=2)
        self.assertEqual(p["ign_drops_count"], 1)
        self.assertFalse(p["ok"])
        self.assertGreaterEqual(len(p["alerts"]), 2)

        # 4) 摸底 JSON（低电压 11.5V + OBD P0301 故障码）应异步触发 probe_uploaded
        probe_obj = {
            "voltage": "11.5V",
            "engine_7E0": {"part_no": "04E907309AA", "sw_ver": "0003", "uds_active_dtc_raw": "NO DATA"},
            "tcu_7E1": {"part_no": "0D9300012A"},
            "obd_03_raw": "7E8 04 43 01 03 01",
        }
        code, _ = self._post(
            self.port,
            "/probe",
            {**auth, "X-Probe-Id": "probe_wh_01"},
            json.dumps(probe_obj).encode("utf-8"),
        )
        self.assertEqual(code, 200)
        self.assertTrue(self.received_event.wait(3.0))

        with self.event_lock:
            p2 = self.received[-1]["payload"]
            sec2 = self.received[-1]["secret"]
        self.assertEqual(sec2, self.webhook_secret)
        self.assertEqual(p2["event"], "probe_uploaded")
        self.assertEqual(p2["probe_id"], "probe_wh_01")
        self.assertAlmostEqual(p2["voltage_v"], 11.5, places=2)
        self.assertEqual(p2["dtc_count"], 1)
        self.assertIn("P0301", p2["dtcs"])
        self.assertIn("engine_7E0", p2["ecus"])
        self.assertFalse(p2["ok"])
        self.assertGreaterEqual(len(p2["alerts"]), 2)

    def test_unreachable_webhook_never_breaks_upload_200(self) -> None:
        # 找一个确定未监听的本机空闲端口模拟下游 Webhook 离线
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.bind(("127.0.0.1", 0))
            dead_port = s.getsockname()[1]

        with tempfile.TemporaryDirectory() as tmp2:
            srv2 = server.create_server(
                "127.0.0.1",
                0,
                self.token,
                Path(tmp2),
                quiet=True,
                webhook_url=f"http://127.0.0.1:{dead_port}/unreachable",
                webhook_timeout=1.0,
            )
            t2 = threading.Thread(target=srv2.serve_forever, daemon=True)
            t2.start()
            try:
                csv_ok = b"t_sec,rpm,boost_bar\n0.0,800,-0.60\n1.0,2500,0.30\n"
                code, resp = self._post(
                    srv2.server_address[1],
                    "/upload",
                    {"X-OBD-Token": self.token, "X-Trip-Id": "trip_offline_wh"},
                    csv_ok,
                )
                self.assertEqual(code, 200)
                self.assertTrue(resp["ok"])
            finally:
                srv2.shutdown()
                srv2.server_close()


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


class TestV11ReadinessObdbAndTrends(unittest.TestCase):
    def test_readiness_0101_and_freeze_frame_02(self) -> None:
        # 41 01 82 07 65 01 -> MIL ON, 2 DTCs, Spark, Catalyst incomplete
        rd = obd_common.decode_readiness_0101(bytes.fromhex("410182076501"))
        self.assertIsNotNone(rd)
        self.assertTrue(rd["mil_on"])
        self.assertEqual(rd["dtc_count"], 2)
        self.assertIn("Catalyst", rd["incomplete_monitors"])
        self.assertFalse(rd["all_ready"])

        # All ready: MIL OFF, 0 DTC, incomplete masks 0
        rd_ok = obd_common.decode_readiness_0101(bytes.fromhex("410100076500"))
        self.assertTrue(rd_ok["all_ready"])

        # Mode 02 Freeze Frame DTC (P0301) & RPM (2000 rpm)
        ff_dtc = obd_common.decode_mode02_pid(0x02, bytes.fromhex("4202000301"))
        self.assertEqual(ff_dtc["value"], "P0301")
        ff_rpm = obd_common.decode_mode02_pid(0x0C, bytes.fromhex("420C001F40"))
        self.assertEqual(ff_rpm["value"], 2000.0)

    def test_obdb_signalset_importer(self) -> None:
        sample_obdb = {
            "commands": [
                {
                    "hdr": "7E1",
                    "cmd": {"22": "1940"},
                    "signals": [
                        {"id": "TCU_OIL_TEMP", "name": "Transmission Temp", "fmt": {"len": 16, "bix": 8, "mul": 1, "div": 10, "add": -40, "unit": "C"}},
                        {"id": "UNALIGNED_FLAG", "name": "Bit Flag", "fmt": {"len": 1, "bix": 3}},
                        {"id": "LE_SIGNAL", "name": "Little Endian Ignored", "fmt": {"len": 16, "bix": 0, "endian": "le"}},
                        {"id": "OOB_OFFSET", "name": "Too Far Offset", "fmt": {"len": 8, "bix": 600}},
                    ],
                },
                {
                    "hdr": "7E4",
                    "rax": "7EC",
                    "cmd": {"22": "2002"},
                    "signals": [
                        {"id": "HV_BATT_SOC", "name": "Battery SoC", "fmt": {"len": 8, "bix": 0, "mul": 100, "div": 255, "unit": "%"}},
                    ],
                },
                {
                    "hdr": "7E0",
                    "cmd": {"01": "0C"},  # 非 22 指令应忽略
                    "signals": [{"id": "RPM", "fmt": {"len": 16}}],
                },
            ]
        }
        chs = import_obdb.convert_obdb_signalset(sample_obdb)
        self.assertEqual(len(chs), 2)
        self.assertEqual(chs[0]["id"], "tcu_oil_temp")
        self.assertEqual(chs[0]["tx"], "7E1")
        self.assertEqual(chs[0]["rx"], "7E9")
        self.assertEqual(chs[0]["byte_offset"], 1)
        self.assertEqual(chs[0]["byte_len"], 2)
        self.assertAlmostEqual(chs[0]["scale"], 0.1)
        self.assertEqual(chs[1]["tx"], "7E4")
        self.assertEqual(chs[1]["rx"], "7EC")

    def test_multi_trip_trend_report_and_chart(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            trips_dir = Path(tmp) / "trips"
            probes_dir = Path(tmp) / "probes"
            trips_dir.mkdir()
            probes_dir.mkdir()

            for idx, (volt, ltft, boost_pk) in enumerate([(12.5, -1.2, 0.85), (12.2, -1.5, 0.92), (11.8, -1.8, 0.96)], 1):
                csv_p = trips_dir / f"trip_2026120{idx}_083000.csv"
                with csv_p.open("w", newline="", encoding="utf-8") as f:
                    w = csv.DictWriter(f, fieldnames=["t_sec", "rpm", "boost_bar", "timing_deg", "iat_c", "coolant_c", "oil_c", "throttle_pct", "ltft_b1"])
                    w.writeheader()
                    for k in range(15):
                        w.writerow({
                            "t_sec": k * 0.5,
                            "rpm": 1200 + k * 280,
                            "boost_bar": round(boost_pk * (k / 14.0), 3),
                            "timing_deg": 8.0 + k * 0.4,
                            "iat_c": 26.0 + k * 0.6,
                            "coolant_c": 90.0,
                            "oil_c": 95.0,
                            "throttle_pct": 85.0 if k >= 3 else 15.0,
                            "ltft_b1": ltft,
                        })
                (probes_dir / f"probe_2026120{idx}_083000.json").write_text(
                    json.dumps({
                        "voltage": f"{volt}V",
                        "obd_03_raw": "7E8 04 43 01 03 01" if idx == 3 else "NO DATA",
                        "engine_7E0": {"uds_active_dtc_raw": "NO DATA"},
                    }),
                    encoding="utf-8",
                )

            md_zh, data, _ = trend_obd.analyze_trend_dir(trips_dir, probes_dir=probes_dir, lang="zh", plot=False)
            self.assertEqual(len(data["trips"]), 3)
            self.assertEqual(data["probes"][-1]["dtc_count"], 1)
            self.assertIn("P0301", md_zh)
            self.assertIn("多趟行车 OBD 长期健康趋势报告", md_zh)
            self.assertIn("电瓶电压趋势", md_zh)

            md_en, _, _ = trend_obd.analyze_trend_dir(trips_dir, probes_dir=probes_dir, lang="en", plot=False)
            self.assertIn("Multi-Trip OBD Vehicle Health Trend", md_en)

            if importlib.util.find_spec("matplotlib") is not None:
                png_out = Path(tmp) / "trend.png"
                _, _, chart = trend_obd.analyze_trend_dir(trips_dir, probes_dir=probes_dir, lang="zh", plot=True, out_png=png_out)
                self.assertIsNotNone(chart)
                self.assertTrue(chart.is_file())
                self.assertGreater(chart.stat().st_size, 20_000)


if __name__ == "__main__":
    unittest.main()
