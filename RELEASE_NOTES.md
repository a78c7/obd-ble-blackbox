# 版本更新说明 (Release Notes)

## v1.1.0（2026-12-11）— 高频批查、多趟趋势与全球双语升级

### 车主速览

- **采样率翻倍更顺滑（多 PID 合包自动提速）**：上车自动试探车辆是否支持单次请求打包读取多路数据，支持的现代车型采样率提升 **2～4 倍**，老车自动无感退回兼容模式。
- **纯本地也能在手机上看「上趟行程速览」**：下车封存后，手机首页直接显示上趟耗时、最高转速、峰值增压、水温、进气温与电瓶电压，不用每次都导到电脑。
- **跨周/跨月长期健康趋势工具**：新增 `tools/trend_obd.py`，把几十趟记录放在一起自动画出 **12V 电瓶衰减、长期燃油修正漂移、不同油品下的增压与退点火对比**。
- **一键复用 GitHub `OBDb` 社区车型信号库**：新增 `tools/import_obdb.py`，支持把社区维护的数百款车型只读 UDS 信号（含变速箱/电池 BMS 等多控制单元）一键导入 `channels.json`。
- **年检排放就绪 + 故障冻结帧 + App 自动中英双语**：桌面摸底新增年检排放就绪状态（Mode `01 01`）与故障瞬间冻结帧（Mode `02`）；Android App 原生跟随系统语言自动切换中/英文。

<details>
<summary>底层技术细节（v1.1.0 点击展开）</summary>

- **协议层与 Android 客户端 (`v1.1.0`, `versionCode=2`)**：
  - `ObdProtocol.java` 新增 `partitionBatchablePids` / `buildMultiMode01Command` / `parseMultiMode01`（固定长度标准 PID 每包最多 6 路，可变长国六 B 扩展 PID `>= 0x60` 保持单查防截断），`ObdBlackboxService.java` 连车自动探测并启用批量轮询，不兼容 ECU 静默回退单查。
  - 扩展 `UdsChannel` 支持可选 `tx`/`rx` 控制单元帧头路由及 `byte_offset`/`byte_len`（默认回退 `7E0/7E8` 100% 向后兼容），轮询时缓存 `ATSH`/`ATCRA` 切换并在结束后自动复位。
  - 新增原生 `android/res/values/strings.xml` 与 `values-zh/strings.xml`，`scripts/build_apk.sh` 增加 `aapt2 compile --dir` 支持（仍保持零 Gradle 约 2 秒编译）；`MainActivity` 新增 `AppConfig` 持久化的「上趟行程速览」卡片。
- **桌面工具套件 (`tools/`)**：
  - 新增零依赖 `tools/import_obdb.py`（仅提取只读 UDS `0x22` 字节对齐信号并自动推导 `rx` 帧头）。
  - 新增 `tools/trend_obd.py`（纯标准库多趟趋势 Markdown + 可选明亮浅色 4 子图趋势 PNG）。
  - `obd_common.py` 与 `ble_probe.py` 新增 Mode `01 01`（MIL 故障灯与排放监测就绪状态）及存在 DTC 时的 Mode `02` 冻结帧只读抓取。

</details>

---

## v1.0.0（2026-12-11）— 开源初版发布

### 车主速览

- **零耗电守株待兔，上车自动录数**：装好 App 并扫描绑定你的 BLE OBD 盒子（如 Vgate vLinker MC+）后，日常下车 App 会彻底退出、不留常驻通知也不拖累续航；下次上车着车 3～5 秒自动唤醒开录，完全不依赖车机蓝牙。
- **不搭服务器也能直接用（纯本地模式）**：默认零配置即可在手机本机自动记录每次行程的 CSV 文件，主界面点一下「本地行程导出」即可通过微信/文件/邮件一键发到电脑看体检报告与浅色曲线图。
- **支持自由配置私有云**：有自己的服务器或 NAS 时，在设置页填上自己的 HTTPS 地址与密钥即可开启熄火自动上传、地库断网出库自动补传，以及服务端动态下发更多 UDS 扩展通道。
- **新旧车型通吃 + 大油门自动提频**：完整兼容国六 B / 欧六现代涡轮车型的扩展标准指标（实际/目标增压、中冷后进气温、排温、宽域空燃比、高压油轨压、输出扭矩），在深踩油门或正增压加速时自动聚焦核心通道提升采样率。
- **可选通用 Webhook 自动通知**：私有云接收端新增零依赖异步 Webhook 摘要出口，停车上传后可自动把增压峰值、水温/油温/进气温、燃油修正与故障码摘要推送给 Home Assistant、n8n 或自定义通知网关。
- **100% 纯只读更安心**：从底层代码硬性拦截所有写入、清故障码、复位与刷写指令，绝不改写原车 ECU。

<details>
<summary>底层技术细节与验证清单（点击展开）</summary>

- **Android 原生客户端 (`io.github.a78c7.obdblackbox`)**：
  - 纯 Java 11（`minSdk 26` / `targetSdk 34`），零 Gradle、零第三方依赖，采用 `aapt2 + javac + d8 + zipalign + apksigner` 命令行极速编译。
  - 新增 `ReadOnlyGuard.java` 协议级只读白名单（含 CR/LF 注入拦截与严格 AT/ST 正则，彻底封杀 `STPX`/`ATSD`）与 `AppConfig.java` / `SettingsActivity.java` 运行期通用配置，彻底移除编译期硬编码 MAC/URL/Token。
  - 独立非导出 `BleFoundReceiver.java` (`exported=false`) 承接硬件级 BLE 唤醒回调，配合 90 秒冷却退避、早唤醒未点火延迟重探全量位图与熄火主动断连释放适配器休眠。
  - 新增 `TripExportProvider.java` 零依赖 `ContentProvider`（支持 `ClipData` 授权），实现纯本地模式免存储权限安全分享 `trips/*.csv` 与 `probes/*.json`。
  - `ObdProtocol.java` 支持 11-bit (`7E8`) 与 29-bit (`18DAF110`) CAN ISO-TP 单/多帧重组、自动跳过 UDS NRC `7F xx 78` Response Pending 帧、完整解码 `0x34`/`0x3C`/`0x62+0x63`/`0x68`/`0x6D`/`0x70`/`0x77`/`0x78`/`0x87` 等扩展 PID，并对 `>= 0x60` 多帧扩展 PID 禁用单帧截断后缀；实现基于位图去重与高负荷/正增压 `Burst Mode` 采样优化。
  - `ElmTransport.java` 支持 `18F0/2AF0/2AF1`、`FFF0/FFF1/FFF2`、`Nordic UART`、`Microchip/STN` 与动态特征回退，以及经典蓝牙 SPP 双模回退。
- **零依赖私有云接收服务端 (`server/`)**：
  - 纯 Python 3 标准库实现 `/health`、`/config`、`/upload`、`/probe`，鉴权失败或非法路径统一返回空响应体 `HTTP 404`；配套 `.env.example`、`Dockerfile`、`docker-compose.yml`（命名卷）、systemd unit 与 Nginx HTTPS 反代配置示例。
  - 支持可选 `OBD_WEBHOOK_URL` / `OBD_WEBHOOK_SECRET` / `OBD_WEBHOOK_TIMEOUT`，在后台守护线程异步推送 `trip_uploaded` 与 `probe_uploaded` 健康体检 JSON 摘要，不阻塞手机端上传响应。
- **体检分析与桌面探测套件 (`tools/`)**：
  - `analyze_obd.py` 支持零依赖中/英 Markdown 体检摘要（含燃油修正、进气温升、增压峰值、排温、高负荷退点火检测）与可选 `matplotlib` 明亮浅色 4 子图 PNG 曲线输出。
  - `ble_probe.py` 基于 `bleak` 实现跨平台纯只读 ECU/TCU UDS 身份证、ODX 字典名、刷写计数、故障码与 Mode 01 位图摸底，支持 `--mask-vin` 脱敏。
- **自动化测试与安全门禁**：
  - 配备零依赖 Java 协议单元测试、Python 全链路单元测试（含服务端真实 HTTP 404/200 闭环与浅色绘图验证）、全仓敏感信息正则审计脚本 `scripts/audit_secrets.py` 与 GitHub Actions CI 工作流。

</details>
