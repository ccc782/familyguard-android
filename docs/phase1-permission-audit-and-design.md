# Phase 1 九大类权限管理：源码审计、系统设计与改动计划

分支：`phase1/permission-and-recovery-foundation`
基线版本：`v1.0.9`（`versionCode 109`）
适用系统：`minSdk 24`（Android 7.0）～ Android 17（`targetSdk 36` / `compileSdk 36`）
安全红线（本阶段硬约束）：
- **无障碍必须由用户手动进入系统设置开启**；不使用 `WRITE_SECURE_SETTINGS` 代写无障碍开关。
- **禁止 AccessibilityService 自动点击系统授权按钮**（不点「允许」「激活」、不用 `dispatchGesture` 点权限开关）。
- **禁止静默获取权限**（不用 Device Owner `setPermissionGrantState` 在启动/锁机流程中自动静默授予运行时权限，不绕过 Android 系统授权）。
- 权限授权动作一律由 App 弹出**系统原生授权框**或**跳转到对应系统设置页**，由用户本人确认；软件只做**实时状态检测、分版本分阶段引导、返回刷新、撤销识别**。

---

## 一、完整源码审计（对应检查项 1～8）

| 检查项 | 审计结果（真实路径与现状） |
|---|---|
| 1. `README.md` | 已存在（中文项目说明、构建说明与模块索引），本轮新增权限中心入口与合规授权说明后同步补充。 |
| 2. `app/build.gradle` | `namespace/applicationId = com.neubofy.veto`，Kotlin 2.2.21，AGP 8.13.2；`minSdkVersion 24`、`compileSdk 36`、`targetSdk 36`；Release 与 Debug 共用签名配置（从 `local.properties` 读取 keystore 参数）；依赖含 CameraX 1.5.3、ZXing embedded 4.3.0、NanoHTTPD、eddsa 0.3.0、coroutines 1.10.2 等，**无 Firebase/GMS 运行时依赖**。 |
| 3. `AndroidManifest.xml` | 声明 36 条 `uses-permission`；`BLUETOOTH`/`BLUETOOTH_ADMIN` 已限 `maxSdkVersion=30`；`.receiver.DeviceAdminReceiver`（`com.neubofy.veto.receiver`）已注册；无障碍 `.family.a11y.FamilyA11yService` 已注册；`FamilyActivity`（LAUNCHER）、`LockMachineActivity`、`FamilyMapActivity`、`QrScanActivity` 等均已注册；`application` 已设 `resizeableActivity="true"`。本轮新增 `PermissionCenterActivity` 注册。 |
| 4. `permissions/` 包 | 实际位于 `app/src/main/java/com/neubofy/veto/permissions/`（Veto 原有 15 个文件）：抽象类 `Permission`（`isGranted(Context)` + `request(Activity)`，**本身就是「系统查询 + 手动请求」模式，可直接复用**）；现有子类 `BatteryOptimizationsPermission`、`CameraPermission`、`DeviceAdminPermission`、`DoNotDisturbAccessPermission`、`LocationPermission`（已有 `isForegroundGranted`/`isBackgroundGranted` 与先后台两次 `request` 思路）、`OverlayPermission`、`PhoneStatePermission`、`PostNotificationsPermission`、`RecordAudioPermission` 等；`PermissionsUtil.kt` 提供 `globalAppPermissions()` 列表。 |
| 5. `family/` 引擎 | 含 `a11y`（无障碍与旧代点队列）、`capture`（CameraX/录音）、`core`（`FamilyEngine` HTTP 路由与 `runAction` 指令、`FamilyStore` 白名单/DP/CE 双存储/`liveInfo`/`audit`、`Protocol` 签名信封与邀请码、`EvidenceHub`、`AutoBootstrap` 启动自检）、`crypto`（`CryptoBox` AES/Ed25519/PBKDF2）、`keystore`（`KeystoreBox` 私钥 Android Keystore 加密）、`lock`（`LockController` 锁机状态机/DO 策略/`SirenService`）、`net`（`FamilyHttpServer`、`PeerClient`、`LanDiscovery`、`NsdHelper`）、`pair`（`FaceToFaceManager` 口令房间/蓝牙直连）、`service`（`FamilyLinkService` 前台守护 Direct Boot）、`track`（`StealthTrackManager`）、`triggers`（`TriggerCoordinator`）、`ui`（`FamilyActivity` 纯代码 View 界面、`FamilyMapActivity`、`LockMachineActivity` 等）。本轮只收敛权限相关部分，通信、身份认证、加密、锁机、取证模块保持原逻辑不动。 |
| 6. 现有权限管理 UI | 分散在 `FamilyActivity.buildSimpleSetupWizard()`（第 1 步两按钮调用 `FamilyA11yService.startOneClickPermissions` 自动代点）、`buildSettingsPanel()`（手动按钮 + 自动代点混排）、`FamilyA11yService.buildPermissionReport()`（固定 8 行报告）。权限实时刷新仅靠 `onResume` 里 `rebuildWizard()`，无专门的权限中心实时轮询与分类子项视图。 |
| 7. 家庭通信 / 身份认证 / 加密 | `Protocol.kt`：`CommandEnvelope`（Ed25519 签名 + TTL + nonce）、`EnvelopeVerifier`、`InvitePayload`（10 分钟 TTL、`verifyReason` 区分过期/时钟偏差/签名错）、`WhitelistOps`（版本合并、平级成员）。`CryptoBox.kt` + `KeystoreBox.kt`：Ed25519 密钥生成与签名、私钥种子经 Android Keystore AES 密钥加密保存、AES-256-GCM 包加密、PBKDF2 口令哈希。`FamilyEngine.kt` + `FamilyHttpServer.kt` + `PeerClient.kt`：NanoHTTPD 18765 端口路由 `/api/v1/ping|command|task|media|evidence|join|near_pair|f2f|sync`，指令验签后进入 `runAction`；`LanDiscovery.kt` UDP 18888 广播发现。本轮**不修改**通信/加密/鉴权逻辑，符合「不开发恢复密码和成员审批」。 |
| 8. 现有测试代码 | `app/src/test/java/com/neubofy/veto/family/` 下 10 个 JUnit4 测试文件、共 56 个测试方法，全部纯 JVM 运行：`A11yRulesTest`、`CoordConvertTest`、`FuncKernelTest`、`InviteVerifyTest`、`NetworkIntegrationTest`、`PairAndWizardTest`、`PermissionWizardRulesTest`、`PolicyRulesTest`、`ProtocolCryptoTest`、`StealthTrackRulesTest`。本轮保留全部原测试并新增九大类策略纯 JVM 测试。 |

---

## 二、现有权限实现缺陷清单

1. **无障碍自动点击系统授权按钮（违反本轮安全红线）**：`FamilyA11yService` 权限向导通过 `performAction(ACTION_CLICK)` 和 `dispatchGesture` 代点「允许」「激活」和权限 Switch。
2. **自动静默开启无障碍（违反手动开启红线）**：`AutoBootstrap.runSync` 每次启动自检调用 `FamilyA11yService.trySelfEnableViaSecureSettings()`，在持有 `WRITE_SECURE_SETTINGS` 时直接改写 `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`。
3. **DO 模式静默授予运行时权限（违反禁止静默授权红线）**：`LockController.applyBaseAntiTamper()` 自动调用 `grantRuntimePermissionsViaDo()`（`DevicePolicyManager.setPermissionGrantState`），在 `AutoBootstrap` 和锁机流程中被自动触发。
4. **通知权限撤销无法识别（`PostNotificationsPermission` 缺陷）**：`PostNotificationsPermission.isGranted()` 在 API < 33 时硬编码返回 `true`，未调用 `NotificationManager.areNotificationsEnabled()` 检查用户手动关闭通知的总开关；导致用户撤销通知后仍误报已开启。
5. **后台定位分阶段在部分流程跳步**：`FamilyActivity` 的 `runtimePermsLauncher` 回调里无条件直接 `bgLocLauncher.launch(ACCESS_BACKGROUND_LOCATION)`，未先确认前台定位确实已授予；Android 11+（API 30+）若前台被拒或未授予时请求后台权限会被系统直接忽略；低版本（API < 29）不存在 `ACCESS_BACKGROUND_LOCATION` 应标记无需而非按缺项处理。
6. **蓝牙权限未纳入统一九大类管理**：`BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN` 在 API 31+ 属于运行时权限，但第 1 步 `corePermsOk` 只查相机/麦克风/定位/电池 4 项，蓝牙权限状态无法集中显示、撤销后无法识别。
7. **电话权限口径过严且分散**：Veto `PhoneStatePermission` 把 `READ_PHONE_NUMBERS`（API 26+）与 `READ_PHONE_STATE` 强绑定为单一结果；防盗核心需要的是电话状态读取，号码读取属辅助项，混在一个布尔值里影响状态可读性。
8. **精确闹钟版本适配散落**：`FamilyA11yService.isStepGrantedNow` 内部写了 `SDK >= S` 判断，但 UI 体检报告和手动按钮缺乏统一版本分层展示（Android 12 以下应明确「本机版本无需」）。
9. **厂商自启动与小米后台弹出界面无独立策略与诚实状态**：自启动没有公开查询 API，旧代码用「点击过一次开关的内部 flag」充当完成标记（不等于系统真实状态），或藏在检测报告底部文字备注里，不显示真实待确认状态。
10. **九大类口径不一致**：「一键开启」队列 6～8 步不等，「检测开启项」只有 8 行且漏掉自启动和后台弹出界面独立项，两处数字对不上。
11. **权限页退出后状态反馈不可靠**：旧代点结果依赖 Toast 提示，部分 ROM（如真我 ColorOS 实测）用户关闭了 App 通知/Toast 权限时系统直接拦截 Toast，用户看不到结果。
12. **启动时无障碍绑定与开关状态可能不同步**：仅查 `Settings.Secure` 字符串可能在进程刚覆盖安装、服务未绑定时误判服务已连接，应同时结合 `AccessibilityManager` 已启用服务列表判断。

---

## 三、九大类权限管理系统设计

### 3.1 分层结构（复用 Veto `permissions/` + 新增独立 `family/permissions/` 包）

- **复用层（不修改 Veto 原文件）**：直接复用 `com.neubofy.veto.permissions` 下的 `CameraPermission`、`RecordAudioPermission`、`LocationPermission`、`BatteryOptimizationsPermission`、`DeviceAdminPermission`、`DoNotDisturbAccessPermission`、`OverlayPermission` 的 `isGranted()` 与 `request()`；用 `DevicePolicyManager.isAdminActive` 核对管理员状态。
- **纯策略层 `PermissionPolicyEngine.kt`（纯 JVM，无 Android 依赖，单测覆盖）**：
  - 9 大类枚举 `PermissionCategory`：`ACCESSIBILITY(1)`、`RUNTIME_BASIC(2)`、`BATTERY_OPT(3)`、`DEVICE_ADMIN(4)`、`DND(5)`、`OVERLAY(6)`、`EXACT_ALARM(7)`、`VENDOR_AUTOSTART(8)`、`MIUI_BG_POPUP(9)`。
  - 状态等级 `GrantState`：`GRANTED`、`DENIED`、`PARTIAL`、`NOT_APPLICABLE`（本版本/本品牌无需，视为通过）、`MANUAL_CONFIRM`（厂商无查询 API 的手动确认项，不计为已自动确认开启，单独统计）。
  - 纯函数完成：按 `sdkInt` / `manufacturer` 计算子项是否适用（`isApplicable`）、运行时申请参数选择、下一步动作决策（申请前台定位 → 申请后台定位 → 跳系统位置设置页；API 分支选通知申请或通知设置页；API 31 分支选蓝牙申请等）、9 大类汇总通过数与撤销状态变化。
- **系统接入层 `PermissionCatalog.kt`（Android 侧）**：实现 `evaluateAll(ctx)` 与 `performManualAction(activity, category, subKey)`。所有动作仅调用 `ActivityCompat.requestPermissions`（弹系统框）或 `startActivity`（跳系统设置页）或 `startActivityForResult`；不含任何无障碍点击与静默授权。
- **实时展示层 `PermissionCenterActivity.kt`**：
  - 9 张分类卡片，每张卡片显示总状态、每个子权限独立状态（✅/❌/➖/✋）、操作说明与「去系统开启 / 下一步授权」按钮；厂商私有项额外提供「我已在系统设置中开启（确认）」手动标记（标明为手动确认）。
  - `onResume` 立即全量刷新，并在前台可见期间每 2.5 秒静默刷新一次状态（纯读取系统 API，轻量无网络、不弹窗），从系统设置返回或用户在设置中撤销权限均能实时反映。

### 3.2 与主界面的衔接
- `FamilyActivity` 第 1 步只保留两个按钮：「九大类权限管理（去系统开启）」与「检测开启项是否完成」，两者均打开 `PermissionCenterActivity`（后者触发立即全量刷新）；徽章显示九大类实时就绪数 `已就绪 X/9`（厂商手动确认项在副标题说明）。
- 保留无障碍防盗辅助（`A11yRules` 锁机拦截、人脸失败取证）原逻辑不动；`FamilyA11yService.startOneClickPermissions()` 改为仅跳转权限中心的兼容方法，清除自动代点实现；删除 `AutoBootstrap` 自动开无障碍逻辑与 `LockController.applyBaseAntiTamper` 中自动静默授运行时权限调用。

---

## 四、分 Android 版本与厂商适配方案

| 权限项 | API 24～28（Android 7.0～9） | API 29（Android 10） | API 30（Android 11） | API 31（Android 12） | API 33+（Android 13～17） |
|---|---|---|---|---|---|
| 1. 无障碍 | 用户手动进系统无障碍设置开启；查 `Settings.Secure` + `AccessibilityManager` 列表实时核对 | 同左 | 同左（不自动代开） | 同左 | 同左；提示受限设置需用户在应用详情页自行允许（不代点） |
| 2a. 相机/麦克风 | 系统运行时弹窗，用户手动点允许 | 同左 | 同左 | 同左 | 同左 |
| 2b. 定位（分阶段） | 只需前台精确定位（无后台定位权限概念，后台项标 `NOT_APPLICABLE`） | 阶段 1 先申请 Fine/Coarse；阶段 2 前台已授予才单独申请 `ACCESS_BACKGROUND_LOCATION` | **严格分阶段**：先确认前台已授予，未授予时绝不请求后台；后台通过系统申请或跳应用位置设置页由用户手动选「始终允许」 | 同 API 30 | 同 API 30 |
| 2c. 电话 | `READ_PHONE_STATE` 运行时申请；`READ_PHONE_NUMBERS` 在 API 26+ 作为可选子项单独显示 | 同左（`READ_PHONE_NUMBERS` 单列） | 同左 | 同左 | 同左 |
| 2d. 通知 | 无运行时权限概念：用 `NotificationManager.areNotificationsEnabled()` 查总开关（撤销能识别）；跳应用通知设置页手动开启 | 同左 | 同左 | 同左 | 增加 `POST_NOTIFICATIONS` 运行时权限（`requestPermissions` 系统弹窗用户手动点），同时结合 `areNotificationsEnabled()` 检测撤销 |
| 2e. 蓝牙 | `BLUETOOTH`/`BLUETOOTH_ADMIN` 普通权限自动授予；经典蓝牙搜索发现如需定位权限，在定位项体现（API 23～30） | 同左 | 同左 | `BLUETOOTH_CONNECT` + `BLUETOOTH_SCAN` 运行时权限，`requestPermissions` 用户手动点 | 同 API 31 |
| 3. 电池白名单 | `PowerManager.isIgnoringBatteryOptimizations` 检测；`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 跳系统弹窗用户手动点 | 同左 | 同左 | 同左 | 同左（部分国产 ROM 跳厂商电池页手动设「无限制」） |
| 4. 设备管理员 / 可选 DO | 管理员：`isAdminActive` 检测，`ACTION_ADD_DEVICE_ADMIN` 用户手动激活；DO 为可选子项，显示 `dpm set-device-owner` 指引不自动设 | 同左 | 同左 | 同左 | 同左 |
| 5. 勿扰权限 | `isNotificationPolicyAccessGranted` 检测；`ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` 用户手动开 | 同左 | 同左 | 同左 | 同左 |
| 6. 悬浮窗 | `Settings.canDrawOverlays` 检测；`ACTION_MANAGE_OVERLAY_PERMISSION` 用户手动拨 | 同左 | 同左 | 同左 | 同左 |
| 7. 精确闹钟 | **无需处理**：标 `NOT_APPLICABLE` 自动通过 | 同左 | 同左 | **纳入管理**：`canScheduleExactAlarms()` 检测，`ACTION_REQUEST_SCHEDULE_EXACT_ALARM` 用户手动开 | 同 API 31（部分机型默认拒绝需手动开） |
| 8. 厂商自启动 | 独立 `VendorPermissionStrategy`：按厂商品牌匹配小米 `AutoStartManagementActivity`、OPPO `StartupAppListActivity`、vivo `BgStartUpManagerActivity`、华为 `StartupNormalAppListActivity`、三星 `com.samsung.android.lool` 候选页，`resolveActivity` 过滤真实存在页；状态标 `MANUAL_CONFIRM` 不伪造已开启，提供手动确认记录 | 同左 | 同左 | 同左 | 同左 |
| 9. 小米后台弹出界面 | 仅小米/红米（`manufacturer` 含 xiaomi/redmi）启用，跳 `com.miui.securitycenter` `AppPermissionsEditorActivity`（extra `pkg_name`）；其他品牌 `NOT_APPLICABLE`；状态标 `MANUAL_CONFIRM` 手动确认 | 同左 | 同左 | 同左 | 同左 |

---

## 五、本轮新增与修改文件清单（实施前冻结）

### 新增文件（6 个）
1. `docs/phase1-permission-audit-and-design.md` —— 本文档（审计、缺陷清单、设计、版本方案、改动清单）。
2. `app/src/main/java/com/neubofy/veto/family/permissions/PermissionModels.kt` —— 纯 JVM 数据模型、9 大类枚举、`GrantState` 状态枚举与 `PermissionPolicyEngine` 纯策略函数。
3. `app/src/main/java/com/neubofy/veto/family/permissions/PermissionCatalog.kt` —— Android 系统状态检测器（复用 `com.neubofy.veto.permissions`）与用户手动触发动作分发、厂商自启动与小米策略 Intent 解析。
4. `app/src/main/java/com/neubofy/veto/family/permissions/PermissionCenterActivity.kt` —— 九大类权限实时管理界面（手动去系统开启、返回/轮询实时刷新、撤销识别）。
5. `app/src/test/java/com/neubofy/veto/family/permissions/PermissionPolicyEngineTest.kt` —— 纯 JVM 单元测试（版本分派、分阶段定位、蓝牙/通知/精确闹钟版本分支、厂商策略、撤销与汇总计算）。

### 修改文件（5 个，均为最小范围接入/安全红线清理，不删 Veto 原有功能）
6. `app/src/main/AndroidManifest.xml` —— 注册 `PermissionCenterActivity`（`exported="false"`）；其余组件与权限声明保持原样。
7. `app/src/main/java/com/neubofy/veto/family/ui/FamilyActivity.kt` —— 第 1 步替换为九大类权限中心入口与实时就绪徽章，移除旧自动代点按钮入口与旧代点汇总弹窗调用；保留其余所有原功能（锁机、地图、建/进房间、扫一扫等）。
8. `app/src/main/java/com/neubofy/veto/family/a11y/FamilyA11yService.kt` —— 清除权限自动代点（点击按钮/Switch 的向导代码与 `onAccessibilityEvent` 代点分支），保留防盗 `A11yRules` 辅助逻辑与 `trySelfEnableViaSecureSettings` 仅供内部自检查询兼容（不再被自动调用）；`startOneClickPermissions` 改为跳权限中心兼容方法。
9. `app/src/main/java/com/neubofy/veto/family/core/AutoBootstrap.kt` —— 移除 `trySelfEnableViaSecureSettings` 自动开启无障碍调用（无障碍只允许用户手动进系统设置开启），自检仅记录状态不代开。
10. `app/src/main/java/com/neubofy/veto/family/lock/LockController.kt` —— `applyBaseAntiTamper` 移除 `grantRuntimePermissionsViaDo` 自动静默授予调用（方法本身保留不删供审计兼容，但不自动执行）；保留防卸载/防恢复出厂/防安全模式与解锁恢复逻辑不变。

> 版权与许可证：保留根目录 `LICENSE`（GPL-3.0）不变，新增 Kotlin 源文件保留 GPL-3.0 许可说明注释；不改动 `main` 分支，所有提交均在 `phase1/permission-and-recovery-foundation`。
