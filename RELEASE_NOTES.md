# 版本更新说明 (Release Notes)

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
