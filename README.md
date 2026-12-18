# OBD BLE Blackbox

[![CI](https://github.com/a78c7/obd-ble-blackbox/actions/workflows/ci.yml/badge.svg)](https://github.com/a78c7/obd-ble-blackbox/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/a78c7/obd-ble-blackbox?label=APK%20Release)](https://github.com/a78c7/obd-ble-blackbox/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-0284C7.svg)](./LICENSE)

**超轻零耗电 Android BLE 行车 OBD 黑匣子 + 零依赖私有云接收与自动体检分析套件**

[English Documentation (README.en.md)](./README.en.md) · [下载最新 APK (Releases)](https://github.com/a78c7/obd-ble-blackbox/releases/latest) · [版本更新说明 (RELEASE_NOTES.md)](./RELEASE_NOTES.md) · [MIT License](./LICENSE)

---

> **🛡️ 安全承诺：全程 100% 纯只读查询，绝不写入 ECU**
>
> Android 端（`ReadOnlyGuard.java`）与桌面工具（`tools/obd_common.py`）均在底层传输层内建**硬性只读白名单拦截器**：
> - **仅允许发送**：适配器只读配置（`AT`/`ST`）与只读诊断查询（OBD Mode `01`/`02`/`03`/`06`/`07`/`09`/`0A`、UDS `0x19`/`0x22`/`0x3E` 与默认会话 `10 01`）。
> - **底层硬拦截**：任何清故障码（`04`/`14`）、编程/扩展会话（`10 02`/`10 03`）、ECU 复位（`11`）、安全解锁（`27`）、写数据/编码（`2E`/`3D`）、IO 与例程控制（`2F`/`31`）、刷写下载（`34`/`35`/`36`/`37`）指令均在发出前直接抛出异常拦截，**物理上不可能改写原车 ECU 数据或触发刷写计数**。

---

## 核心特性

- **真正零耗电守株待兔唤醒**：离车熄火并完成保存/上传后，前台服务与通知**自动彻底退出**（0 常驻进程、0 通知），仅将已绑定适配器的 MAC 卸载给手机蓝牙芯片硬件级 `BluetoothLeScanner + PendingIntent` 过滤器；上车后 **3～5 秒自动唤醒开录**，完全不依赖手机是否连接车机蓝牙。
- **开箱即用的「纯本地模式 + 离线行车档案看板」+ 可选「零依赖私有云」**：
  - **手机端直看**：内置轻量离线看板（[viewer/index.html](./viewer/index.html) 打包进 APK，整包仅约 104 KB），着车自动录 CSV，下车在 App 首页点 **「离线行车档案看板」** 直接看交互曲线、体检实用建议和养车倒计时，不开局域网端口、日常照样零耗电。
  - **电脑端拖入直看**：点「本地行程导出」通过微信/文件发到电脑，双击打开 `viewer/index.html` 把 CSV 直接拖进浏览器即可大屏分析，数据 100% 不离机。
  - **私有云模式**：打开设置里的私有云开关，填入自己的 HTTPS 地址与密钥，即可自动上传、出库补传，并可通过 `/ui` 直接在浏览器查看云端档案（所有数据接口未鉴权静默 404）。
- **完整兼容国六 B / 欧六现代 ECU 与经典 OBD-II**：
  - 原生解码 `0x34`（电流型宽域 Lambda）、`0x3C`/`0x78`（排温/三元温度）、`0x62+0x63`（实际扭矩 Nm）、`0x68`（多路进气温）、`0x6D`（多帧高压油轨控制）、`0x70`（目标/实际增压）、`0x77`（中冷后进气温 CACT）、`0x87`（高精度 MAP），并自动跳过 UDS `7F xx 78` Pending 等待帧、绝不截断多帧扩展 PID。
  - **多 PID 合并批查 + 加速段智能提频（Burst Mode）**：自动试探 ECU 的 SAE J1979 多 PID 单包合查能力（单次请求打包最多 6 个标准 PID，采样率提升 2～4 倍，老车自动退回单查）；检测到大油门或正增压时聚焦核心动力通道并暂缓低频与网络 I/O。
- **打通 GitHub `OBDb` 社区信号库 + 长期趋势体检**：支持多控制单元（`tx`/`rx` 如变速箱 `7E1`、电池 BMS `7E4`）UDS `0x22` 动态路由，`tools/import_obdb.py` 一键转换 `OBDb` 车型 JSON；`tools/trend_obd.py` 跨多趟追踪 12V 电瓶衰减、燃油修正漂移与进气温升趋势。
- **纯原生零依赖、中英双语自适应、2 秒极速编译**：Android 端无 Gradle、无 AndroidX、无广告，内置 `strings.xml` 自动跟随系统切换中英文，首页提供「上趟行程速览」卡；服务端纯 Python 标准库零依赖。

---

## 系统架构

```mermaid
flowchart LR
    OBD["OBD 蓝牙适配器 (BLE / SPP)"] -->|"硬件级 MAC 过滤 3~5秒唤醒"| WAKE["BluetoothLeScanner + PendingIntent"]
    WAKE -->|"拉起短生命周期前台服务"| SVC["Android 黑匣子服务 (纯只读围栏)"]
    SVC -->|"离车自动退出归零耗电"| WAKE
    SVC -->|"纯本地模式: 一键系统分享"| LOCAL["本机 trips/*.csv"]
    SVC -->|"私有云模式: HTTPS + JobScheduler 断网补传"| SRV["零依赖 Python 接收服务端 (无Token返回404)"]
    SRV -->|"下发 channels.json 动态 UDS 通道"| SVC
    LOCAL -->|"一键体检与绘图"| ANA["tools/analyze_obd.py (报告 + 浅色 PNG 曲线)"]
    SRV -->|"离线批量体检"| ANA
```

---

## 自动体检曲线预览

![OBD 行车体检浅色四子图示例](./docs/sample-telemetry-zh.png)

> *注：上图由合成加速测试数据通过 `python3 tools/analyze_obd.py --plot` 生成，演示转速/增压、点火角（含高负荷退点火自动红线标出）、进气温/排温与空燃比/高压油轨压 4 子图效果，不含任何实车隐私数据。*

---

## 已知兼容的 OBD 适配器

| 适配器型号 | 通信方式 | BLE UUID 通道 | 推荐度与说明 |
| :--- | :--- | :--- | :--- |
| **Vgate vLinker MC+** | BLE + 经典 SPP 双模 | `18F0 / 2AF0 / 2AF1` | **强烈推荐（已实车长测验证）**。低功耗休眠极稳，支持多帧长报文与 STN 指令，免反复拔插不亏电瓶 |
| **Vgate vLinker FD+ / BM+** | BLE + SPP | `18F0 / 2AF0 / 2AF1` | 推荐，与 MC+ 同系稳定 BLE 透传通道 |
| **OBDLink CX / MX+** | BLE / SPP | 标准透传 / SPP | 推荐，STN 芯片协议栈完整，自动休眠可靠 |
| **通用 BLE ELM327 适配器** | BLE | `FFF0 / FFF1 / FFF2` 或 `Nordic UART` | 基本可用（App 已内置三组主流 UUID 与动态探测回退） |
| 廉价山寨 ELM327 v2.1 塑料壳 | 仅经典蓝牙 / 残缺固件 | — | **不推荐**：常缺少自动休眠（易亏电瓶）且多帧 ISO-TP / 扩展 PID 容易丢帧 |

---

## 大白话快速上手

### 方式一：纯本地模式（最简单，无需服务器，3 分钟用上）

1. **安装并授权**：前往 [GitHub Releases](https://github.com/a78c7/obd-ble-blackbox/releases/latest) 直接下载已签名 APK 安装（或使用下方命令 2 秒本地自编），打开后允许「附近蓝牙设备」与「通知」权限。
2. **绑定你的 OBD 盒子**：将 OBD 盒子插紧在车内方向盘下方的 OBD 接口并通电，点击 App 右上角 **「设置与设备」→「扫描并绑定 BLE OBD 盒子」**，选中你的盒子（如 `vLinker MC-IOS`）后点「保存配置并应用」。
3. **上车自动录，下车直接看**：以后上车着车 3～5 秒自动开始录数，熄火自动存盘并退出省电。下车后可以直接在 App 首页点 **「离线行车档案看板」** 看曲线和实用建议；如果想在电脑大屏看，点 **「本地行程导出」** 把 CSV 发到电脑后，直接拖进浏览器打开的 [`viewer/index.html`](./viewer/index.html)（或使用下方命令行工具）：

```bash
# 零依赖生成中文体检摘要（英文加 --lang en）
python3 tools/analyze_obd.py trip_20261211_120000.csv

# 可选：加 --plot 生成明亮浅色 4 子图 PNG 曲线（需 pip install matplotlib）
python3 tools/analyze_obd.py trip_20261211_120000.csv --plot

# 多趟长期健康趋势分析（跨多趟追踪 12V 电瓶、LTFT 燃油修正、增压与散热变化）
python3 tools/trend_obd.py ./trips --probes-dir ./probes --plot

# 一键将 GitHub OBDb (https://github.com/OBDb) v3 车型 JSON 导入为只读 UDS 扩展通道
python3 tools/import_obdb.py default.json --merge server/data/channels.json
```

### 方式二：搭配私有云全自动上传（可选）

1. **部署零依赖接收服务**（Docker Compose 一键起服，或使用 `server/deploy/obd-blackbox.service`）：

```bash
cd server
cp .env.example .env
# 生成 64 位随机鉴权密钥并写入 .env 中的 OBD_AUTH_TOKEN
python3 -c "import secrets; print(secrets.token_hex(32))"
docker compose up -d
```

2. **配置 HTTPS 反代**：参考 `server/deploy/nginx.conf.example`，在 Nginx/Caddy 中将自定义隐藏路径（例如 `https://your-domain.example.com/your-secret-path/`）反代到 `http://127.0.0.1:8791/`。
   - 安全机制：任何未携带正确 `X-OBD-Token` 的访问或非 GET/POST 探测请求都会收到空白 **HTTP 404**，不暴露服务指纹。
   - 动态扩展 UDS 通道：首次启动会自动在数据目录（Docker 命名卷 `/data` 或 `OBD_DATA_DIR`）生成 `channels.json`，可参考 `server/channels.example.json` 按车型编辑其中的 `uds_channels` 数组（Android 客户端会同步该数组并自动在 CSV 末尾追加只读列）。
3. **在 App 中启用云同步**：进入 App **「设置与设备」**，打开「启用私有云自动上传」，填入 HTTPS 服务器地址与 Token，点击「保存并测试服务器连通性」看到 `HTTP 200` 即大功告成。

### 可选扩展：通用 Webhook 摘要推送与 Home Assistant 联动

服务端内置**零依赖异步 Webhook 摘要出口**，在 `.env` 中配置以下环境变量即可启用（留空时零行为变化；即使下游离线也绝不阻塞手机端 `/upload` 返回 200）：

```env
OBD_WEBHOOK_URL=https://ha.example.com/api/webhook/obd-blackbox-summary
OBD_WEBHOOK_SECRET=your-optional-webhook-secret
OBD_WEBHOOK_TIMEOUT=5
```

- **`trip_uploaded` 事件**（行程 CSV 落盘且包含 ≥2 行有效数据时触发）：推送 `trip_id`、`device`、`rows`、`duration_s`、`peak_boost_bar`、`max_iat_c`、`max_coolant_c`、`max_oil_c`、`median_ltft_pct`、`ign_drops_count`、`alerts` 与 `ok`。
- **`probe_uploaded` 事件**（ECU 摸底 JSON 落盘后触发）：推送 `probe_id`、`device`、`voltage`、`voltage_v`、`dtc_count`、`dtcs`、`ecus`、`alerts` 与 `ok`（低电瓶电压 `< 11.8V` 或存在故障码自动写入 `alerts`）。

通用 **Home Assistant** Webhook 自动化示例（校验 `X-OBD-Webhook-Secret` 并在出现异常时发送手机通知）：

```yaml
alias: OBD 黑匣子行车体检告警
trigger:
  - platform: webhook
    webhook_id: obd-blackbox-summary
    allowed_methods:
      - POST
    local_only: false
condition:
  - condition: template
    value_template: >
      {{ trigger.headers.get('X-OBD-Webhook-Secret') == 'your-optional-webhook-secret'
         and trigger.json.ok == false }}
action:
  - service: notify.mobile_app_your_phone
    data:
      title: "OBD 车况体检提示 ({{ trigger.json.event }})"
      message: >
        设备 {{ trigger.json.device }} 检出异常：{{ trigger.json.alerts | join('；') }}
mode: queued
```

---

## Android 14 / 15 后台与电池白名单设置（重要）

硬件级 BLE 过滤器由蓝牙芯片执行，几乎不耗电，但部分国产或定制 ROM 默认会在锁屏后拦截后台自启，导致上车无法自动唤醒。建议在首次使用时按以下一步放行（App 首页未放行时也会显示一键跳转提醒）：

- **通用步骤（Pixel / AOSP / 三星 One UI）**：点 App 内「电池白名单」按钮 → 允许不受限制（三星路径：`设置 → 应用程序 → OBD BLE Blackbox → 电池 → 不受限制`，并在`设备维护 → 电池 → 后台使用限制`中确保未被加入深度休眠）。
- **小米 HyperOS / MIUI**：`应用信息 → 省电策略 → 无限制`，并开启「自启动」。
- **华为 HarmonyOS / 荣耀 MagicOS**：`应用启动管理 → 关闭自动管理 → 手动开启允许自启动与允许后台活动`。
- **OPPO ColorOS / vivo OriginOS**：开启「允许后台高耗电 / 允许完全后台行为」与「自启动」。

> 说明：授予电池白名单仅为了允许蓝牙芯片在检测到盒子广播的瞬间拉起服务；离车后服务会自动 `stopSelf()` 完全退出，日常待机不会增加额外耗电。

---

## 桌面端纯只读摸底工具（macOS / Linux / Windows）

电脑直接通过蓝牙抓取发动机 ECU (`7E0`) 与变速箱 TCU (`7E1`) 备件号、软件版本、ODX 字典名、刷写计数、故障码与全量 Mode 01 位图：

```bash
pip install bleak
# 仅扫描周围 BLE OBD 适配器
python3 tools/ble_probe.py --scan-only

# 连接并输出 JSON + Markdown 报告（加 --mask-vin 可自动隐藏车架号后 6 位）
python3 tools/ble_probe.py --mask-vin
```

---

## 免 Android Studio / 免 Gradle 极速本地编译（约 2 秒）

只需 JDK 17 与 Android SDK（`platforms;android-34`、`build-tools;34.0.0`）：

```bash
# 运行纯 Java 协议与只读安全围栏单元测试
bash scripts/run_java_tests.sh

# 运行 Python 协议、服务端闭环与分析器单元测试
python3 -m unittest discover -s tests/python -v

# 2 秒编译并自动生成临时 Debug 签名 APK + 验签
bash scripts/build_apk.sh

# 如需 Release 签名（密钥仅通过环境变量传入，绝不入库）
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASS=xxx KEY_ALIAS=xxx bash scripts/build_apk.sh
```

---

## 仓库目录结构

```text
obd-ble-blackbox/
├── android/                         # 纯原生轻量 Java Android 黑匣子源码与 Manifest
│   ├── AndroidManifest.xml
│   └── src/io/github/a78c7/obdblackbox/
│       ├── ReadOnlyGuard.java       # 协议级 100% 纯只读白名单硬拦截器
│       ├── ObdProtocol.java         # 11/29-bit ISO-TP、7F xx 78 跳过、国六B 扩展 PID 与加速提频调度
│       ├── ConfigValidator.java     # MAC / HTTPS / 防路径穿越纯 Java 校验器
│       ├── AppConfig.java           # 运行期配置中心（纯本地模式 / 私有云自由切换）
│       ├── ElmTransport.java        # BLE GATT (18F0/FFF0/NUS) + 经典 SPP 双模传输层
│       ├── BleWakeManager.java      # 硬件级 BLE PendingIntent 零耗电过滤唤醒与防抖冷却
│       ├── BleFoundReceiver.java    # 内部非导出 (exported=false) 硬件 BLE 命中回调接收器
│       ├── BootAndBtReceiver.java   # 开机 / 蓝牙事件 / 已绑定 SPP 兜底唤醒入口
│       ├── ObdBlackboxService.java  # 事件驱动录数与熄火归零耗电后台服务
│       ├── Uploader.java            # 私有云 HTTPS 同步与 channels.json 动态拉取
│       ├── UploadRetryJobService.java # 断网恢复自动补传 JobScheduler
│       ├── TripExportProvider.java  # 零依赖 CSV/JSON 系统分享 ContentProvider
│       ├── MainActivity.java        # 明亮浅色实时仪表看板与本地行程导出
│       └── SettingsActivity.java    # 扫描绑定适配器、云同步与提频策略设置页
├── server/                          # 零第三方依赖私有云接收端与部署模板
│   ├── server.py
│   ├── .env.example
│   ├── channels.example.json
│   ├── Dockerfile
│   ├── docker-compose.yml
│   └── deploy/
│       ├── obd-blackbox.service
│       └── nginx.conf.example
├── tools/                           # 体检分析、多趟趋势、OBDb 导入与桌面 BLE 探测工具
│   ├── obd_common.py
│   ├── analyze_obd.py
│   ├── trend_obd.py
│   ├── import_obdb.py
│   ├── ble_probe.py
│   └── requirements.txt
├── docs/                            # 合成数据生成的浅色体检曲线示例图
│   ├── sample-telemetry-zh.png
│   └── sample-telemetry-en.png
├── scripts/                         # 免 Gradle 构建、测试与敏感信息正则审计脚本
│   ├── build_apk.sh
│   ├── run_java_tests.sh
│   └── audit_secrets.py
├── tests/                           # Java + Python 全链路单元测试
│   ├── java/ObdProtocolTest.java
│   └── python/test_all.py
└── .github/workflows/ci.yml         # 自动单测、脱敏审计与 APK 打包 CI
```

## 开源协议

本项目基于 [MIT License](./LICENSE) 开源。请在安全合法的道路环境下测试与使用，行驶过程中切勿操作手机。
