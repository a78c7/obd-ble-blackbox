package io.github.a78c7.obdblackbox;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 严格只读安全围栏（协议层硬拦截）：
 * 1) 拒绝任何含 CR/LF 或不可见控制字符的多命令拼接注入；
 * 2) AT/ST 指令采用精确白名单 + 严格参数正则，彻底封杀 STPX（任意原始帧发射）与 ATSD（写 EEPROM）；
 * 3) OBD/UDS 仅放行只读查询服务（01/02/03/06/07/09/0A/19/22/3E 及默认会话 10 01），
 *    任何清码(04/14)、编程/扩展会话(10 02/10 03)、复位(11)、安全解锁(27)、写数据(2E/3D)、
 *    IO/例程控制(2F/31)、刷写下载(34/35/36/37)一律硬拦截。
 */
public final class ReadOnlyGuard {

    private static final Set<String> EXACT_AT_ST = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "ATZ", "ATWS", "ATD", "ATI", "ATRV", "ATDP", "ATDPN", "ATAL", "ATNL", "ATPC",
            "ATBI", "AT@1", "AT@2", "ATCRA",
            "STI", "STDI", "STSN", "STSL", "STFCP"
    )));

    private static final Pattern[] PARAM_AT_ST_PATTERNS = new Pattern[]{
            Pattern.compile("^AT[ELSH][01]$"),                  // ATE0/1, ATL0/1, ATS0/1, ATH0/1 (封杀 ATSD!)
            Pattern.compile("^ATAT[012]$"),                     // 自适应定时 ATAT0/1/2
            Pattern.compile("^ATCAF[01]$"),                     // CAN 自动格式化
            Pattern.compile("^ATCFC[01]$"),                     // CAN 流控
            Pattern.compile("^ATSP[0-9A-C]$"),                  // 协议选择 ATSP0..C
            Pattern.compile("^ATTP[0-9A-C]$"),                  // 试探协议 ATTP0..C
            Pattern.compile("^ATST[0-9A-F]{2}$"),               // 超时设置 ATST00..FF
            Pattern.compile("^ATSH[0-9A-F]{3,8}$"),             // 发送帧头 ATSH 7E0 / 18DB33F1
            Pattern.compile("^ATCRA[0-9A-F]{3,8}$"),            // 接收过滤 ATCRA 7E8
            Pattern.compile("^STP[0-9]{2}$"),                   // STN 协议切换 STP33 等 (封杀 STPX!)
            Pattern.compile("^STCSEGR[01]$"),                   // STN CAN 分段接收
            Pattern.compile("^STCSEGT[01]$"),                   // STN CAN 分段发送
            Pattern.compile("^STPTOT[0-9A-F]{1,4}$"),           // STN 超时
            Pattern.compile("^STPTRX[0-9A-F]{1,4}$")
    };

    private static final Set<String> ALLOWED_HEX_SERVICES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("01", "02", "03", "06", "07", "09", "0A", "19", "22", "3E"))
    );

    private static final Set<String> ALLOWED_FRAME_HINT_SERVICES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("01", "06", "09", "22"))
    );

    private ReadOnlyGuard() {
    }

    public static final class ReadOnlyViolationException extends IllegalArgumentException {
        public ReadOnlyViolationException(String message) {
            super(message);
        }
    }

    /**
     * 校验待发送命令严格位于只读白名单中，并返回不含换行/控制字符的规范单行命令。
     * 任何违禁命令或控制字符注入将立即抛出 ReadOnlyViolationException。
     */
    public static String assertReadOnly(String rawCmd) {
        if (rawCmd == null) {
            throw new ReadOnlyViolationException("空命令被只读安全围栏拦截");
        }
        // 1) 硬拦截任何 CR/LF/TAB 或不可见控制字符，杜绝多命令注入（如 "01 0C\r04"）
        for (int i = 0; i < rawCmd.length(); i++) {
            char c = rawCmd.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                throw new ReadOnlyViolationException("包含非法控制字符/换行的命令被拦截");
            }
        }

        String trimmed = rawCmd.trim().toUpperCase(Locale.US);
        if (trimmed.isEmpty()) {
            throw new ReadOnlyViolationException("空命令被只读安全围栏拦截");
        }
        String compact = trimmed.replace(" ", "");

        // 2) AT / ST 命令：仅允许精确白名单与严格参数正则，彻底封杀 STPX / ATSD 等危险指令
        if (compact.startsWith("AT") || compact.startsWith("ST")) {
            if (EXACT_AT_ST.contains(compact)) {
                return compact;
            }
            for (Pattern p : PARAM_AT_ST_PATTERNS) {
                if (p.matcher(compact).matches()) {
                    return compact;
                }
            }
            throw new ReadOnlyViolationException("未在严格只读白名单中的 AT/ST 命令被拦截: " + trimmed);
        }

        // 3) 十六进制 OBD / UDS 命令校验
        if (compact.length() < 2 || !isHex(compact)) {
            throw new ReadOnlyViolationException("非法十六进制 OBD/UDS 命令: " + trimmed);
        }

        // ELM327 仅允许在 01/06/09/22 末尾附加 1 位非零预期帧数加速提示（如 010C1）
        if ((compact.length() & 1) == 1) {
            String sid = compact.substring(0, 2);
            char hint = compact.charAt(compact.length() - 1);
            if (!ALLOWED_FRAME_HINT_SERVICES.contains(sid) || hint == '0') {
                throw new ReadOnlyViolationException("非法奇数长度命令: " + trimmed);
            }
        }

        String sid = compact.substring(0, 2);
        // 特例：仅允许切回默认诊断会话 10 01（严禁编程 10 02 / 扩展 10 03）
        if ("10".equals(sid)) {
            if ("1001".equals(compact)) {
                return compact;
            }
            throw new ReadOnlyViolationException("非默认诊断会话命令被拦截: " + trimmed);
        }

        if (!ALLOWED_HEX_SERVICES.contains(sid)) {
            throw new ReadOnlyViolationException("高危或非只读服务 0x" + sid + " 被拦截: " + trimmed);
        }

        return compact;
    }

    public static boolean isReadOnly(String rawCmd) {
        try {
            assertReadOnly(rawCmd);
            return true;
        } catch (ReadOnlyViolationException e) {
            return false;
        }
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }
}
