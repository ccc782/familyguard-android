# FamilyGuard（家庭守护）Android

基于开源防盗项目 Veto 二次开发的家庭互助防盗与紧急找回 Android 应用（包名 `com.neubofy.veto`），去除了 Google GMS / Firebase 依赖，全部功能打包在同一个 APK 中。支持中文界面。

## 主要功能

- **第一步：九大类权限管理（全部用户手动授权）**
  - 从主界面进入九大类权限中心，逐项展示无障碍服务、运行时、电池优化、设备管理员（可选 DO 指引）、勿扰、悬浮窗、精确闹钟、厂商自启动与小米后台弹出界面权限；
  - 仅弹出系统原生授权框或跳转系统设置页，由用户本人手动开启；App 只做实时检测、分版本分阶段引导与返回刷新，**不代点授权按钮、不静默授予权限**；
  - 第 8/9 类厂商自启动与后台弹出界面无公开查询 API，采用带确认时间的手动确认机制（不冒充系统实时状态）；
  - 使用开源 **ZXing Android Embedded** 提供原生扫一扫。
- **第二步：建家庭 / 进家庭房间**
  - 支持「建家庭房间（口令）」与「进家庭房间（输入同一口令）」，自动核对局域网邻近、蓝牙链路、口令与设备唯一短编号（Ed25519 签名互绑），无需扫码或粘贴长邀请码；
  - 支持设置家人称谓（爸爸/妈妈/爷爷/奶奶/哥哥/姐姐/弟弟/妹妹）显示在成员列表与地图中；
  - 同 Wi-Fi UDP 广播自动发现一键连接，保留二维码邀请与邀请码粘贴方式。
- **全家实时位置总地图与持续追踪**
  - 高德 JS API 2.0（WebView 内嵌，**无需安装高德地图 App**），用户自己在 App 内填写 Web 端 JS API Key 与安全密钥，自动同步给家庭成员；未填 Key 时内置 Canvas 点位分布兜底；
  - 原生 GPS/网络定位（WGS-84）自动转 GCJ-02 纠偏；支持持续静默追踪位置回传与轨迹绘制。
- **防拆锁机与黄金一小时取证**
  - 「挂失锁机」下发（lock 指令强制 120 秒有效 TTL）：黑底红标通报页 + 家庭联系方式；解锁采用本机专用恢复密码申请 + 家人远程审批解锁（或白名单家人直接签名远程解锁），本机无「一键自解锁」；锁机期间默认静默追踪不拉警报，最大音量警报独立开关；
  - 取证：前置 + 后置双摄拍照（防首帧黑图预热与亮度检测）、防静音录音（多音源自动切换）、定位与公网 IP 更新；
  - 证据加密打包「单人发起、全家广播」互备补拉，也可配置自定义服务器接收 AES 加密备份；
  - 成员之间权限平级，指令采用 Ed25519 签名信封（带 TTL 与 nonce 防重放）。

## 技术栈与适配

- 语言：**Kotlin**（界面为原生 Android View 代码构建，地图页含少量 JS/HTML）；辅助脚本为 Python。
- 构建：Gradle 8.14.3 / AGP 8.13.2 / JDK 17。
- 系统适配：`minSdk 24`（**Android 7.0 起**）到 Android 17（targetSdk / compileSdk 36）。
- 去 GMS：不依赖 Google Play 服务或 Firebase，定位使用 Android 原生 `LocationManager`。
- 开源组件：CameraX（相机）、ZXing Android Embedded（扫码）、NanoHTTPD（局域网 HTTP）、EdDSA（Ed25519 签名）、Kotlin Coroutines。

## 编译与运行

### 方式一：Android Studio
1. 用 Android Studio `File -> Open` 打开本仓库根目录（含 `settings.gradle`）。
2. 复制 `local.properties.example` 为 `local.properties`，填入本机 `sdk.dir` 和签名 keystore 路径/密码/别名（见下方「签名说明」）。
3. 运行 `testDebugUnitTest` 与 `assembleRelease`（或 `assembleDebug`）。

### 方式二：命令行
```bash
gradle.bat testDebugUnitTest assembleRelease assembleDebug
```
编译产物位于 `app/build/outputs/apk/`。

### 签名说明（公网仓库不附带私钥）
出于安全考虑，公开仓库**不包含** `.jks` 私钥文件和 `local.properties` 密码。如需使用自己证书编译：
1. 自行用 `keytool` 生成一个 JKS 证书；
2. 在 `local.properties` 中配置 `keystore.file`、`keystore.password`、`key.alias`、`key.password`。
**重要**：多台家庭成员手机之间覆盖升级必须使用同一个证书签名。

### 进阶权限（可选）
- **设备管理员（Device Admin）**：通过系统激活确认页由用户手动激活（或装机脚本 `dpm` 授权）。
- **Device Owner（DO）**：可在无账号/无多用户占用设备上通过 `dpm set-device-owner` 激活，启用更强防卸载、免弹窗授运行时权限与锁机隔离策略。锁机态解绑用户限制（如锁屏超时）已在解锁时自动恢复。

## 目录结构

```
app/src/main/java/com/neubofy/veto/
├── family/
│   ├── a11y/        # 无障碍权限队列、规则与安全拦截
│   ├── core/        # 加密协议、白名单存储、HTTP 引擎、取证中枢、坐标纠偏
│   ├── lock/        # 锁机控制器与警报服务
│   ├── capture/     # CameraX 双摄与防静音录音
│   ├── triggers/    # 异常触发器（错密码/换卡/网络变化等）
│   ├── track/       # 持续静默追踪管理
│   ├── pair/        # 面对面口令房间与蓝牙互核
│   ├── net/         # 局域网广播发现与 HTTP 客户端
│   ├── ui/          # 主界面、锁机页、扫一扫、总地图
│   └── service/     # 前台守护服务
```

## 公网中继部署与恢复密码远程审批（Phase 3）

- **中继服务端部署**：位于 `relay-server/`，Python 3.10+ 零第三方依赖。复制 `config.example.json` 为 `relay_config.json` 并填入强随机 token；公网 VPS 用 Nginx 终结 HTTPS 转发或直接证书运行（详见 `relay-server/启动说明.txt`）。手机在「设置体检 → 直连网络 → 公网中继」填写 URL、令牌、可选证书 SHA-256 pin 与允许的联调 HTTP 开关后保存测试。跨 Wi-Fi/移动数据靠手机主动出站 HTTPS/WSS 轮询，局域网直连优先且始终保留。
- **中继零知识转发**：中继服务端只盲转发 AES-256-GCM 密文（密钥由家庭 `mediaKey` 经 HKDF/HMAC 派生），不接触私钥、恢复密码、明文 action 或证据文件；采用 at-least-once + ACK 投递，客户端收到消息、点击按钮或网络恢复时立即唤醒，断线退避 `2s→4s→…→60s`（带抖动）。中继只负责送达加密信封，仍须本机 Ed25519 验签、白名单与持久防重放认领通过后才执行。
- **恢复密码流程**：每台手机在设置中单独设置**本机专用恢复密码**（8～64 位，PBKDF2 120,000 次，仅存本机 DP 且**永不同步、永不出机**）。锁机页输入正确密码不会自解，只生成 10 分钟有效的申请并广播给其他家人；任一其他白名单成员在自己手机的审批卡点击「批准解锁」，以其手机 Ed25519 签名发送批准后才解锁。拒绝不阻止其他家人批准，申请人可取消申请；本机 UI 无绕过审批的直解入口。
- **诚实能力与安全边界**：非 Device Owner（仅 DA）不能禁止 Home/最近任务，只能用 `lockNow` 系统锁屏 + 锁机页/前台服务兜底（ROM 时序有差异）；重启后未完成首次解锁（Direct Boot CE 锁定）期间，存储密钥不可用，内网/公网指令均无法执行；拔掉 SIM 且无 Wi-Fi 时公网指令不可达，只能等联网补投且未过期指令；锁机/解锁指令强制 120 秒 TTL，过期绝不执行。第 8/9 类权限无系统查询 API，手动确认不等于系统实时状态。

## 许可说明
底座来源于开源项目 Veto（遵循其原开源许可证），新增家庭互助与防盗模块为自有代码。本软件仅限家庭成员授权设备间互助与防丢防盗用途。

## 开源深度融合（分支 integration/open-source-fusion）

本轮把已找到的相关开源项目中**真正有价值、且与防盗目标直接相关**的实现适配进统一调用链，而不是堆叠多个 APK 或互不兼容的服务：

| 统一引擎 | 落地实现 | 来源 |
|---|---|---|
| Device Security（统一 Lock Engine） | `lock/LockController.kt` + `core/PolicyRules.kt`(`LockTaskPolicy`) | Veto + FMD + **FreeKiosk** |
| Risk Detection | `core/RiskEngine.kt`（纯 JVM，多信号评分） | Anti-Theft MVP + mobile-device-security 优先级 |
| Secure Storage | `core/SecureEventStore.kt`（SQLCipher 加密库） | **SQLCipher** |
| Crypto | `crypto/TinkCrypto.kt`（HKDF + AEAD 二次加密） | **Google Tink** |
| Background Task | `workers/EvidenceSyncWorker.kt`（离线补发重试） | **AndroidX WorkManager** |
| Communication | `relay-server/` + `net/RelayManager.kt` | 自研 + FMD Server 机制借鉴 |

关键取舍（详见 `deliverables/open-source-inventory.md`）：

- **FreeKiosk（MIT）**：只移植 Lock Task 白名单构建、`LOCK_TASK_FEATURE_*` 位运算、**API 28 门槛**（低版本调用 `setLockTaskFeatures` 会抛 `NoSuchMethodError`）、`lockNow` 与 Keyguard 兼容顺序。**不移植** React Native 桥接、WebView 数字标牌、云管理、DO 自动重开无障碍、本机 PIN 直接退出 Kiosk。
- **紧急呼叫红线**：FreeKiosk 中任何可能阻碍紧急呼叫的配置一律未采用；FamilyGuard 反向强化——把真实已安装的紧急拨号器加入 Lock Task 白名单，并在锁机页提供「紧急呼叫 110」入口。
- **Tink / SQLCipher**：只作补充，不替换既有 Ed25519 `FCMD1` 信封与 AES-256-GCM `mediaKey` 体系，旧设备与新协议保持兼容；SQLCipher 不可用时**绝不降级为明文 SQLite**。
- **WorkManager**：只做离线堆积物的持久重试，**不承担实时通信**（实时走 LAN 直连 + 中继长轮询）。
- **协议不变**：`relay-server` 仍是盲转发 AES-GCM 密文，不存私钥、恢复密码或证据文件。

许可证：FamilyGuard 整体 GPL-3.0；所含 MIT / Apache-2.0 / BSD 组件均与其兼容，版权与来源见 `NOTICE` 与 `docs/open-source-intake/THIRD_PARTY_LICENSES.md`。

## Phase 1：九大类权限管理系统（分支 phase1/permission-and-recovery-foundation）

安全授权原则：**所有权限均由用户本人手动在系统弹窗或系统设置页确认开启**——禁止无障碍自动点击授权按钮、禁止静默授予运行时权限、无障碍也必须由用户手动进入系统设置开启。

- 新增统一入口 `family/permissions/PermissionCenterActivity`（主界面第 1 步两个入口直达）：
  - 九大类：无障碍服务、基础运行时权限（相机/麦克风/前后台分阶段定位/电话/通知/蓝牙）、电池优化白名单、设备管理员（可选 DO 指引）、勿扰权限、悬浮窗权限、精确闹钟权限、厂商自启动、小米/红米后台弹出界面权限；
  - 实时检测：前台每 2.5 秒 + 从系统设置返回 `onResume` 立即刷新；用户在系统设置撤销权限后状态立即变为未开启；
  - 分版本适配（Android 7.0 / API 24 ～ Android 17）：API 33+ 通知运行时权限与低版本通知总开关分流；API 31+ 蓝牙运行时权限；API 29+ 后台定位严格先前台后后台两阶段；精确闹钟仅 API 31+ 启用；厂商自启动与小米后台弹出界面独立策略与手动确认标记。
- 审计、缺陷清单与分版本方案详见 `docs/phase1-permission-audit-and-design.md`。
