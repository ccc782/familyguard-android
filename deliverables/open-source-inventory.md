# FamilyGuard 开源项目来源与整合清单

本清单记录本轮「全量开源项目深度融合」实际获取、逐类深读并入统一调用链的开源实现。
所有外部源码均克隆/解压到**仓库外**审计目录，不随 APK 仓库一起分发；仅将适配后的代码写入本工程。

- 目标工程：FamilyGuard（`com.neubofy.veto`，Kotlin，minSdk 24 / compileSdk 36）
- 底座：Veto（GPL-3.0）
- 整合分支：`integration/open-source-fusion`（不合并 `main`）
- 生成时间：2027-01-01

---

## 0. 一句话结论

| 项目 | 是否实际整合 | 落地位置 |
|---|---|---|
| Veto | 底座保留 + 强化 | `family/`、`permissions/`、`receiver/`、`commands/` |
| FMD Android | 能力已随 Veto 底座继承，本轮去 GMS 复检 | `commands/`、`locationproviders/`、`utils/` |
| FMD Server | 架构借鉴，协议不照搬 | `relay-server/`、`family/net/RelayManager.kt` |
| Anti-Theft Android MVP | 风险状态机 + 加密证据库实际移植 | `core/RiskEngine.kt`、`core/SecureEventStore.kt` |
| Google Tink | 实际接入（HKDF + AEAD） | `crypto/TinkCrypto.kt` |
| SQLCipher | 实际接入（加密本地事件库） | `core/SecureEventStore.kt` |
| CameraX / Camera2 | 盘点统一，未引入第二套实现 | `capture/CaptureEngine.kt`、`ui/DummyCameraxActivity.kt` |
| AndroidX WorkManager | 实际接入（离线补发重试） | `workers/EvidenceSyncWorker.kt` |
| FreeKiosk | 锁定策略实际移植到统一 Lock Engine | `core/PolicyRules.kt`（`LockTaskPolicy`）、`lock/LockController.kt` |
| mobile-device-security | 仅借鉴「黄金一小时」优先级，未复制代码 | `core/RiskEngine.kt` |
| guardian / guardian_dp / norypt | 评审后不移植（协议与底座冲突 / 需 root） | — |
| android-rootkit / GreenDotHide 等 | 明确不适配（需 root 或刷机） | — |

---

## 1. Veto（底座）

| 项 | 内容 |
|---|---|
| 仓库 | `https://github.com/neubofy/Veto.git` |
| Commit | `ec2510d68cdeee9c42b6093f24c82cc9c6c50998` |
| 许可证 | GPL-3.0（`LICENSE`） |
| 目录 | `app/src/main/java/com/neubofy/veto/{commands,data,locationproviders,permissions,receiver,services,transports,ui,utils,workers}` |
| 核心能力 | DeviceAdmin 锁定、Theft Mode、SMS/通知/应用内 Transport、定位、相机取证、命令队列 |
| Android | minSdk 24 |
| GMS 依赖 | 原工程含 Firebase/FCM/Google Drive 分支，FamilyGuard 已全部剔除 |
| 本轮处理 | 保留全部可用能力；将权限体系重写为九大类手动授权；锁机能力抽成统一 Lock Engine |

**保留证据**：`app/src/main/java/com/neubofy/veto/commands/`、`transports/`、`workers/` 目录与提交 `2af88938` 中一致，未被删除。

---

## 2. FMD Android

| 项 | 内容 |
|---|---|
| 仓库 | `https://gitlab.com/fmd-foss/fmd-android`（GitHub 旧地址 `fmd-project-team` 已 404） |
| Commit | `74e4eaeb6f7961bad88d0c346a9d26c21587ac3f` |
| 许可证 | GPL-3.0 |
| 深读要点 | 定位精度与后台定位策略、响铃/最高音量与恢复、`DeviceAdmin.lockNow` 与 DO LockTask 能力区分、前后摄静默拍照、指令路由、FMD Server 传输层 |
| GMS 情况 | 官方支持 FMD Server 推送（UnifiedPush/FCM 可选）与 SMS；FamilyGuard 去 GMS，**不采用 FCM 路径** |
| 本轮整合 | Veto 本身即 FMD 衍生分支，定位/响铃/拍照/锁机能力已在底座中；本轮复检并统一到 `EvidenceHub` + `LockController` 单一入口 |
| 明确未搬运 | FMD 的 RSA/AES 服务端协议不替换 FamilyGuard 的 Ed25519 `FCMD1` 信封（协议兼容红线） |

**借鉴并落地的设计**：响铃音量最大后恢复原值、拍照前后摄各一帧且带防首帧黑图预热、锁机指令与定位指令分离（`locate_only` 不拍照）。

---

## 3. FMD Server

| 项 | 内容 |
|---|---|
| 仓库 | `https://gitlab.com/fmd-foss/fmd-server`，commit `2e63dcccc1aa64432a4378c4eab6791a4eadc356` |
| 协议参考 | `https://gitlab.com/fmd-foss/server-protocol`（GPL-3.0） |
| 密钥参考 | `https://gitlab.com/fmd-foss/key-management`（MIT，Copyright (c) 2026 Thore Goebel） |
| 许可证 | GPL-3.0 |
| 深读要点 | 设备注册与配对、指令下发、响应（照片/位置）存储与 TTL 清理、用户-设备权限模型、信封格式 |
| 本轮整合 | **不引入 PHP 技术栈**，把有价值机制融入统一 Python 中继：设备身份（`familyId` + `memberId`）、指令投递与 ACK、TTL 自动清库、在线状态（presence） |
| 落地位置 | `relay-server/relay_server.py`（纯标准库，SQLite WAL，长轮询，`/healthz` `/v1/send` `/v1/poll` `/v1/presence`）、`family/net/RelayManager.kt` |
| 安全差异 | FMD Server 可见明文业务数据；FamilyGuard 中继只做**盲转发 AES-GCM 密文**，不存私钥、`mediaKey`、恢复密码、证据文件 |

---

## 4. Anti-Theft Android MVP

| 项 | 内容 |
|---|---|
| 仓库 | `https://github.com/RaGR/Anti-Theft-Android-App.git` |
| Commit | `2a0b3b291450d58b0e6d1e780fb2d3823f23a9c5` |
| 许可证 | MIT（Copyright (c) 2025 Ramtin） |
| 深读要点 | 离线风险状态机与评分、电源菜单/关机提示检测、本地证据加密存储、开机恢复、WorkManager 重试 |
| 已移植 | 多信号风险评分与等级阈值 → `core/RiskEngine.kt`（纯 JVM，可单测）；加密本地事件/定位历史/证据元数据 → `core/SecureEventStore.kt`（SQLCipher） |
| **明确排除** | 紧急号码拨号（IR 110 等）、语音认证（voice → biometric → PIN 流程）、其产品专属 Compose 页面 |
| 原因 | 紧急呼叫属救援能力，FamilyGuard 红线是**绝不禁用或替代**；语音认证与本项目「家庭平级互控 + 恢复密码审批」模型冲突 |

**红线落实**：`RiskEngine` 中「仅断网」信号总分 10，永远达不到自动锁机阈值 80，且 `shouldAutoLock` 显式排除「只有 OFFLINE_LONG / MOTION_AT_NIGHT」的组合。

---

## 5. Google Tink

| 项 | 内容 |
|---|---|
| 仓库 | `https://github.com/tink-crypto/tink-java`（`tink-android` 产物） |
| 版本 | `com.google.crypto.tink:tink-android:1.17.0` |
| 许可证 | Apache-2.0（Google LLC） |
| 依赖 | `androidx.annotation`、`jsr305`、`gson`、`error_prone_annotations`；**无 GMS** |
| 已接入 | `crypto/TinkCrypto.kt`：`Hkdf.computeHkdf` 做用途隔离派生；`AesGcmJce` 做证据包二次加密（AAD 绑定用途标签） |
| 兼容红线 | **不替换**既有 Ed25519 身份签名与 AES-256-GCM `mediaKey` 体系；不产生新的线上协议字段 |
| 验证 | `crypto/TinkCryptoTest.kt`（纯 JVM）：派生确定性、往返、错误密钥/错误标签必须失败、密文不含明文 |

---

## 6. SQLCipher

| 项 | 内容 |
|---|---|
| 仓库 | `https://github.com/sqlcipher/sqlcipher-android` |
| 版本 | `net.zetetic:sqlcipher-android:4.7.0`（含 `arm64-v8a`/`armeabi-v7a`/`x86`/`x86_64` 四套 `libsqlcipher.so`） |
| 编译依赖 | `androidx.sqlite:sqlite:2.2.0`（上游 POM 仅 runtime，编译期必须显式引入，否则 Kotlin 报 `Cannot access SupportSQLiteDatabase`） |
| 许可证 | BSD 风格（Zetetic LLC） |
| 已接入 | `core/SecureEventStore.kt`：`events`（离线安全事件）、`locations`（定位历史）、`evidence_meta`（证据元数据）、`sync_state`（同步任务状态） |
| 密钥方案 | 随机 32 字节库密钥 → `KeystoreBox`（Android Keystore AES-GCM）包裹 → 存 DP SharedPreferences；明文口令不落盘、不打日志 |
| 降级策略 | 加密库不可用时**返回 null 并跳过落库，绝不降级为明文 SQLite** |
| 接入点 | `FamilyStore.audit()` 同步写加密库；`EvidenceHub.cacheLastLocation()` 写定位历史 |

---

## 7. CameraX / Camera2

| 项 | 内容 |
|---|---|
| 依赖 | `androidx.camera:camera-core/camera2/lifecycle/video/view/extensions:1.5.3` |
| 许可证 | Apache-2.0 |
| 源码审计 | `camera-core`、`camera-camera2`、`camera-lifecycle` sources jar 已下载到仓库外目录逐类阅读 |
| 现状盘点 | 工程内相机实现只有一条路径：`family/capture/CaptureEngine.kt`（CameraX ImageCapture）＋ `ui/DummyCameraxActivity.kt`（透明 Activity 承载后台拍照）；**不存在第二套 Camera2 直调实现** |
| 本轮结论 | 无需新增代码；`camera-camera2` 只是 CameraX 的底层后端，属同一实现栈，不构成「两套实现并存」 |
| 未做 | 未绕过相机权限与隐私指示；后台拍照仍依赖前台服务类型 `camera` 与透明 Activity，受 Android 后台限制约束（详见「尚未完成」章节） |

---

## 8. AndroidX WorkManager

| 项 | 内容 |
|---|---|
| 版本 | `androidx.work:work-runtime-ktx:2.11.1` |
| 许可证 | Apache-2.0 |
| 既有使用 | Veto `workers/TheftLocateWorker.kt`、`workers/CommandExecutionWorker.kt` |
| 本轮新增 | `workers/EvidenceSyncWorker.kt`：唯一任务名 `familyguard_evidence_sync`、`NetworkType.CONNECTED` 约束、`BackoffPolicy.EXPONENTIAL` 30s、`ExistingWorkPolicy.REPLACE`，60s 超时视为不稳定并 `Result.retry()` |
| 触发点 | `TriggerCoordinator.evaluateNetwork()` 检测到「离线后恢复」时 `EvidenceSyncWorker.enqueue()` |
| 边界 | **不承担实时通信**：实时指令走 LAN 直连与中继长轮询，WorkManager 只负责离线堆积物的持久重试 |

---

## 9. FreeKiosk（本轮重点）

| 项 | 内容 |
|---|---|
| 仓库 | `https://github.com/RushB-fr/freekiosk` |
| 稳定版 | `v2.2.0`，commit `bc2e9bc9299c0c7ac626d542260576315b19fc88` |
| 主分支 | `main`，commit `9b207af9ae3ea5c6a65dbfeddad8e00c0a066082` |
| 许可证 | MIT（Copyright (c) 2025 Rushb） |
| 工程形态 | React Native 宿主（`KioskModule.kt` 为 `@ReactMethod` 桥接层，`MainActivity.kt` 为 `ReactActivity`），原生锁定逻辑与 JS 业务胶水混在同一目录 |
| 深读文件 | `KioskModule.kt`（107KB）、`MainActivity.kt`（126KB）、`BootLockActivity.kt`、`DeviceAdminReceiver.kt`、`ScreenController.kt`、`LockTaskOverview.kt`（**仅 main 有，v2.2.0 无**）、`KeyguardHelper.kt`、`LockTaskCompat.kt`、`BootReceiver.kt`、`NfcLockTask.kt` |

### 9.1 移植进 FamilyGuard 的部分

| FreeKiosk 实现 | 原位置 | 移植到 |
|---|---|---|
| Lock Task 白名单构建（本包 + 外部包 + 受管应用 + **紧急拨号器**） | `KioskModule.startLockTask` 约 L677–765 | `LockTaskPolicy.whitelist()` + `LockController.lockTaskWhitelist()` |
| `LOCK_TASK_FEATURE_*` 位运算（`GLOBAL_ACTIONS` 默认开、`NOTIFICATIONS` 必须同时给 `HOME`、`KEYGUARD` 可选） | `KioskModule` L728–761 | `LockTaskPolicy.featureFlags()` |
| **API 28 门槛**：`setLockTaskFeatures` 自 Android 9 才有，低版本调用抛 `NoSuchMethodError`（`Error` 不被 `catch (Exception)` 捕获） | `LockTaskCompat.kt` | `LockTaskPolicy.MIN_SDK_LOCK_TASK_FEATURES` + `LockController` 内 `if (SDK_INT >= 28)` |
| `lockNow()` 后 `showWhenLocked` 与 Keyguard 兼容顺序 | `KeyguardHelper.applyShowWhenLocked`、`KioskModule` 约 L1182–1193 | `LockMachineActivity.onCreate` 的 `setShowWhenLocked/setTurnScreenOn`（API 27+）+ 既有 600ms `lockNow` 时序保护 |
| 紧急拨号器白名单常量 | `KioskModule.getEmergencyDialerPackages()` 约 L1895 | `LockTaskPolicy.EMERGENCY_DIALER_CANDIDATES`（仅加入**真实已安装**的包） |

### 9.2 明确**不移植**的部分

| 不移植内容 | 原因 |
|---|---|
| `KioskModule` 全部 `@ReactMethod` 桥接方法、Promise 回调 | 与 FamilyGuard 纯原生 Kotlin 架构无关 |
| WebView 数字标牌、`OverlayService`、`BlockingOverlayManager`、`ScreenCapture` | 数字标牌业务，与防盗无关 |
| 云管理、`UpdateModule`、`InAppReviewModule`、`CertificateModule` | 其产品云端业务与评分逻辑 |
| `BootReceiver` 中 DO 自动重开无障碍的实现 | 违反 FamilyGuard 安全红线：**禁止无障碍自动点击/自动授权** |
| 本机管理员 PIN 直接退出 Kiosk | 会让「恢复密码 → 申请 → 其他家人批准」形同虚设；FamilyGuard 解锁只认 `RecoveryManager` 审批或白名单成员签名 |
| NFC 服务加入白名单（`NfcLockTask`，默认关） | 家庭场景无此需求，且白名单是包级别会放宽逃逸面 |
| 屏蔽/替代紧急呼叫的任何逻辑 | **红线：绝不禁用紧急呼叫或合法救援能力**；相反本轮把紧急拨号器显式加入白名单并在锁机页提供「紧急呼叫 110」入口 |

### 9.3 两版差异结论

- `LockTaskOverview.kt`（2666B）只在 `main` 出现：内容是 Lock Task 状态概述/兼容说明，属辅助类，未提供额外 DPM 调用能力，故不移植。
- 锁定核心（白名单、特性位、API 28 门槛、`lockNow` 兼容）在 v2.2.0 与 main 一致，本轮以 **v2.2.0 稳定版**为准。

---

## 10. 其他已发现项目

| 项目 | 仓库 / Commit | 许可证 | 结论 |
|---|---|---|---|
| mobile-device-security | `github.com/sheyunyang/mobile-device-security` | MIT（2026 小螃蟹） | 非 Android App（安全套件/流程工具）。仅借鉴「黄金一小时」处置优先级，映射到 `RiskEngine` 的信号权重排序；未复制代码 |
| guardian-device-protection | `github.com/taha-lokhan/guardian-device-protection`，`001682d2` | 未声明许可证 | **不移植**：无许可证即无授权；且其 FastAPI + MQTT + TOTP 主密码体系与 Ed25519 `FCMD1` 信封、家庭平级模型冲突 |
| guardian（StarkAg） | `github.com/StarkAg/guardian`，`d2b89e69` | MIT | **不移植**：同上，MQTT/TOTP 协议栈不兼容；仅记录其离线命令队列思路 |
| norypt-protect | `github.com/norypt-website/norypt-protect`，`e3c54c19` | GPL-3.0 | **不移植**：强依赖 root/解锁，违反「不解 BL、不 root」底座约束 |
| flashable-android-rootkit | `github.com/samy4samy/flashable-android-rootkit` | 未核 | **不适配**：rootkit 需 root/刷机 |
| GreenDotHide | `github.com/Dorian399/GreenDotHide` | 未核 | **不适配**：隐藏隐私指示器，违反 Android 相机/麦克风隐私指示要求 |
| ProfessorQuantumUniverse/Veto | 同名不同项目 | — | **不适配**：与本项目底座无关 |

---

## 11. 统一架构映射（11 个引擎）

| 统一引擎 | FamilyGuard 落地位置 | 来源 |
|---|---|---|
| Device Security | `lock/LockController.kt`、`ui/LockMachineActivity.kt`、`core/PolicyRules.kt` | Veto + FMD + **FreeKiosk** |
| Location Engine | `locationproviders/`、`core/LocationAndRadio.kt`、`track/StealthTrackManager.kt` | Veto/FMD |
| Evidence Engine | `core/EvidenceHub.kt`、`capture/CaptureEngine.kt`、`core/EvidenceZipCodec.kt` | Veto/FMD + Anti-Theft MVP（加密存储） |
| Risk Detection Engine | **`core/RiskEngine.kt`**（新增） | Anti-Theft MVP + mobile-device-security 优先级 |
| Command Engine | `family/core/FamilyEngine.kt`（`acceptAndDispatchEnvelope`/`sendSignedEnvelopeTo`） | 自研（Ed25519 `FCMD1`） |
| Communication Engine | `family/net/*`、**`relay-server/`**、`net/RelayManager.kt` | 自研 LAN + FMD Server 机制借鉴 |
| Crypto Engine | `crypto/CryptoBox.kt`、**`crypto/TinkCrypto.kt`**、`core/KeystoreBox.kt` | 自研 + **Tink** |
| Secure Storage Engine | `core/FamilyStore.kt`、**`core/SecureEventStore.kt`** | 自研 + **SQLCipher** |
| Recovery Engine | `recovery/RecoveryModels.kt`、`recovery/RecoveryManager.kt` | 自研（五态机 + 他人审批） |
| Family Engine | `family/core/FamilyStore.kt`、`pair/FaceToFaceManager.kt` | 自研 |
| Background Task Engine | `service/FamilyLinkService.kt`、**`workers/EvidenceSyncWorker.kt`**、`workers/TheftLocateWorker.kt` | Veto + **WorkManager** |

> 同一功能只保留一套实现：相机只有 CameraX 一条路径；实时通信只有「LAN 直连 + 中继长轮询」，WorkManager 不参与实时；锁机只有一个 `LockController`。

---

## 12. 许可证兼容性矩阵

| 许可证 | 与本项目 GPL-3.0 兼容 | 义务 | 本轮处理 |
|---|---|---|---|
| GPL-3.0（Veto、FMD Android/Server、server-protocol、norypt） | 兼容（同许可） | 衍生作品整体 GPL-3.0，保留版权与修改声明 | 保留 `LICENSE`、`NOTICE`、文件头 GPL 声明 |
| MIT（FreeKiosk、Anti-Theft MVP、key-management、guardian、mobile-device-security） | 兼容（可并入 GPLv3） | 保留版权声明与许可全文 | `NOTICE` + `docs/open-source-intake/THIRD_PARTY_LICENSES.md` |
| Apache-2.0（Tink、CameraX、WorkManager、AndroidX） | 兼容 GPLv3（不与 GPLv2 兼容） | 保留版权/NOTICE，声明修改 | `NOTICE` + 许可全文；未修改其源码 |
| BSD 风格（SQLCipher） | 兼容 | 保留版权声明与免责声明 | `NOTICE` + 许可全文 |
| 未声明许可证（guardian-device-protection） | 不适用 | 无授权即不可用 | **未使用任何代码** |

**结论**：本项目以 GPL-3.0 整体分发，所含 MIT / Apache-2.0 / BSD 组件均与其兼容；所有外部代码保留原始版权与来源说明。

---

## 13. 尚未完成的能力及真实原因

| 项 | 真实原因 |
|---|---|
| 真机 Device Owner 双模式实测 | 当前仅连到 1 台真我 RMX2200（Android 10，非 DO）。红米因存在多用户/手机分身导致 `dpm set-device-owner` 不可用；DO 分支需在无账号无多用户的设备上激活后才能实测 Lock Task 防退出 |
| 中继服务公网联调 | 公益云电脑的公网入站端口尚未确认；服务端已在本机跑通 15 项集成测试，客户端证书 pin 与长轮询逻辑可用，但「公网可达」未经真实链路验证 |
| CameraX 后台无预览拍照在国产 ROM 的稳定性 | 受 Android 后台限制与厂商省电策略影响，透明 Activity 方案在 MIUI/ColorOS 上需逐机型验证；本轮未做破坏性后台实测 |
| SQLCipher 加密库在真机的首次建库 | 依赖 Keystore 生成主密钥，需真机运行；本轮已通过编译与纯 JVM 加密逻辑测试，未做真机建库验证 |
| 厂商自启动 / 小米后台弹出界面的系统级撤销检测 | 系统不提供查询 API，只能手动确认 + 记录确认时间（已在权限中心诚实展示） |
| FreeKiosk 在 ColorOS/MIUI 的 `lockNow` 与 Keyguard 时序 | 其源码注释亦标注依赖机型行为；FamilyGuard 采用「先拉起锁机页、600ms 后 `lockNow`、执行前二次查 `isLocked`」的保守顺序，需逐机型确认 |
| Tink `AndroidKeysetManager` 的 Keystore 托管 keyset | 本轮只接入可在纯 JVM 验证的 `Hkdf` + `AesGcmJce`，未引入 `AndroidKeysetManager` 磁盘 keyset（避免与既有 `KeystoreBox` 形成两套密钥管理）；如需可后续单独评估 |
