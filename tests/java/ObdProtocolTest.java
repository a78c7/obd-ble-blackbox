package io.github.a78c7.obdblackbox;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 零外部依赖纯 Java 协议与安全围栏单元测试套件。
 * 覆盖：
 *  1) ReadOnlyGuard 只读安全白名单与高危写入/刷写/清码命令硬拦截
 *  2) ObdProtocol ISO-TP 单帧/多帧、11-bit/29-bit CAN ID、7F xx 78 Pending 跳过
 *  3) 经典 OBD-II 与国六 B / 欧六扩展 PID (0x34/0x3C/0x62+0x63/0x68/0x6D/0x70/0x77/0x78/0x87)
 *  4) 扩展 PID 命令构建防截断、位图自适应通道规划与加速提频触发判断
 *  5) UDS 0x22 动态通道、DTC 解码与 ConfigValidator 安全校验
 */
public final class ObdProtocolTest {

    private static int passed = 0;

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERT FAILED: " + msg);
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("ASSERT EQUALS FAILED (" + msg + "): expected=" + expected + ", actual=" + actual);
        }
        passed++;
    }

    private static void assertNear(double expected, Double actual, double tol, String msg) {
        if (actual == null || Math.abs(expected - actual) > tol) {
            throw new AssertionError("ASSERT NEAR FAILED (" + msg + "): expected=" + expected + ", actual=" + actual);
        }
        passed++;
    }

    private static void testReadOnlyGuard() {
        String[] allowed = new String[]{
                "ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATCAF1", "ATAT2", "ATSP6", "ATSP0",
                "ATSH 7E0", "ATCRA 7E8", "ATSTFF", "ATRV", "ATI", "STI",
                "01 0C", "010C1", "0170", "0187", "03", "06 A2", "07", "09 02", "0A",
                "19 02 FF", "22 F1 87", "22F40C", "3E 00", "10 01"
        };
        for (String cmd : allowed) {
            assertTrue(ReadOnlyGuard.isReadOnly(cmd), "应放行只读命令: " + cmd);
        }

        String[] blocked = new String[]{
                "", "   ", "04", "10 02", "10 03", "11 01", "14 FF FF FF",
                "23 14 00", "27 01", "2E F1 90 00", "2F 01 02 03", "31 01 FF 00",
                "34 00 44", "35 00 44", "36 01 AA", "37", "3D 14 00",
                "ATPROG", "010C0", "03001", "INVALID_HEX",
                // 安全回归：CR/LF 多指令注入、STPX 任意 CAN 发帧、ATSD 写 EEPROM
                "01 0C\r04", "ATI\r14 FF FF FF", "ATZ\n34 00 44", "221\r04",
                "STPX h:7E0, d:14FFFFFF", "STPX h:7E0, d:2EF19000", "ATSD FF", "ATPP 0C SV 00"
        };
        for (String cmd : blocked) {
            boolean threw = false;
            try {
                ReadOnlyGuard.assertReadOnly(cmd);
            } catch (ReadOnlyGuard.ReadOnlyViolationException expected) {
                threw = true;
            }
            assertTrue(threw, "必须硬拦截非只读/危险命令: " + cmd);
        }
    }

    private static void testIsoTpAndPendingSkip() {
        // 1) 标准 11-bit 单帧（转速 0x0AF0 = 700.0 rpm）
        int[] p1 = ObdProtocol.parseIsoTp("7E8 04 41 0C 0A F0 00 00 00\r\n>", "7E8");
        assertEquals(4, p1.length, "单帧负载长度");
        assertNear(700.0, ObdProtocol.decodeStdPid(0x0C, p1), 0.01, "RPM 700");

        // 2) 无空格高速模式 (ATS0) 单帧（IAT 0x3C = 20°C）
        int[] p2 = ObdProtocol.parseIsoTp("7E803410F3C\r\n", "7E8");
        assertNear(20.0, ObdProtocol.decodeStdPid(0x0F, p2), 0.01, "IAT 20C");

        // 3) 跳过前置 UDS NRC 0x78 (Response Pending) 等待帧后再重组多帧 UDS 22 F1 87
        String pendingAndMulti = ""
                + "SEARCHING...\r\n"
                + "7E8 03 7F 22 78 00 00 00 00\r\n"
                + "7E8 03 7F 22 78 00 00 00 00\r\n"
                + "7E8 10 0E 62 F1 87 30 34 45\r\n"
                + "7E8 21 39 30 37 33 30 39 41\r\n"
                + "7E8 22 41 00 00 00 00 00 00\r\n";
        int[] p3 = ObdProtocol.parseIsoTp(pendingAndMulti, "7E8");
        assertEquals(14, p3.length, "跳过 Pending 后多帧总长应为 14");
        assertEquals("04E907309AA", ObdProtocol.bytesToAsciiOrHex(p3, 3), "UDS F187 ASCII 解码");

        // 4) 跳过裸帧 7F xx 78 后再取单帧
        String barePending = "7E8 7F 22 78\n7E8 04 62 F4 5C 82\n";
        int[] p4 = ObdProtocol.parseIsoTp(barePending, "7E8");
        ObdProtocol.UdsChannel chOil = new ObdProtocol.UdsChannel("oil_c", "F45C", 1.0, -40.0, false);
        assertNear(90.0, ObdProtocol.decodeUdsDid(chOil, p4), 0.01, "跳过裸 Pending 后机油温 90C");

        // 5) 29-bit 扩展 CAN ID (18DAF110 与非 18 前缀如 14DAF110) 兼容测试
        int[] p29 = ObdProtocol.parseIsoTp("18DAF110 04 41 0C 0F A0\r\n", "");
        assertNear(1000.0, ObdProtocol.decodeStdPid(0x0C, p29), 0.01, "29-bit CAN RPM 1000");
        int[] p29Alt = ObdProtocol.parseIsoTp("14DAF110 04 41 0C 0F A0\r\n", "14DAF110");
        assertNear(1000.0, ObdProtocol.decodeStdPid(0x0C, p29Alt), 0.01, "非 18 前缀 29-bit CAN 兼容");

        // 6) 多 ECU 混合 NO DATA 噪声行不应误丢有效 7E8 帧
        int[] mixedNoise = ObdProtocol.parseIsoTp("NO DATA\r\n7E8 04 41 0C 0A F0\r\n", "7E8");
        assertNear(700.0, ObdProtocol.decodeStdPid(0x0C, mixedNoise), 0.01, "混合噪声行仍保留有效帧");

        // 7) 丢失尾帧的残缺 ISO-TP 多帧（声明 14 字节但仅收到 6 字节）必须安全丢弃防误解码
        int[] truncated = ObdProtocol.parseIsoTp("7E8 10 0E 62 F1 87 30 34 45\r\n", "7E8");
        assertEquals(0, truncated.length, "残缺丢尾帧多帧必须被拒绝");
    }

    private static void testChina6ExtendedPids() {
        // 多帧扩展 PID (>= 0x60) 绝不能附加帧数后缀 '1'，防止被 ELM327 截断
        assertEquals("010C1", ObdProtocol.buildMode01Command(0x0C), "单帧标准 PID 应带加速后缀 1");
        assertEquals("01341", ObdProtocol.buildMode01Command(0x34), "PID 0x34 单帧应带后缀 1");
        assertEquals("016D", ObdProtocol.buildMode01Command(0x6D), "PID 0x6D 不得附加 1 防截断");
        assertEquals("0170", ObdProtocol.buildMode01Command(0x70), "PID 0x70 不得附加 1 防截断");
        assertEquals("0177", ObdProtocol.buildMode01Command(0x77), "PID 0x77 不得附加 1 防截断");
        assertEquals("0187", ObdProtocol.buildMode01Command(0x87), "PID 0x87 不得附加 1 防截断");

        // PID 0x34 电流型宽域氧传感器 Lambda (0x8000 -> 1.0000)
        int[] p34 = ObdProtocol.parseIsoTp("7E8 06 41 34 80 00 80 00", "7E8");
        assertNear(1.0, ObdProtocol.decodeStdPid(0x34, p34), 0.0005, "PID 0x34 Lambda");

        // PID 0x3C 三元催化温度 B1S1 (0x1D4C = 7500 -> 710.0°C)
        int[] p3c = ObdProtocol.parseIsoTp("7E8 04 41 3C 1D 4C", "7E8");
        assertNear(710.0, ObdProtocol.decodeStdPid(0x3C, p3c), 0.05, "PID 0x3C Cat Temp");

        // PID 0x62 + 0x63 扭矩百分比 (175-125=50%) & 参考扭矩 (450 Nm)
        int[] p62 = ObdProtocol.parseIsoTp("7E8 03 41 62 AF", "7E8");
        int[] p63 = ObdProtocol.parseIsoTp("7E8 04 41 63 01 C2", "7E8");
        assertNear(50.0, ObdProtocol.decodeStdPid(0x62, p62), 0.01, "PID 0x62 Torque %");
        assertNear(450.0, ObdProtocol.decodeStdPid(0x63, p63), 0.01, "PID 0x63 Ref Torque");

        // PID 0x68 扩展进气温 (mask=0x01, B1S1=0x46=70 -> 30°C)
        int[] p68 = ObdProtocol.parseIsoTp("7E8 05 41 68 01 46 00", "7E8");
        assertNear(30.0, ObdProtocol.decodeStdPid(0x68, p68), 0.01, "PID 0x68 Extended IAT");

        // PID 0x6D 多帧高压油轨压力控制 (mask=0x07, target=20000kPa=0x07D0, actual=19800kPa=0x07BC, temp=0x4B=35°C)
        String raw6d = "7E8 10 08 41 6D 07 07 D0 07\n7E8 21 BC 4B 00 00 00 00 00\n";
        int[] p6d = ObdProtocol.parseIsoTp(raw6d, "7E8");
        ObdProtocol.Pid6dRail r6d = ObdProtocol.decodePid6d(p6d);
        assertTrue(r6d != null, "PID 0x6D 多帧应解析成功");
        assertNear(20000.0, r6d.targetKpa, 0.1, "PID 0x6D 目标轨压");
        assertNear(19800.0, r6d.actualKpa, 0.1, "PID 0x6D 实际轨压");
        assertNear(35.0, r6d.fuelTempC, 0.1, "PID 0x6D 燃油温度");
        assertNear(19800.0, ObdProtocol.decodeStdPid(0x6D, p6d), 0.1, "PID 0x6D 单值优先返回实际轨压");

        // PID 0x70 多帧涡轮增压控制 (mask=0x03, target=200kPa=0x1900, actual=195kPa=0x1860)
        String raw70 = "7E8 10 0B 41 70 03 19 00 18\n7E8 21 60 00 00 00 00 00 00\n";
        int[] p70 = ObdProtocol.parseIsoTp(raw70, "7E8");
        ObdProtocol.Pid70Boost b70 = ObdProtocol.decodePid70(p70);
        assertTrue(b70 != null, "PID 0x70 多帧应解析成功");
        assertNear(200.0, b70.targetKpa, 0.05, "PID 0x70 目标增压");
        assertNear(195.0, b70.actualKpa, 0.05, "PID 0x70 实际增压");

        // PID 0x77 中冷后温度 CACT (mask=0x01, B1S1=0x4B=75 -> 35°C)
        int[] p77 = ObdProtocol.parseIsoTp("7E8 05 41 77 01 4B 00", "7E8");
        assertNear(35.0, ObdProtocol.decodeStdPid(0x77, p77), 0.01, "PID 0x77 CACT");

        // PID 0x78 排气温度传感器 EGT B1S1 (mask=0x01, 0x1F40=8000 -> 760.0°C)
        String raw78 = "7E8 10 09 41 78 01 1F 40 00\n7E8 21 00 00 00 00 00 00 00\n";
        int[] p78 = ObdProtocol.parseIsoTp(raw78, "7E8");
        assertNear(760.0, ObdProtocol.decodeStdPid(0x78, p78), 0.1, "PID 0x78 EGT");

        // PID 0x87 扩展高精度 MAP (mask=0x01, 0x1860=6240 -> 195.0 kPa)
        int[] p87 = ObdProtocol.parseIsoTp("7E8 06 41 87 01 18 60 00", "7E8");
        assertNear(195.0, ObdProtocol.decodeStdPid(0x87, p87), 0.05, "PID 0x87 高精度 MAP");
    }

    private static void testPollingPlanAndBurst() {
        // 验证位图解码
        int[] bm = ObdProtocol.parseIsoTp("7E8 06 41 00 BE 3E B8 13", "7E8");
        Set<Integer> sup00 = ObdProtocol.decodeSupportedPids(0x00, bm);
        assertTrue(sup00.contains(0x0C) && sup00.contains(0x0B) && sup00.contains(0x0E), "01 00 位图应含 0C/0B/0E");

        // 1) 国六 B 现代涡轮 ECU：应优先选 0x87/0x70/0x77/0x34/0x6D，不重复轮询 0x0B/0x0F/0x24/0x23
        Set<Integer> modern = new HashSet<>(Arrays.asList(
                0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x11,
                0x23, 0x24, 0x33, 0x34, 0x3C, 0x49, 0x5C, 0x62, 0x63, 0x68, 0x6D, 0x70, 0x77, 0x87
        ));
        ObdProtocol.PollingPlan planM = ObdProtocol.selectPollingPlan(modern);
        assertTrue(planM.fastPids.contains(0x87) && planM.fastPids.contains(0x70), "现代 ECU 应选高精度增压");
        assertTrue(!planM.fastPids.contains(0x0B), "已有 0x87 时不应重复轮询 0x0B");
        assertTrue(planM.fastPids.contains(0x77) && !planM.fastPids.contains(0x0F), "已有 CACT 0x77 时不重复轮询 0x0F");
        assertTrue(planM.burstPids.size() < planM.fastPids.size(), "Burst 加速提频子集应比常规高频更精简");

        // 2) 经典 OBD-II 车型：应自动平滑回退到 0x0B/0x0F/0x24/0x23
        Set<Integer> classic = new HashSet<>(Arrays.asList(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x11, 0x23, 0x24, 0x33));
        ObdProtocol.PollingPlan planC = ObdProtocol.selectPollingPlan(classic);
        assertTrue(planC.fastPids.contains(0x0B) && planC.fastPids.contains(0x0F)
                && planC.fastPids.contains(0x24) && planC.fastPids.contains(0x23), "经典 ECU 应完整回退标准 PID");

        // 3) 加速提频触发判断
        assertTrue(!ObdProtocol.isBurstTrigger(20.0, 15.0, -0.35, 30.0), "巡航低负荷不应触发提频");
        assertTrue(ObdProtocol.isBurstTrigger(75.0, 20.0, 0.10, 40.0), "大节气门应触发提频");
        assertTrue(ObdProtocol.isBurstTrigger(30.0, 30.0, 0.45, 50.0), "正增压 >=0.30 bar 应触发提频");
    }

    private static void testDtcUdsAndConfigValidator() {
        List<String> dtcs = ObdProtocol.parseObdDtcs(0x43, new int[]{0x43, 0x02, 0x03, 0x01, 0x41, 0x20, 0x00, 0x00});
        assertEquals(Arrays.asList("P0301", "C0120"), dtcs, "OBD DTC 解析");

        // 有符号 2 字节 UDS 通道 (-15 -> -1.5 deg) & 非法 DID 注入拦截
        ObdProtocol.UdsChannel chSigned = new ObdProtocol.UdsChannel("kr_cyl1", "200A", 0.1, 0.0, true);
        assertNear(-1.5, ObdProtocol.decodeUdsDid(chSigned, new int[]{0x62, 0x20, 0x0A, 0xFF, 0xF1}), 0.01, "有符号 UDS 解码");
        boolean badDidRejected = false;
        try {
            new ObdProtocol.UdsChannel("bad", "1\r04", 1.0, 0.0, false);
        } catch (IllegalArgumentException expected) {
            badDidRejected = true;
        }
        assertTrue(badDidRejected, "UdsChannel 构造器必须拦截含控制字符的非法 DID");

        // 多 ECU UDS (tx/rx + byteOffset + byteLen) 兼容 OBDb 信号集
        ObdProtocol.UdsChannel chTcu = new ObdProtocol.UdsChannel("tcu_temp", "1234", 0.5, -40.0, false, "7E1", "7E9", 1, 2);
        assertEquals("7E1", chTcu.txHeader, "UDS tx header");
        assertEquals("7E9", chTcu.rxHeader, "UDS rx header");
        // payload: 62 12 34 [skip 0xAA] [0x00 0xF0 = 240 -> 240*0.5 - 40 = 80.0]
        assertNear(80.0, ObdProtocol.decodeUdsDid(chTcu, new int[]{0x62, 0x12, 0x34, 0xAA, 0x00, 0xF0}), 0.01, "UDS 字节偏移解码");

        // Multi-PID Mode 01 批量拆分与合包解析
        ObdProtocol.BatchPlan bp = ObdProtocol.partitionBatchablePids(
                Arrays.asList(0x0C, 0x87, 0x70, 0x0E, 0x77, 0x11, 0x34, 0x6D, 0x04));
        assertEquals(1, bp.batches.size(), "5 个固定长 PID 应打进 1 个批量请求");
        assertEquals(4, bp.singles.size(), "4 个可变长扩展 PID 应单独查询防截断");
        String multiCmd = ObdProtocol.buildMultiMode01Command(Arrays.asList(0x0C, 0x0E, 0x11, 0x34));
        assertEquals("010C0E1134", multiCmd, "多 PID 批查命令不含 1 截断后缀");
        assertTrue(ReadOnlyGuard.isReadOnly(multiCmd), "多 PID 批查命令应通过只读围栏");

        // 模拟多帧 ISO-TP 返回 0x0C(700rpm) + 0x0E(8.0deg) + 0x11(25.1%) + 0x34(1.000 Lambda)
        String rawMulti = ""
                + "7E8 10 0D 41 0C 0A F0 0E 90\r\n"
                + "7E8 21 11 40 34 80 00 80 00\r\n";
        Map<Integer, Double> multiMap = ObdProtocol.parseMultiMode01(ObdProtocol.parseIsoTp(rawMulti, "7E8"));
        assertEquals(4, multiMap.size(), "应完整解出 4 个合包 PID");
        assertNear(700.0, multiMap.get(0x0C), 0.01, "合包 RPM");
        assertNear(8.0, multiMap.get(0x0E), 0.01, "合包点火角");
        assertNear(25.1, multiMap.get(0x11), 0.1, "合包节气门");
        assertNear(1.0, multiMap.get(0x34), 0.001, "合包宽域 Lambda");

        // ConfigValidator 校验
        assertEquals("AA:BB:CC:DD:EE:FF", ConfigValidator.normalizeMac("aa-bb-cc-dd-ee-ff "), "MAC 标准化");
        assertEquals("", ConfigValidator.normalizeMac("INVALID"), "非法 MAC 拒绝");
        assertEquals("https://example.com/obd", ConfigValidator.normalizeHttpsUrl("https://example.com/obd///"), "HTTPS URL 标准化");
        assertTrue(!ConfigValidator.isValidHttpsUrl("http://example.com/obd"), "严禁明文 HTTP 地址");
        assertTrue(ConfigValidator.isSafeExportFileName("trip_20261211_120000.csv"), "合法 CSV 导出文件名");
        assertTrue(!ConfigValidator.isSafeExportFileName("../secret.csv"), "拦截路径穿越文件名");
        assertTrue(!ConfigValidator.isSafeExportFileName("payload.sh"), "拦截非 CSV/JSON 后缀");
        assertTrue(!ConfigValidator.isSafeExportFileName("obd-export-20261219_073500.zip"), "单文件导出白名单不放行 zip");
        assertTrue(!ConfigValidator.isSafeExportFileName("trip_20261211_120000.csv.synced"), "严禁导出内部 .synced 标记");
        assertTrue(ConfigValidator.isSafeArchiveFileName("obd-export-20261219_073500.zip"), "合法 ZIP 归档文件名");
        assertTrue(!ConfigValidator.isSafeArchiveFileName("../evil.zip"), "拦截 ZIP 路径穿越");
        assertTrue(!ConfigValidator.isSafeArchiveFileName("trips/a.zip"), "拦截 ZIP 含斜杠路径");
        assertTrue(!ConfigValidator.isSafeArchiveFileName("trip_20261211_120000.csv"), "归档白名单仅允许 zip");
    }

    private static void testAutoStartStopSealLogic() {
        long t0 = 1_000_000L;
        // 正常运转与混动/轻混滑行均保持录数
        assertTrue(ObdProtocol.isTripActive(750.0, 0.0), "发动机怠速运转属于活跃行程");
        assertTrue(ObdProtocol.isTripActive(0.0, 25.0), "混动/滑行 0 转速但车速 > 2 km/h 属于活跃行程");
        assertTrue(!ObdProtocol.isTripActive(0.0, 0.0), "静止 0 转不属于活跃运转态");
        assertTrue(!ObdProtocol.isTripActive(null, null), "ECU 无响应不属于活跃运转态");

        assertEquals(ObdProtocol.StopSealDecision.KEEP_RECORDING,
                ObdProtocol.evaluateTripStop(850.0, 0.0, t0, 0L, 0L), "正常着车保持录数");
        assertEquals(ObdProtocol.StopSealDecision.KEEP_RECORDING,
                ObdProtocol.evaluateTripStop(0.0, 18.0, t0 + 30_000L, 0L, t0), "滑行启停保持录数");

        // 自动启停等红灯：ECU 在线回 0 转，超过旧 15 秒阈值（如 20s / 120s）依然不断连
        assertEquals(ObdProtocol.StopSealDecision.WAIT_AUTO_STOP,
                ObdProtocol.evaluateTripStop(0.0, 0.0, t0 + 20_000L, 0L, t0), "自动启停 20 秒不断连");
        assertEquals(ObdProtocol.StopSealDecision.WAIT_AUTO_STOP,
                ObdProtocol.evaluateTripStop(0.0, 0.0, t0 + 120_000L, 0L, t0), "自动启停 120 秒仍保持连接");
        // 驻车通电满 180 秒后安全封存防耗电
        assertEquals(ObdProtocol.StopSealDecision.SEAL_AUTO_STOP_TIMEOUT,
                ObdProtocol.evaluateTripStop(0.0, 0.0, t0 + 180_000L, 0L, t0), "持续 0 转满 180 秒安全封存");

        // 真正熄火断电：ECU 无响应 (rpm == null) 5 秒内观察，满 15 秒快速封存断连
        assertEquals(ObdProtocol.StopSealDecision.WAIT_ECU_OFFLINE,
                ObdProtocol.evaluateTripStop(null, null, t0 + 5_000L, t0, t0), "ECU 断电 5 秒先观察");
        assertEquals(ObdProtocol.StopSealDecision.SEAL_ECU_OFFLINE,
                ObdProtocol.evaluateTripStop(null, null, t0 + 15_000L, t0, t0), "ECU 断电满 15 秒快速封存");

        // 先自动启停 60 秒再挂 P 挡真正熄火断电：断电满 15 秒立刻封存（无需等满 180 秒）
        long powerOffAt = t0 + 60_000L;
        assertEquals(ObdProtocol.StopSealDecision.WAIT_ECU_OFFLINE,
                ObdProtocol.evaluateTripStop(null, null, powerOffAt + 10_000L, powerOffAt, t0), "启停转断电 10 秒继续观察");
        assertEquals(ObdProtocol.StopSealDecision.SEAL_ECU_OFFLINE,
                ObdProtocol.evaluateTripStop(null, null, powerOffAt + 15_000L, powerOffAt, t0), "启停转断电满 15 秒立刻封存");
    }

    private static void testIdleProbePlan() {
        for (int c : new int[]{0, 1, 2, 4, 5, 6}) {
            ObdProtocol.IdleProbePlan p = ObdProtocol.selectIdleProbePlan(c);
            assertEquals("ATSP6", p.protocolCmd, "等待点火周期 " + c + " 优先探测 ATSP6");
            assertEquals(1000, p.timeoutMs, "ATSP6 试探超时 >= 1000ms");
        }
        for (int c : new int[]{3, 7}) {
            ObdProtocol.IdleProbePlan p = ObdProtocol.selectIdleProbePlan(c);
            assertEquals("ATSP0", p.protocolCmd, "等待点火周期 " + c + " 交替执行全协议 ATSP0 扫描");
            assertEquals(2500, p.timeoutMs, "ATSP0 扫描给足 2500ms 超时");
        }
    }

    public static void main(String[] args) {
        testReadOnlyGuard();
        testIsoTpAndPendingSkip();
        testChina6ExtendedPids();
        testPollingPlanAndBurst();
        testDtcUdsAndConfigValidator();
        testAutoStartStopSealLogic();
        testIdleProbePlan();
        System.out.println("[PASS] Java 协议与安全围栏单元测试全部通过（共 " + passed + " 项断言）");
    }
}
