package io.github.a78c7.obdblackbox;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯只读 ELM327 / CAN ISO-TP (ATH1) 协议解析器与通道调度器（零 Android 依赖）。
 *
 * 核心能力：
 * 1) 兼容 11-bit CAN ID (如 7E8/7E9) 与 29-bit 扩展 CAN ID (如 18DAF110)；
 * 2) 自动跳过 UDS NRC 0x78 (Response Pending) 过渡等待帧，绝不误截断后续真实单帧/多帧；
 * 3) 完整支持经典 OBD-II 与国六 B / 欧六现代 ECU 扩展标准 PID
 *    (0x34 / 0x3C / 0x62+0x63 / 0x68 / 0x6D / 0x70 / 0x77 / 0x78 / 0x87 等)，多帧扩展 PID 不附加帧数截断；
 * 4) 根据 ECU 支持位图自动去重挑选最优采样清单，并支持大油门/正增压加速段智能提频（Burst Mode）。
 */
public final class ObdProtocol {

    private ObdProtocol() {
    }

    public static final class UdsChannel {
        public final String id;
        public final String did;
        public final double scale;
        public final double offset;
        public final boolean signed;
        public final String txHeader;
        public final String rxHeader;
        public final int byteOffset;
        public final int byteLen; // 0 = auto (1/2/4)

        public UdsChannel(String id, String did, double scale, double offset, boolean signed) {
            this(id, did, scale, offset, signed, "7E0", "7E8", 0, 0);
        }

        public UdsChannel(String id, String did, double scale, double offset, boolean signed,
                          String txHeader, String rxHeader, int byteOffset, int byteLen) {
            if (id == null || !id.matches("^[0-9A-Za-z_]{1,48}$")) {
                throw new IllegalArgumentException("Invalid UDS channel id");
            }
            if (did == null || !did.matches("^[0-9A-Fa-f]{4}$")) {
                throw new IllegalArgumentException("Invalid UDS DID");
            }
            String tx = (txHeader == null || txHeader.trim().isEmpty()) ? "7E0" : txHeader.trim().toUpperCase(Locale.US);
            String rx = (rxHeader == null || rxHeader.trim().isEmpty()) ? "7E8" : rxHeader.trim().toUpperCase(Locale.US);
            if (!tx.matches("^[0-9A-F]{3,8}$") || !rx.matches("^[0-9A-F]{3,8}$")) {
                throw new IllegalArgumentException("Invalid UDS CAN tx/rx header");
            }
            if (byteOffset < 0 || byteOffset > 64) {
                throw new IllegalArgumentException("Invalid UDS byteOffset");
            }
            if (byteLen != 0 && byteLen != 1 && byteLen != 2 && byteLen != 4) {
                throw new IllegalArgumentException("Invalid UDS byteLen (must be 0, 1, 2, or 4)");
            }
            this.id = id;
            this.did = did.toUpperCase(Locale.US);
            this.scale = scale;
            this.offset = offset;
            this.signed = signed;
            this.txHeader = tx;
            this.rxHeader = rx;
            this.byteOffset = byteOffset;
            this.byteLen = byteLen;
        }
    }

    public static final class BatchPlan {
        public final List<List<Integer>> batches;
        public final List<Integer> singles;

        public BatchPlan(List<List<Integer>> batches, List<Integer> singles) {
            this.batches = Collections.unmodifiableList(batches);
            this.singles = Collections.unmodifiableList(singles);
        }
    }

    public static final class Pid70Boost {
        public final Double targetKpa;
        public final Double actualKpa;

        public Pid70Boost(Double targetKpa, Double actualKpa) {
            this.targetKpa = targetKpa;
            this.actualKpa = actualKpa;
        }
    }

    public static final class Pid6dRail {
        public final Double targetKpa;
        public final Double actualKpa;
        public final Double fuelTempC;

        public Pid6dRail(Double targetKpa, Double actualKpa, Double fuelTempC) {
            this.targetKpa = targetKpa;
            this.actualKpa = actualKpa;
            this.fuelTempC = fuelTempC;
        }
    }

    public static final class PollingPlan {
        public final List<Integer> fastPids;
        public final List<Integer> burstPids;
        public final List<Integer> slowPids;

        public PollingPlan(List<Integer> fastPids, List<Integer> burstPids, List<Integer> slowPids) {
            this.fastPids = Collections.unmodifiableList(fastPids);
            this.burstPids = Collections.unmodifiableList(burstPids);
            this.slowPids = Collections.unmodifiableList(slowPids);
        }
    }

    /**
     * 生成 Mode 01 查询指令：
     * - 经典单帧 PID (< 0x60) 附加 ELM327 预期 1 帧加速后缀（如 010C1），减少等待超时；
     * - 国六 B / SAE J1979 扩展 PID (>= 0x60，如 0x6D/0x70/0x77/0x78/0x87) 往往返回多帧 ISO-TP，
     *   严禁附加 '1' 后缀，防止被 ELM327 提前截断！
     */
    public static String buildMode01Command(int pid) {
        if (pid >= 0x60) {
            return String.format(Locale.US, "01%02X", pid);
        }
        return String.format(Locale.US, "01%02X1", pid);
    }

    /** 返回固定长度标准 Mode 01 PID 的 SAE J1979 字节数；可变长扩展 PID (>= 0x60) 返回 -1（单查不合包）。 */
    public static int fixedMode01DataLen(int pid) {
        switch (pid) {
            case 0x04:
            case 0x05:
            case 0x06:
            case 0x07:
            case 0x08:
            case 0x09:
            case 0x0B:
            case 0x0D:
            case 0x0E:
            case 0x0F:
            case 0x11:
            case 0x33:
            case 0x45:
            case 0x46:
            case 0x49:
            case 0x5C:
                return 1;
            case 0x0C:
            case 0x10:
            case 0x23:
            case 0x3C:
            case 0x3D:
            case 0x42:
            case 0x43:
            case 0x44:
            case 0x59:
                return 2;
            case 0x24:
            case 0x25:
            case 0x34:
                return 4;
            default:
                return -1;
        }
    }

    /** 将待查询 PID 拆分为每组最多 6 个固定长 PID 的批量包 + 需单查的可变长扩展 PID。 */
    public static BatchPlan partitionBatchablePids(List<Integer> pids) {
        List<Integer> batchable = new ArrayList<>();
        List<Integer> singles = new ArrayList<>();
        if (pids != null) {
            for (int p : pids) {
                if (fixedMode01DataLen(p) > 0) {
                    batchable.add(p);
                } else {
                    singles.add(p);
                }
            }
        }
        List<List<Integer>> batches = new ArrayList<>();
        for (int i = 0; i < batchable.size(); i += 6) {
            int end = Math.min(i + 6, batchable.size());
            List<Integer> chunk = new ArrayList<>(batchable.subList(i, end));
            if (chunk.size() == 1) {
                singles.add(chunk.get(0));
            } else {
                batches.add(Collections.unmodifiableList(chunk));
            }
        }
        return new BatchPlan(batches, singles);
    }

    /** 构造 SAE J1979 多 PID 合并查询指令（如 010C0E1134），多帧响应不附加 '1' 后缀。 */
    public static String buildMultiMode01Command(List<Integer> pids) {
        if (pids == null || pids.isEmpty()) return "";
        if (pids.size() == 1) return buildMode01Command(pids.get(0));
        StringBuilder sb = new StringBuilder("01");
        int count = Math.min(6, pids.size());
        for (int i = 0; i < count; i++) {
            sb.append(String.format(Locale.US, "%02X", pids.get(i)));
        }
        return sb.toString();
    }

    /** 解析多 PID 合并 Mode 01 ISO-TP 响应负载 (41 <pid1> <data1...> <pid2> <data2...> ...)。 */
    public static Map<Integer, Double> parseMultiMode01(int[] payload) {
        Map<Integer, Double> out = new LinkedHashMap<>();
        if (payload == null || payload.length < 3 || payload[0] != 0x41) {
            return out;
        }
        int idx = 1;
        while (idx < payload.length) {
            int pid = payload[idx];
            int dataLen = fixedMode01DataLen(pid);
            if (dataLen <= 0 || idx + 1 + dataLen > payload.length) {
                break;
            }
            int[] slice = new int[2 + dataLen];
            slice[0] = 0x41;
            slice[1] = pid;
            System.arraycopy(payload, idx + 1, slice, 2, dataLen);
            Double val = decodeStdPid(pid, slice);
            if (val != null) {
                out.put(pid, val);
            }
            idx += 1 + dataLen;
        }
        return out;
    }

    /**
     * 解析开启 ATH1 后的单帧/多帧 CAN ISO-TP 负载字节：
     * - 自动忽略 SEARCHING / OK / 噪声行；
     * - 自动跳过 UDS Response Pending (03 7F <sid> 78 或 7F <sid> 78)；
     * - 支持 11-bit CAN ID (3 位 Hex，如 7E8) 与 29-bit CAN ID (8 位 Hex，如 18DAF110)；
     * - 当 expectedHeader 为空时，优先取 7E8（标准发动机 ECU 响应地址）。
     */
    public static int[] parseIsoTp(String raw, String expectedHeader) {
        if (raw == null || raw.isEmpty()) return new int[0];

        List<String> hdrs = new ArrayList<>();
        List<int[]> bodies = new ArrayList<>();
        String[] lines = raw.replace('\r', '\n').split("\n");
        for (String line : lines) {
            String trimmed = line.replace(">", "").trim().toUpperCase(Locale.US);
            if (trimmed.isEmpty()
                    || trimmed.startsWith("SEARCHING")
                    || trimmed.startsWith("BUS INIT")
                    || trimmed.startsWith("NO DATA")
                    || trimmed.startsWith("UNABLE")
                    || trimmed.startsWith("CAN ERROR")
                    || trimmed.startsWith("BUFFER FULL")
                    || trimmed.startsWith("STOPPED")
                    || trimmed.equals("OK")
                    || trimmed.equals("?")) {
                continue;
            }
            // 仅接受由十六进制与空格组成的纯帧行，避免非报文噪声混入有效帧
            boolean onlyHexAndSpace = true;
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')) {
                    hex.append(c);
                } else if (c != ' ') {
                    onlyHexAndSpace = false;
                    break;
                }
            }
            if (!onlyHexAndSpace || hex.length() < 5) continue;

            String hdr;
            String bodyHex;
            // 判断 11-bit (3 hex chars + 偶数位字节) 还是 29-bit (合法 29-bit CAN ID <= 0x1FFFFFFF，首字符为 0/1)
            char firstChar = hex.charAt(0);
            if ((hex.length() & 1) == 1 && hex.length() >= 5) {
                hdr = hex.substring(0, 3);
                bodyHex = hex.substring(3);
            } else if ((hex.length() & 1) == 0 && hex.length() >= 10
                    && (firstChar == '0' || firstChar == '1'
                    || (expectedHeader != null && expectedHeader.length() == 8
                        && hex.substring(0, 8).equalsIgnoreCase(expectedHeader)))) {
                hdr = hex.substring(0, 8);
                bodyHex = hex.substring(8);
            } else {
                continue;
            }

            if (bodyHex.isEmpty() || (bodyHex.length() & 1) != 0) continue;
            if (expectedHeader != null && !expectedHeader.isEmpty() && !hdr.equalsIgnoreCase(expectedHeader)) {
                continue;
            }

            int len = bodyHex.length() / 2;
            int[] bytes = new int[len];
            for (int i = 0; i < len; i++) {
                bytes[i] = Integer.parseInt(bodyHex.substring(i * 2, i * 2 + 2), 16);
            }

            // 跳过 UDS NRC 0x78 (Response Pending) 等待帧
            if (isResponsePendingFrame(bytes)) {
                continue;
            }

            hdrs.add(hdr);
            bodies.add(bytes);
        }

        if (hdrs.isEmpty()) return new int[0];

        String targetHdr = hdrs.get(0);
        if (expectedHeader == null || expectedHeader.isEmpty()) {
            for (String h : hdrs) {
                if ("7E8".equals(h) || "18DAF110".equals(h)) {
                    targetHdr = h;
                    break;
                }
            }
        }

        List<Integer> out = new ArrayList<>();
        int totalLen = -1;
        boolean startedMulti = false;
        List<int[]> matched = new ArrayList<>();
        for (int i = 0; i < hdrs.size(); i++) {
            if (targetHdr.equals(hdrs.get(i))) {
                matched.add(bodies.get(i));
            }
        }

        for (int[] b : matched) {
            if (b.length == 0) continue;
            int pci = (b[0] >> 4) & 0x0F;
            if (pci == 0x0 && !startedMulti && b[0] >= 1 && b[0] <= 7 && b.length >= 1 + b[0]) {
                int sfLen = b[0] & 0x0F;
                int[] res = new int[sfLen];
                System.arraycopy(b, 1, res, 0, sfLen);
                return res;
            } else if (pci == 0x1 && b.length >= 2) {
                startedMulti = true;
                totalLen = ((b[0] & 0x0F) << 8) | b[1];
                for (int k = 2; k < b.length; k++) out.add(b[k]);
            } else if (pci == 0x2 && startedMulti) {
                for (int k = 1; k < b.length; k++) out.add(b[k]);
            }
        }

        if (startedMulti) {
            // 严格校验多帧完整性：若丢失续帧导致实际字节数不足 totalLen，直接丢弃防误解码
            if (totalLen <= 0 || out.size() < totalLen) {
                return new int[0];
            }
            int[] res = new int[totalLen];
            for (int i = 0; i < totalLen; i++) res[i] = out.get(i);
            return res;
        }

        // 兜底：部分 ELM327 固件在 ATCAF1 模式下不回显 PCI 字节，直接输出负载 (41/43/49/59/62)
        if (matched.size() == 1) {
            int[] b = matched.get(0);
            int firstByte = b[0];
            if (firstByte == 0x41 || firstByte == 0x43 || firstByte == 0x47
                    || firstByte == 0x49 || firstByte == 0x4A || firstByte == 0x59 || firstByte == 0x62) {
                return b;
            }
        }
        return new int[0];
    }

    private static boolean isResponsePendingFrame(int[] b) {
        // 标准带 PCI: 03 7F <sid> 78 ...
        if (b.length >= 4 && (b[0] & 0xF0) == 0x00 && b[1] == 0x7F && b[3] == 0x78) {
            return true;
        }
        // 无 PCI 裸帧: 7F <sid> 78
        return b.length >= 3 && b[0] == 0x7F && b[2] == 0x78;
    }

    /** 解析 Mode 01 支持位图 (01 00 / 01 20 / 01 40 / 01 60 / 01 80 / 01 A0 / 01 C0)。 */
    public static Set<Integer> decodeSupportedPids(int basePid, int[] payload) {
        Set<Integer> out = new HashSet<>();
        if (payload == null || payload.length < 6 || payload[0] != 0x41 || payload[1] != basePid) {
            return out;
        }
        long mask = ((long) payload[2] << 24)
                | ((long) payload[3] << 16)
                | ((long) payload[4] << 8)
                | (long) payload[5];
        for (int bit = 0; bit < 32; bit++) {
            if ((mask & (1L << (31 - bit))) != 0) {
                out.add(basePid + bit + 1);
            }
        }
        return out;
    }

    /**
     * 基于 ECU 实际支持的 Mode 01 位图，自动生成去重后的最优采样清单：
     * - fastPids: 常规行车高频通道（避免重复轮询同物理量传感器浪费 BLE 往返）
     * - burstPids: 大油门/正增压加速段提频核心子集（聚焦转速、增压/MAP、点火、进气温、油门、空燃比、油轨压）
     * - slowPids: 低频环境/热管理/燃油修正通道
     */
    public static PollingPlan selectPollingPlan(Set<Integer> supported) {
        Set<Integer> sup = (supported == null) ? Collections.emptySet() : supported;
        LinkedHashSet<Integer> fast = new LinkedHashSet<>();
        LinkedHashSet<Integer> burst = new LinkedHashSet<>();
        LinkedHashSet<Integer> slow = new LinkedHashSet<>();

        // 1) 转速 (始终保底)
        fast.add(0x0C);
        burst.add(0x0C);

        // 2) 增压/进气歧管绝对压力：优先高精度 0x87 与 0x70（可同时拿目标/实际增压），回退经典 0x0B
        Integer primaryMap = firstSupported(sup, 0x87, 0x70, 0x0B);
        if (primaryMap != null) {
            fast.add(primaryMap);
            burst.add(primaryMap);
        }
        if (sup.contains(0x70) && !fast.contains(0x70)) {
            fast.add(0x70);
            burst.add(0x70);
        }

        // 3) 点火提前角
        if (sup.contains(0x0E)) {
            fast.add(0x0E);
            burst.add(0x0E);
        }

        // 4) 进气温度（优先中冷后 CACT 0x77 -> 扩展 IAT 0x68 -> 经典 IAT 0x0F，三选一不冗余）
        Integer iatPid = firstSupported(sup, 0x77, 0x68, 0x0F);
        if (iatPid != null) {
            fast.add(iatPid);
            burst.add(iatPid);
        }

        // 5) 节气门与油门踏板
        Integer thrPid = firstSupported(sup, 0x11, 0x45);
        if (thrPid != null) {
            fast.add(thrPid);
            burst.add(thrPid);
        }
        if (sup.contains(0x49)) {
            fast.add(0x49);
            if (thrPid == null) burst.add(0x49);
        }

        // 6) 宽域空燃比 Lambda（优先电流型 0x34 -> 电压型 0x24 -> 目标 0x44）
        Integer lambdaPid = firstSupported(sup, 0x34, 0x24, 0x44);
        if (lambdaPid != null) {
            fast.add(lambdaPid);
            burst.add(lambdaPid);
        }

        // 7) 高压油轨压（优先多帧控制 0x6D -> 表压 0x23 -> 绝压 0x59）
        Integer railPid = firstSupported(sup, 0x6D, 0x23, 0x59);
        if (railPid != null) {
            fast.add(railPid);
            burst.add(railPid);
        }

        // 8) 常规高频但加速提频时可暂让路的辅助负荷/扭矩通道
        Integer loadPid = firstSupported(sup, 0x04, 0x43);
        if (loadPid != null) fast.add(loadPid);
        if (sup.contains(0x62)) fast.add(0x62);

        // 9) 低频慢变量（大气压、水温、机油温、排温/三元温、参考扭矩、燃油修正、车速）
        if (sup.contains(0x33)) slow.add(0x33);
        if (sup.contains(0x05)) slow.add(0x05);
        if (sup.contains(0x5C)) slow.add(0x5C);
        Integer egtPid = firstSupported(sup, 0x3C, 0x78, 0x3D);
        if (egtPid != null) slow.add(egtPid);
        if (sup.contains(0x63)) slow.add(0x63);
        if (sup.contains(0x06)) slow.add(0x06);
        if (sup.contains(0x07)) slow.add(0x07);
        if (sup.contains(0x0D)) slow.add(0x0D);

        return new PollingPlan(new ArrayList<>(fast), new ArrayList<>(burst), new ArrayList<>(slow));
    }

    private static Integer firstSupported(Set<Integer> sup, int... candidates) {
        for (int p : candidates) {
            if (sup.contains(p)) return p;
        }
        return null;
    }

    /** 判断是否触发大油门/正增压加速段提频模式 (Burst Mode)。 */
    public static boolean isBurstTrigger(Double throttlePct, Double pedalPct, Double boostBar, Double loadPct) {
        if (throttlePct != null && throttlePct >= 65.0) return true;
        if (pedalPct != null && pedalPct >= 65.0) return true;
        if (boostBar != null && boostBar >= 0.30) return true;
        return loadPct != null && loadPct >= 75.0;
    }

    /** 解析标准与扩展 Mode 01 PID 单值输出。 */
    public static Double decodeStdPid(int pid, int[] payload) {
        if (payload == null || payload.length < 3 || payload[0] != 0x41 || payload[1] != pid) {
            return null;
        }
        int a = payload[2];
        int b = payload.length >= 4 ? payload[3] : 0;
        switch (pid) {
            case 0x04: // 计算负荷 %
            case 0x11: // 节气门开度 %
            case 0x45: // 相对节气门 %
            case 0x49: // 油门踏板位置 D %
                return a * 100.0 / 255.0;
            case 0x43: // 绝对负荷 %
                if (payload.length < 4) return null;
                return ((a << 8) | b) * 100.0 / 255.0;
            case 0x05: // 冷却液温度 °C
            case 0x0F: // 进气温度 °C
            case 0x46: // 环境温度 °C
            case 0x5C: // 机油温度 °C
                return (double) (a - 40);
            case 0x06: // STFT B1 %
            case 0x07: // LTFT B1 %
            case 0x08: // STFT B2 %
            case 0x09: // LTFT B2 %
                return (a - 128) * 100.0 / 128.0;
            case 0x0B: // 进气歧管绝对压力 MAP kPa
            case 0x0D: // 车速 km/h
            case 0x33: // 大气压力 kPa
                return (double) a;
            case 0x0C: // 发动机转速 rpm
                if (payload.length < 4) return null;
                return ((a << 8) | b) / 4.0;
            case 0x0E: // 点火提前角 °
                return a / 2.0 - 64.0;
            case 0x10: // 空气流量 MAF g/s
                if (payload.length < 4) return null;
                return ((a << 8) | b) / 100.0;
            case 0x23: // 高压油轨表压 kPa
            case 0x59: // 高压油轨绝压 kPa
                if (payload.length < 4) return null;
                return (double) (((a << 8) | b) * 10);
            case 0x3C: // 三元前段排温 B1S1 °C
            case 0x3D: // 三元前段排温 B2S1 °C
                if (payload.length < 4) return null;
                return (((a << 8) | b) / 10.0) - 40.0;
            case 0x42: // 控制模块电压 V
                if (payload.length < 4) return null;
                return ((a << 8) | b) / 1000.0;
            case 0x24: // 宽域氧传感器(电压型) Lambda
            case 0x25: // 宽域氧传感器 B1S2 Lambda
            case 0x34: // 宽域氧传感器(电流型，欧六/国六常见) Lambda
            case 0x44: // 目标空燃比 Lambda
                if (payload.length < 4) return null;
                return ((a << 8) | b) * 2.0 / 65536.0;
            case 0x61: // 驾驶员请求扭矩 %
            case 0x62: // 发动机实际扭矩 %
                return (double) (a - 125);
            case 0x63: // 发动机参考扭矩 Nm
                if (payload.length < 4) return null;
                return (double) ((a << 8) | b);
            case 0x68: // 扩展进气温度传感器 (SAE J1979): byte0=bitmap, byte1=B1S1, byte2=B1S2
                if (payload.length >= 4 && (a & 0x01) != 0) return (double) (b - 40);
                if (payload.length >= 5 && (a & 0x02) != 0) return (double) (payload[4] - 40);
                return null;
            case 0x6D: { // 高压燃油压力控制 (多帧): 优先返回实际轨压 kPa
                Pid6dRail r = decodePid6d(payload);
                if (r == null) return null;
                return r.actualKpa != null ? r.actualKpa : r.targetKpa;
            }
            case 0x70: { // 涡轮增压压力控制 (多帧): 优先返回实际增压绝压 kPa
                Pid70Boost boost = decodePid70(payload);
                if (boost == null) return null;
                return boost.actualKpa != null ? boost.actualKpa : boost.targetKpa;
            }
            case 0x77: // 中冷器后进气温度 CACT (SAE J1979): byte0=bitmap, byte1=B1S1, byte2=B1S2
                if (payload.length >= 4 && (a & 0x01) != 0) return (double) (b - 40);
                if (payload.length >= 5 && (a & 0x02) != 0) return (double) (payload[4] - 40);
                return null;
            case 0x78: // 排气温度传感器 Bank 1 (多帧): byte0=bitmap, 后续每 2 字节 0.1°C - 40
            case 0x79: // 排气温度传感器 Bank 2
                for (int idx = 0; idx < 4; idx++) {
                    int off = 3 + idx * 2;
                    if ((a & (1 << idx)) != 0 && payload.length >= off + 2) {
                        return (((payload[off] << 8) | payload[off + 1]) * 0.1) - 40.0;
                    }
                }
                return null;
            case 0x87: // 扩展高精度进气歧管绝对压力 MAP (0.03125 kPa/bit)
                if (payload.length >= 5 && (a & 0x01) != 0) {
                    return ((payload[3] << 8) | payload[4]) * 0.03125;
                }
                if (payload.length >= 7 && (a & 0x02) != 0) {
                    return ((payload[5] << 8) | payload[6]) * 0.03125;
                }
                return null;
            default:
                return null;
        }
    }

    /** 完整解析 SAE J1979 PID 0x70（同时提取目标增压与实际增压绝压，单位 kPa）。 */
    public static Pid70Boost decodePid70(int[] payload) {
        if (payload == null || payload.length < 5 || payload[0] != 0x41 || payload[1] != 0x70) {
            return null;
        }
        int mask = payload[2];
        Double target = null;
        Double actual = null;
        if ((mask & 0x01) != 0 && payload.length >= 5) {
            target = ((payload[3] << 8) | payload[4]) * 0.03125;
        }
        if ((mask & 0x02) != 0 && payload.length >= 7) {
            actual = ((payload[5] << 8) | payload[6]) * 0.03125;
        }
        if (target == null && actual == null) return null;
        return new Pid70Boost(target, actual);
    }

    /** 完整解析 SAE J1979 PID 0x6D（目标油轨压、实际油轨压 kPa 与燃油温度 °C）。 */
    public static Pid6dRail decodePid6d(int[] payload) {
        if (payload == null || payload.length < 5 || payload[0] != 0x41 || payload[1] != 0x6D) {
            return null;
        }
        int mask = payload[2];
        Double target = null;
        Double actual = null;
        Double temp = null;
        if ((mask & 0x01) != 0 && payload.length >= 5) {
            target = (double) (((payload[3] << 8) | payload[4]) * 10);
        }
        if ((mask & 0x02) != 0 && payload.length >= 7) {
            actual = (double) (((payload[5] << 8) | payload[6]) * 10);
        }
        if ((mask & 0x04) != 0 && payload.length >= 8) {
            temp = (double) (payload[7] - 40);
        }
        if (target == null && actual == null && temp == null) return null;
        return new Pid6dRail(target, actual, temp);
    }

    /** 解析 UDS 0x22 动态通道响应（支持可选字节偏移与 1 / 2 / 4 字节大端有符号/无符号数值，兼容 OBDb 信号集）。 */
    public static Double decodeUdsDid(UdsChannel ch, int[] payload) {
        if (ch == null || ch.did == null || ch.did.length() != 4) return null;
        if (payload == null || payload.length < 4 || payload[0] != 0x62) return null;
        int d0 = Integer.parseInt(ch.did.substring(0, 2), 16);
        int d1 = Integer.parseInt(ch.did.substring(2, 4), 16);
        if (payload[1] != d0 || payload[2] != d1) return null;
        int start = 3 + ch.byteOffset;
        int avail = payload.length - start;
        if (avail <= 0) return null;

        int useLen = ch.byteLen;
        if (useLen == 0) {
            useLen = (avail == 1) ? 1 : (avail >= 4 ? 4 : 2);
        }
        if (avail < useLen) return null;

        long raw;
        if (useLen == 1) {
            raw = ch.signed ? (byte) payload[start] : payload[start];
        } else if (useLen == 4) {
            int val32 = (payload[start] << 24) | (payload[start + 1] << 16)
                    | (payload[start + 2] << 8) | payload[start + 3];
            raw = ch.signed ? (long) val32 : (val32 & 0xFFFFFFFFL);
        } else {
            int val16 = (payload[start] << 8) | payload[start + 1];
            raw = ch.signed ? (short) val16 : val16;
        }
        return raw * ch.scale + ch.offset;
    }

    /** 将 2 字节标准 OBD-II 故障码解码为 P/C/B/U 字符串。 */
    public static String decodeObdDtc(int hi, int lo) {
        char[] prefix = new char[]{'P', 'C', 'B', 'U'};
        char p = prefix[(hi >> 6) & 0x03];
        int d1 = (hi >> 4) & 0x03;
        int d2 = hi & 0x0F;
        return String.format(Locale.US, "%c%d%X%02X", p, d1, d2, lo & 0xFF);
    }

    /** 解析 Mode 03 (0x43) / 07 (0x47) / 0A (0x4A) 故障码列表。 */
    public static List<String> parseObdDtcs(int expectedResp, int[] payload) {
        List<String> dtcs = new ArrayList<>();
        if (payload == null || payload.length < 2 || payload[0] != expectedResp) {
            return dtcs;
        }
        int start = ((payload.length - 2) % 2 == 0) ? 2 : 1;
        for (int i = start; i + 1 < payload.length; i += 2) {
            int hi = payload[i];
            int lo = payload[i + 1];
            if (hi == 0 && lo == 0) continue;
            dtcs.add(decodeObdDtc(hi, lo));
        }
        return dtcs;
    }

    public static String bytesToAsciiOrHex(int[] data, int offset) {
        if (data == null || data.length <= offset) return "";
        int len = data.length - offset;
        int printable = 0;
        StringBuilder asc = new StringBuilder();
        StringBuilder hex = new StringBuilder();
        for (int i = offset; i < data.length; i++) {
            int v = data[i];
            if (v >= 32 && v <= 126) {
                printable++;
                asc.append((char) v);
            }
            if (i > offset) hex.append(' ');
            hex.append(String.format(Locale.US, "%02X", v));
        }
        if (printable >= len * 0.75) {
            return asc.toString().trim();
        }
        return hex.toString();
    }

    /** ECU 断电无响应（rpm == null）时的快速封存阈值：15 秒。 */
    public static final long ENGINE_OFF_ECU_SILENT_SEAL_MS = 15_000L;
    /** 自动启停 / ECU 仍在线回 0 转时的宽容保持阈值：180 秒（3 分钟），避免等红灯断连切碎行程。 */
    public static final long ENGINE_OFF_AUTO_STOP_SEAL_MS = 180_000L;

    public enum StopSealDecision {
        KEEP_RECORDING,
        WAIT_AUTO_STOP,
        WAIT_ECU_OFFLINE,
        SEAL_ECU_OFFLINE,
        SEAL_AUTO_STOP_TIMEOUT
    }

    /** 判定车辆是否处于活跃行车态（发动机运转，或混动/轻混滑行车速 > 2 km/h）。 */
    public static boolean isTripActive(Double rpm, Double speedKmh) {
        return (rpm != null && rpm > 100.0) || (speedKmh != null && speedKmh > 2.0);
    }

    /**
     * 区分「自动启停等红灯（ECU 在线回 0 转）」与「真正熄火断电（ECU 静默无响应）」：
     * - 活跃行车态 -> KEEP_RECORDING；
     * - ECU 静默 (rpm == null) 持续 >= 15s -> SEAL_ECU_OFFLINE（快速封存省电并上传）；
     * - ECU 在线但 rpm <= 100 持续 >= 180s -> SEAL_AUTO_STOP_TIMEOUT（防止长期通电驻车耗电）；
     * - 未达上述阈值时保持连接等待复燃，不切碎行程、不触发冷却窗。
     */
    public static StopSealDecision evaluateTripStop(Double rpm, Double speedKmh, long nowMs,
                                                    long ecuOfflineSinceMs, long zeroRpmSinceMs) {
        if (isTripActive(rpm, speedKmh)) {
            return StopSealDecision.KEEP_RECORDING;
        }
        if (rpm == null) {
            if (ecuOfflineSinceMs > 0 && (nowMs - ecuOfflineSinceMs) >= ENGINE_OFF_ECU_SILENT_SEAL_MS) {
                return StopSealDecision.SEAL_ECU_OFFLINE;
            }
            if (zeroRpmSinceMs > 0 && (nowMs - zeroRpmSinceMs) >= ENGINE_OFF_AUTO_STOP_SEAL_MS) {
                return StopSealDecision.SEAL_AUTO_STOP_TIMEOUT;
            }
            return StopSealDecision.WAIT_ECU_OFFLINE;
        }
        if (zeroRpmSinceMs > 0 && (nowMs - zeroRpmSinceMs) >= ENGINE_OFF_AUTO_STOP_SEAL_MS) {
            return StopSealDecision.SEAL_AUTO_STOP_TIMEOUT;
        }
        return StopSealDecision.WAIT_AUTO_STOP;
    }

    /** 未探测到 ECU 时的等待点火试探策略（避免停在 ATSP0 配 650ms 短超时漏检着车，OBD#2）。 */
    public static final int IDLE_PROBE_FAST_TIMEOUT_MS = 1000;
    public static final int IDLE_PROBE_AUTO_TIMEOUT_MS = 2500;

    public static final class IdleProbePlan {
        public final String protocolCmd;
        public final int timeoutMs;

        public IdleProbePlan(String protocolCmd, int timeoutMs) {
            this.protocolCmd = protocolCmd;
            this.timeoutMs = timeoutMs;
        }
    }

    /**
     * 每 4 拍中前 3 拍优先以 ATSP6 (11-bit 500k CAN) 配 1000ms 快速试探，
     * 第 4 拍交替以 ATSP0 (全协议自动扫描) 配 2500ms 完整超时兼容 29-bit/老协议车型。
     */
    public static IdleProbePlan selectIdleProbePlan(int idleCycle) {
        if (idleCycle >= 0 && (idleCycle % 4) == 3) {
            return new IdleProbePlan("ATSP0", IDLE_PROBE_AUTO_TIMEOUT_MS);
        }
        return new IdleProbePlan("ATSP6", IDLE_PROBE_FAST_TIMEOUT_MS);
    }
}
