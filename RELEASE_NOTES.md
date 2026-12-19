# 版本更新说明 (Release Notes)

## v1.3.2（2026-12-19）— 静态/发电中电压口径分离、等待点火协议交替试探、RFCOMM 防串包与自适应应用图标

### 车主速览

- **修正 12V 静态电瓶与着车发电电压混算误判**：
  - 此前若早期摸底测到低于 `12.0V` 的静态电压，而后续摸底是在着车发电中（`≥ 13.4V`，如 `15.1V`）采集的，看板会误把电瓶标成「已恢复」，或把发电电压混进电瓶建议。
  - 现在严格只用 **`< 13.4V`** 的静态摸底参与低电压与恢复判定；仅有着车读数时明确提示「暂跳过电瓶健康度判定」，并在趋势图中区分 **蓝线静态（`< 13.4V`）** 与 **绿点发电中（`≥ 13.4V`）**。
- **优化未着车等待点火时的协议试探（更快、更稳检出着车）**：
  - 避免连接时 ECU 尚未上电导致滞留在慢速全协议 `ATSP0` 并被 `650 ms` 短超时截断而漏检着车；现在前 3 拍用 `ATSP6`（`1000 ms`）快速试探，第 4 拍交替用 `ATSP0`（`2500 ms`）兼容 29-bit 及老协议车型。
- **加固经典蓝牙 RFCOMM 防串包**：
  - 若上一条命令超时未收到 `>` 提示符，下一条发送前先执行 `drainLateResponse(120)` 排空迟到残留字节，防止回复错位（对齐 BLE 通道稳定性）。
- **新增简洁明亮的自适应应用图标（`ic_launcher`）**：Android 桌面图标不再是系统默认机器人。
- **升级提示**：`obd-ble-blackbox-v1.3.2-release.apk` 保持固定 Release 签名，从 `v1.2.1`/`v1.3.0`/`v1.3.1` 直接覆盖安装不丢配置。

<details>
<summary>底层技术细节（v1.3.2 点击展开）</summary>

- **看板电瓶口径修复 (`viewer/index.html`)**：
  - `buildPeriodReport`、`buildAdvice`、`buildVitals` 与 `aggregateChartBuckets` 均按 `< 13.4V`（静态）与 `>= 13.4V`（发电中）严格分离；`drawCanvasChart` 新增 `noLine` 散点绘制以区分发电中采样点。
- **Android 协议与传输加固**：
  - `ObdProtocol.java` 新增 `IdleProbePlan` 与 `selectIdleProbePlan(idleCycle)`；`ObdBlackboxService.java` 在未发现 ECU 时切回 `ATSP6` 并在等待点火轮询中交替执行快/全协议试探。
  - `ElmTransport.java` `RfcommTransport` 新增 `needsRxDrain` 与 `drainLateResponse(120)`。
  - 新增 `android/res/mipmap-anydpi-v26/ic_launcher.xml` 与 `drawable/ic_launcher_{background,foreground}.xml` 并挂载至 `AndroidManifest.xml`（`versionCode=7`, `versionName=1.3.2`）。
- **测试覆盖**：新增 Java `testIdleProbePlan()` 与 Node `PURE_CORE` 静态/发电电压分离断言。

</details>

---

## v1.3.1（2026-12-19）— 三端真按需省内存、养车账本备份恢复与安卓一键打包导出 `.zip`

### 车主速览

- **三端全部改为「只留摘要、点开详情才读完整波形」**：
  - 此前仅私有云 `/ui` 实现了按需拉取；本版把 **Android 离线看板**（60 趟）与 **电脑浏览器拖文件夹模式** 也全部改为算完摘要即释放逐行 `rows`，仅在点进某趟「行程详情」时按需加载（切换其他趟自动回收上一趟），低配手机或一次拖入上百份 CSV 依然流畅省内存。
- **「保养倒计时 & 养车记录本」支持纯本地备份导出 / 恢复**：
  - 在「趋势 & 养车」的保养卡片右上角新增 **「导出备份 / 导入恢复」**（零后端、纯本机 `care_backup v1` JSON 格式），换浏览器/换手机/清缓存前一键备份；导入前严格校验格式、日期与字段长度，并提供 **「合并导入（保留较新）」** / **「覆盖导入」** 二选一预览；Android 内置离线看板自动降级为复制/粘贴 JSON 面板，全程不申请额外存储权限。
- **Android App 新增「一键打包导出全部 (`.zip`)」**：
  - 首页点 **「本地行程导出」** 第一项即可在后台流式把全部 `trips/*.csv` 与 `probes/*.json`（自动跳过内部 `.synced` 标记）打成一个 `.zip` 并调起系统分享，方便纯本地模式超 60 趟留档或换机搬家。
- **升级提示**：服务端 `git pull` 后在 `server/` 执行 `docker compose up -d --build` 生效；手机端 `obd-ble-blackbox-v1.3.1-release.apk` 保持固定 Release 签名，可从 `v1.2.1`/`v1.3.0` 直接覆盖升级不丢配置。

<details>
<summary>底层技术细节（v1.3.1 点击展开）</summary>

- **三端懒加载与内存回收 (`viewer/index.html`)**：
  - `loadFromAndroid()` 与 `ingestFiles()` 算完摘要立即置 `rows: null, summaryOnly: true`（桌面模式维护 `localFileHandles` 句柄表），`ensureTripLoaded()` 统一承接 `server` / `android` / `local` 三端按需加载，并在载入新趟后调用 `dehydrateOtherTrips()` 自动释放非当前趟 `rows`。
- **养车账本备份与严格校验 (`viewer/index.html`)**：
  - 新增纯函数 `isValidIsoDateStr`、`buildCareBackup`、`validateAndMergeCareBackup`（强制 `app="obd-ble-blackbox"` / `type="care_backup"` / `version=1`、512 KB 上限、保养 ID 白名单、真实日历日期校验、字符串截断与 500 条记录上限，合并去重保留较新保养节点），并通过 Node `PURE_CORE` 单测实跑。
- **Android 归档分享安全隔离 (`ConfigValidator.java` / `TripExportProvider.java` / `MainActivity.java`)**：
  - 新增 `ConfigValidator.isSafeArchiveFileName()` 严格区分 `.zip`（仅限 `cache/exports/`）与 `.csv`/`.json`（仅限 `files/trips/`、`files/probes/`）；
  - `MainActivity.exportAllAsZip()` 在后台线程使用纯 JDK `ZipOutputStream` + 16 KB 缓冲流式写临时包后原子改名、自动清理 1 小时前历史压缩包，并通过 `TripExportProvider`（`application/zip` + `ClipData` + `FLAG_GRANT_READ_URI_PERMISSION`）安全分享。
- **测试覆盖**：新增 Java `ConfigValidator.isSafeArchiveFileName()` 断言、Node `PURE_CORE` 备份校验/合并/覆盖测试，以及三端懒加载与 ZIP 导出安全接线校验。

</details>

---

## v1.3.0（2026-12-19）— 多趟时间/里程区间聚合、共性问题报告与服务端摘要缓存

### 车主速览

- **「趋势 & 养车」升级为真正的多趟区间分析工作台（三端同步）**：
  - **放开旧版 25 趟硬上限**：服务端新增轻量摘要缓存接口 `/api/ui/summary`（严格沿用 `X-OBD-Token` 鉴权，未授权静默 404），登录 `/ui` 仅传几十 KB 摘要、毫秒级出图；点进某趟「行程详情」时才按需读取完整 CSV 波形（避免攒了上百趟打开网页卡死）。
  - **按时间 & 按里程双轨筛选**：顶栏支持 **`近 1 天 / 近 7 天 / 近 30 天 / 全部 / 自定义日期`** 与 **`近 500 km / 近 1,000 km / 近 5,000 km / 自定义里程段`**；有 ECU 表显里程或手填校准时走表显里程区间，没有时自动按 `speed_kmh` 积分估算单趟里程并明确标注来源（默认 `近 30 天`，若无记录自动兜底 `全部`，且筛选仅作用于本页，不把「行程详情」筛成空白）。
  - **去重「共性问题表」+ 恢复状态识别**：按问题类型汇总出现频次与占比（退点火/爆震、LTFT 偏离、12V 静态电瓶、水温/机油温/进气温、GPF 碳载、真实打滑/ESP 及**具体故障码 DTC**），自动区分 **`持续 / 偶发 / 已恢复`**，样本不足 3 趟诚实提示，未上报传感器明确写「已跳过」；一键直跳「最差那趟」波形，支持 **「复制 Markdown 报告」** 方便留档或贴给 AI 追问。
  - **趋势图智能聚合 & 养车记录联动**：趟数增多时自动切换 `逐趟 / 按日 / 按周` 聚合防堆叠；区间内的加油/保养记录直接显示在汇总区并标记在趋势图上，方便对比换油/换标号前后变化。
- **修复前端故障码解析遗漏**：补齐 `viewer/index.html` 对 `obd_dtcs`、`uds_dtcs` 与 `uds_active_dtc_raw` 的完整解码，并保留具体故障码号用于共性统计。
- **升级提示**：服务端 `git pull` 后在 `server/` 执行 `docker compose up -d --build` 即可生效；手机端 `obd-ble-blackbox-v1.3.0-release.apk` 使用固定 Release 签名，从 `v1.2.1-release.apk` 可直接原地覆盖升级不丢配置。

<details>
<summary>底层技术细节（v1.3.0 点击展开）</summary>

- **零依赖私有云服务端 (`server/server.py` `v1.3.0`)**：
  - 新增受 `X-OBD-Token` 严格保护的 `GET /api/ui/summary`（上限 2,000 趟 / 2,000 份摸底，返回 `schema_v=1`、`trips_total`、`probes_total`、`truncated`），保持 Docker 单目录独立构建（零依赖 `tools/`），100% 兼容旧 `/api/ui/files`、`/api/ui/trip/<name>`、`/api/ui/probe/<name>`。
  - 磁盘增量索引缓存 `data/.ui_index.json` 按 `(filename, size, mtime_ns)` 复用并由原子 `os.replace` 写入；`/upload`（含 `append`）与 `/probe` 主动淘汰对应缓存键防止粗时钟陈旧摘要；损坏/表头 CSV 缓存为 `null` 防重复解析并自动裁剪已删文件。
  - 服务端摘要引擎与前端严格对齐：包含梯形车速积分 `distance_km`（过滤 `> 5s` 断档）、阿克曼转弯补偿打滑、多缸 `kr1..6` + `timing_deg` 回退、`0-100`/`60-120`/`100-160` 加速、以及 `boost_target_bar` / `odometer_km` / 去重 `dtcs`。
- **单文件三端看板 (`viewer/index.html`) & Android 客户端 (`v1.3.0`, `versionCode=5`)**：
  - 将时间本地化解析、DTC 解码、`distance_km` 积分、里程双轨锚定、区间过滤、复发分级、趋势分桶与 Markdown 生成抽离为纯函数区（`PURE_CORE_START..END`），零 DOM 依赖便于 Node 直测；
  - `loadFromServer()` 改走 `/api/ui/summary` 懒加载，`ensureTripLoaded()` 在点击详情时按需抓取原始 CSV 并回填缓存；Android 离线模式读取上限同步对齐至 `60` 条（匹配 `DashboardActivity.java`）；
  - 全链路中英双语 + 剪贴板降级兜底（兼容 `file://` 与 Android WebView）。
- **测试覆盖 (`tests/python/test_all.py`)**：
  - 新增 30+ 趟放开上限、鉴权 404、磁盘缓存命中与追加/覆盖失效、坏文件剔除、双端字段口径一致性，以及通过 `node` 直跑 `viewer/index.html` 全脚本语法校验与 `PURE_CORE` 边界单元测试。

</details>

---

## v1.2.1（2026-12-18）— 固定正式版签名（支持后续覆盖升级）& 自动启停防误断

### 车主速览

- **正式启用固定 Release 签名包（`obd-ble-blackbox-v1.2.1-release.apk`）**：
  - 此前 `v1.0.0`～`v1.2.0` 的 `-debug.apk` 每次构建都会临时生成随机调试签名，导致跨版本覆盖安装时系统提示签名不一致。
  - 从本版本起，Release 页面提供**永久固定签名**的 **`-release.apk`**；**仅从旧 `-debug.apk` 切换过来时需要最后卸载重装一次**（记得先导出未上传 CSV 并记下服务器地址与 `OBD_AUTH_TOKEN`），之后所有新版本均可直接原地覆盖升级，不再丢失配置和本地记录。
- **修复「自动启停等红灯」误判熄火断连**：
  - 修复此前转速归零满 15 秒即封存断开蓝牙、并进入 90 秒冷却导致等红灯复燃不续录的问题。
  - 现在区分两种工况：
    - **自动启停等红灯（ECU 仍在线但转速为 0）**：最长保持连接 **180 秒（3 分钟）**，红灯松刹车着车后无缝续录同一趟行程，不切碎记录也不触发冷却；同时兼容轻混/混动滑行（车速 `> 2 km/h` 时即使转速为 0 也照常持续记录）。
    - **真正熄火离车（ECU 断电无响应）**：保持 **15 秒**快速封存行程、上传数据并断开蓝牙退出省电（即使刚经历自动启停，一旦挂 P 挡熄火断电同样 15 秒内迅速收口推送）。

<details>
<summary>底层技术细节（v1.2.1 点击展开）</summary>

- **Android 原生客户端 (`v1.2.1`, `versionCode=4`)**：
  - `ObdProtocol.java` 新增 `ENGINE_OFF_ECU_SILENT_SEAL_MS`（15s）、`ENGINE_OFF_AUTO_STOP_SEAL_MS`（180s）、`isTripActive(rpm, speedKmh)` 与 `evaluateTripStop(...)` 状态机。
  - `ObdBlackboxService.java` 接入双计时器（`ecuOfflineSinceMs` / `zeroRpmSinceMs`），自动启停等待期间将通知栏切换为中英双语暂停提示（`notif_auto_stop_fmt`）并降为 1s 低频守望，复燃即刻无缝续写同一 CSV。
- **CI 发布与测试**：
  - 仓库正式配置持久化 RSA-4096 Release 签名密钥，GitHub Actions 自动产出并 `apksigner verify` 严格验签 `obd-ble-blackbox-v1.2.1-release.apk`。
  - `tests/java/ObdProtocolTest.java` 新增 12 项自动启停、混动滑行、ECU 断电快封及启停转熄火边界单元测试。

</details>

---

## v1.2.0（2026-12-18）— 离线双语行车档案看板、实用体检建议与全链路稳态加固

### 车主速览

- **零配置交互式「行车档案看板」，一份页面通吃三端（100% 本地隐私、零第三方依赖）**：
  - **手机 App 内置直看**：首页新增 **「离线行车档案看板」** 入口，下车后直接点开即可离线浏览全部本机行程曲线、核心体征绿带标尺与多趟趋势，不开局域网端口、退出即销毁、日常保持零耗电（整包 APK 仅约 **104 KB**）。
  - **电脑浏览器大屏直看**：仓库新增单文件 [`viewer/index.html`](./viewer/index.html)，通过微信/隔空把 CSV 传到电脑后直接拖进网页即可 100% 本机解析，绝不上传任何服务器（自带合成示例行程按钮，打开即预览）。
  - **私有云同步复用**：`server/server.py` 自动在 `/ui` 挂载同一套页面，所有数据接口 `/api/ui/*` 依然严格要求 `X-OBD-Token`（未鉴权静默返回 `HTTP 404`）。
- **新增「实用建议 & 通用养车倒计时」**：
  - 自动把常见异常（爆震退点火 / 退火、12V 电瓶低电压、LTFT 油修偏离、水温/机油温/进气温过高、GPF 碳载偏高、真实打滑/ESP 介入与活跃 DTC）翻译成 **「简短专业术语 + 大白话原因和建议」**，全绿项自动隐藏不打扰。
  - 新增通用本地养车倒计时（机油机滤、火花塞、刹车油、空气/空调滤芯、轮胎、变速箱/差速器油），数据全存用户本机浏览器 `localStorage`，零预置个人数据，支持一键点「刚换过」重算。
- **物理修正四轮打滑判定**：剔除低速大角度转弯时的正常阿克曼左右轮速差，仅报真实单轮空转、轴间打滑或 ESP 减扭介入。
- **App 唤醒与传输全链路稳态加固**：
  - 修复 BLE 传输超时/缓冲竞态与主线程卡顿风险，支持多段只读采样与更稳健的后台重连/离线队列补传；
  - 强化服务端 Webhook 有界队列与生僻 HTTP 方法（`TRACE`/`PROPFIND` 等）静默 404 防护。

<details>
<summary>底层技术细节（v1.2.0 点击展开）</summary>

- **零依赖单文件离线看板 (`viewer/index.html`)**：
  - 纯原生 HTML/CSS/Canvas/SVG（中英双语自适应），无任何外部 CDN 或第三方库；内置 CSV/JSON 解析器、阿克曼转向几何补偿打滑检测（`|(FL-FR)-(RL-RR)|` + 超额前后轴差）、多缸/高负荷退点火识别、`0-100`/`60-120`/`100-160` 线性插值加速计时、高清 HiDPI 交互折线与十字游标 HUD。
- **Android 原生客户端 (`v1.2.0`, `versionCode=3`)**：
  - 新增 `DashboardActivity.java`（加固 `WebView`：`setAllowFileAccess(false)` / `setAllowContentAccess(false)`、屏蔽外链跳转、仅通过严格文件名白名单只读 `@JavascriptInterface` 读取本应用 `trips/*.csv` 与 `probes/*.json`）；`scripts/build_apk.sh` 构建期自动将 `viewer/index.html` 打包为 `assets/viewer.html`（零仓内重复文件）。
  - 加固 `ElmTransport.java`、`ObdBlackboxService.java`、`ObdProtocol.java`、`Uploader.java`、`BootAndBtReceiver.java`、`MainActivity.java` 与 `SettingsActivity.java` 的连接稳定性、采样调度、字符串本地化与只读防护。
- **零依赖私有云服务端 (`server/server.py` `v1.2.0`)**：
  - 新增 `GET /ui`（可通过 `OBD_ENABLE_UI=0` 或 `--disable-ui` 关闭）及严格鉴权只读接口 `GET /api/ui/files`、`GET /api/ui/trip/<name>`、`GET /api/ui/probe/<name>`（严格正则文件名校验 + 目录边界校验防路径穿越）。
  - 升级 `server/Dockerfile` 与 `server/docker-compose.yml`（构建期同步打包 `viewer/index.html`）；Webhook 改用有界单工作线程队列防并发峰值。
- **测试与安全审计**：
  - 全部 121 项 Java 协议与只读安全断言、11 组 Python 全链路单测（含 `/ui` 与 `/api/ui/*` 404/200/路径穿越防护）及 `scripts/audit_secrets.py` 全仓+历史 0 命中敏感审计全部通过。

</details>

---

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
