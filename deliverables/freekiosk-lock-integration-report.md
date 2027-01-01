# FreeKiosk 深度源码整合报告（统一 Lock Engine）

- 项目：FamilyGuard（`com.neubofy.veto`），底座 Veto（GPL-3.0）
- 整合分支：`integration/open-source-fusion`（未合并 `main`）
- 上游：`https://github.com/RushB-fr/freekiosk`
  - 稳定版 `v2.2.0`，commit `bc2e9bc9299c0c7ac626d542260576315b19fc88`
  - 主分支 `main`，commit `9b207af9ae3ea5c6a65dbfeddad8e00c0a066082`
  - 许可证：MIT，Copyright (c) 2025 Rushb
- 获取方式：GitHub Archive API 下载 tarball（本机 `git` 协议经代理偶发 504/schannel 中断），解压到仓库外审计目录，逐文件读源码

---

## 1. 源码获取与工程形态判定

FreeKiosk 是 **React Native 宿主工程**，不是纯原生 App：

| 文件 | 大小 | 实际性质 |
|---|---|---|
| `KioskModule.kt` | 107 KB | `@ReactMethod` 桥接层，混有原生 DPM 逻辑与 JS 胶水 |
| `MainActivity.kt` | 126 KB | `ReactActivity` 宿主，混有 LockTask 维持逻辑 |
| `BootLockActivity.kt` | 29 KB | 纯原生开机锁屏 Activity |
| `DeviceAdminReceiver.kt` | 6.3 KB | 纯原生 DeviceAdmin 回调 |
| `ScreenController.kt` | 9.4 KB | 纯原生屏幕控制 |
| `LockTaskOverview.kt` | 2.7 KB | **仅 main 有，v2.2.0 无**，Lock Task 状态概述辅助类 |

**结论**：只有「与 `DevicePolicyManager` / `Activity` / `WindowManager` 直接相关的原生片段」值得移植；RN 桥接、Promise 回调、JS 业务层全部不移植。

---

## 2. Device Owner / Lock Task 完整调用链（源证据）

### 2.1 `KioskModule.startLockTask`（约 L677–800，v2.2.0）

```
startLockTask(externalAppPackage, allowPowerButton, allowNotifications,
              allowSystemInfo, allowEmergencyCall, promise)
  └─ if (dpm.isDeviceOwnerApp(pkg))
       ├─ whitelist = [own] + external + managedApps + printSpooler
       │              + (allowEmergencyCall ? emergencyDialerPackages : [])
       │              + (opt-in USB ? "com.android.systemui" : [])
       │              + (opt-in NFC ? "com.android.nfc" : [])
       ├─ if (SDK_INT >= P /*28*/)
       │    ├─ flags = LOCK_TASK_FEATURE_GLOBAL_ACTIONS          // 默认开
       │    ├─ if (!allowPowerButton) flags &= ~GLOBAL_ACTIONS    // 屏蔽电源菜单
       │    ├─ if (allowSystemInfo)   flags |= SYSTEM_INFO
       │    ├─ if (allowNotifications) flags |= NOTIFICATIONS | HOME  // HOME 是系统强制要求
       │    ├─ if (screenLockCompat && isDeviceSecure) flags |= KEYGUARD
       │    └─ dpm.setLockTaskFeatures(admin, flags)
       ├─ dpm.setLockTaskPackages(admin, uniqueWhitelist)
       ├─ activity.startLockTask()
       ├─ dpm.setScreenCaptureDisabled(admin, !allowScreenshot)
       ├─ BootReceiver.updateDeBootFlag(ctx, true)               // 写 DE 开机标记
       └─ dpm.setMasterVolumeMuted(admin,false) + 解静音 4 个音频流（Samsung 修复）
     else if (externalAppPackage != null)  → 跳过（无 DO 无白名单，pinning 会挡住外部 App）
     else                                  → activity.startLockTask()  // 仅屏幕固定
```

### 2.2 `LockTaskCompat.kt`（关键兼容点）

```kotlin
fun readPackages(dpm, admin): Array<String>? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) dpm.getLockTaskPackages(admin) else null
```

注释明确写出：`getLockTaskPackages` 自 **API 26** 才存在，`setLockTaskFeatures` 自 **API 28**；minSdk 24 设备上调用前者抛 `NoSuchMethodError`，而 **`Error` 不会被 `catch (e: Exception)` 捕获**，会直接崩溃。

> 这是本轮最有价值的单点发现：FamilyGuard 原代码在 `engageLock` / `enforceLockPolicies` 中无条件调用 `setLockTaskFeatures`，在 Android 7.x 上会直接 `NoSuchMethodError` 崩溃（被 `runCatching` 捕获了 `Throwable`? 原代码是 `runCatching`，能捕获 `Error`，但仍会静默失败且每次巡检重复抛）。现改为显式 API 28 门槛。

### 2.3 `LockTaskOverview.kt`（仅 main）

全文 2.7 KB，内容为 Lock Task 模式的状态概述与兼容说明辅助方法，**没有新增任何 `DevicePolicyManager` 调用**。因此不移植 —— 它不提供 FamilyGuard 缺失的能力。

---

## 3. `lockNow()` 实际实现与系统锁屏兼容

### 3.1 关屏（`KioskModule.turnScreenOff`，约 L1231–1275）

```
markDeliberateScreenOff(ctx)                      // 告知 ScreenStateReceiver 这是主动关屏
if (isDeviceOwner || isAdminActive) {
    wakeLock.release(); dpm.lockNow()             // 注释明确：DO 与 DA 都可用 lockNow
} else if (SDK_INT >= P && a11y running) {
    AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN // 无障碍兜底
} else {
    window.screenBrightness = 0.001f              // 最后手段：调暗但保活
}
```

### 3.2 亮屏（约 L1180–1210）与 Keyguard 顺序

```
KeyguardHelper.applyShowWhenLocked(activity)      // API 27+ setShowWhenLocked
keyguardManager.requestDismissKeyguard(activity, null)
保持 FLAG_KEEP_SCREEN_ON
恢复亮度 BrightnessPrefs.applyToWindow(...)
```

`KeyguardHelper.allowShowWhenLocked()` 的规则值得注意：

```kotlin
fun allowShowWhenLocked(context) =
    !(readScreenLockCompatFlag(context) && isDeviceSecure(context))
```

即：**若用户开启了「系统锁屏兼容」且设备设有 PIN/图案/密码，则不让 Kiosk 盖在锁屏之上**，避免绕过凭据直接进入 Kiosk。这条规则与 FamilyGuard 的「恢复密码 + 家人审批」模型同向，因此采纳其**判断方向**。

### 3.3 对 FamilyGuard 的适配（实际代码）

`LockMachineActivity.onCreate` 新增：

```kotlin
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
    setShowWhenLocked(true)
    setTurnScreenOn(true)
}
```

保留原有 `window.addFlags(FLAG_SHOW_WHEN_LOCKED | FLAG_TURN_SCREEN_ON | FLAG_KEEP_SCREEN_ON | FLAG_SECURE)` 以兼容 API 24–26。

非 DO 分支保留既有的保守顺序（这是 FamilyGuard 早已实现的，FreeKiosk 印证了必要性）：
`launchLockScreen()` → 600 ms 后 `dpm.lockNow()`，且 `unlock()` 会 `cancelPendingLockNow()`，`Runnable` 内还会二次检查 `isLocked`，杜绝「刚解开又被锁上」。

---

## 4. Home / Recents / 通知栏 / 状态栏 / 导航限制

| 管控面 | FreeKiosk 手段 | FamilyGuard 采纳情况 |
|---|---|---|
| HOME | 不授予 `LOCK_TASK_FEATURE_HOME`；DO 下 `addPersistentPreferredActivity` 指向 kiosk Activity；启用 `LockHomeAlias` | ✅ 已采纳（既有 `LockHomeAlias` + 不授 HOME） |
| Recents | Lock Task 模式下系统天然屏蔽；`excludeFromRecents="true"` + `taskAffinity="com.neubofy.veto.locktask"` | ✅ 已采纳（Manifest 已改 taskAffinity） |
| 通知栏 | 不授 `LOCK_TASK_FEATURE_NOTIFICATIONS`（若授则必须同时给 HOME） | ✅ 采纳，并写进 `featureFlags()` 单测 |
| 状态栏 | `dpm.setStatusBarDisabled(admin, true)`（DO 专属） | ✅ 既有实现保留 |
| 电源菜单 | 不授 `LOCK_TASK_FEATURE_GLOBAL_ACTIONS` | ✅ 采纳（`blockPowerMenu = true`） |
| 导航手势 | Lock Task 本身不屏蔽手势，靠「非白名单包无法启动」+ 本 App 入口守卫 | ✅ 二者都做（FamilyActivity/FamilyMapActivity/PermissionCenterActivity 均已加锁机守卫） |
| 无障碍 | FreeKiosk 在 `BootReceiver` 中**自动重开无障碍** | ❌ **不移植**：违反 FamilyGuard 安全红线（禁止无障碍自动授权） |

---

## 5. 重启后锁机恢复

### 5.1 FreeKiosk 机制

```
BootReceiver (BOOT_COMPLETED / LOCKED_BOOT_COMPLETED)
  ├─ readScreenLockCompatFlag / updateDeBootFlag / isDeviceSecure
  ├─ 读持久化 kiosk 标记（AsyncStorage + SharedPreferences DE 镜像）
  └─ 启动 BootLockActivity
        ├─ dpm.setLockTaskPackages(admin, whitelist)     // L182
        ├─ dpm.setLockTaskFeatures(admin, features)      // L210
        └─ startLockTask()                               // L214
```

`BootLockActivity` 还有 3 处 `stopLockTask()`（L310 / L348 / L453）用于失败回退与正常退出。

### 5.2 FamilyGuard 现状与适配

FamilyGuard 的锁机标记 `store.isLocked` 存在 **DP（Direct Boot）** prefs，并由 `FamilySystemReceiver` 监听 `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED`，`isLocked` 时先 `engageLock()`。这与 FreeKiosk 的 DE 标记镜像同构，**无需改造**。

差异（已在文档如实标注）：FamilyGuard 的 Ed25519 私钥、白名单、Outbox 在 CE 存储，**重启后未完成首次解锁前无法收网络指令**，只能执行 DP 本地锁机策略。FreeKiosk 是数字标牌场景，无此约束。

---

## 6. Android 版本与 OEM 兼容

| 版本 / OEM | FreeKiosk 处理 | FamilyGuard 落地 |
|---|---|---|
| Android 7.0–7.1（API 24–25） | `LockTaskCompat.readPackages` 返回 null，避免 `NoSuchMethodError` | `LockTaskPolicy.MIN_SDK_LOCK_TASK_FEATURES = 28`，低于 28 不调 `setLockTaskFeatures` |
| Android 8.0–8.1（API 26–27） | `getLockTaskPackages` 可用（26+）；`setShowWhenLocked` 需 27+ | `setShowWhenLocked` 加 `SDK_INT >= O_MR1` 判断；旧版保留 window flag |
| Android 9+（API 28+） | 完整特性位控制 | 完整特性位控制 |
| Samsung / OneUI | Lock Task 会静音音频流 → `setMasterVolumeMuted(false)` + 解静音 4 路流 | **未移植**：FamilyGuard 的警报走独立 `SirenService`（`mediaPlayback` 前台服务），不进 Lock Task 音频抑制面；如真机复现再补 |
| 无 DO 的普通设备 | `startLockTask()` 退化为屏幕固定 | 保留既有 `isLockTaskPermitted` 判断，非 DO 不强行 `startLockTask` |
| 无 PIN 的锁屏 | `KeyguardHelper.dismissIfInsecure()` 用 `requestDismissKeyguard` 清掉仅需滑动的锁屏 | **未移植**：FamilyGuard 锁机页本就要盖在锁屏之上，不需要 dismiss |

---

## 7. 许可证核查

| 组件 | 许可 | 结论 |
|---|---|---|
| FreeKiosk | MIT，Copyright (c) 2025 Rushb | 与 GPL-3.0 兼容，可并入 |
| React Native | Apache-2.0 | 未使用其代码 |
| AndroidX | Apache-2.0 | 与 GPLv3 兼容 |

处理方式：`NOTICE` 增加 FreeKiosk 章节，`docs/open-source-intake/THIRD_PARTY_LICENSES.md` 收录 MIT 全文与适配范围，并在该文件中**逐项列出未移植内容**，避免版权边界含糊。

---

## 8. 实际代码改动（4 个文件 + 1 个新测试）

| 文件 | 改动 |
|---|---|
| `family/core/PolicyRules.kt` | **新增 `object LockTaskPolicy`**：`FLAG_*` 常量、`MIN_SDK_LOCK_TASK_FEATURES = 28`、`EMERGENCY_DIALER_CANDIDATES`、`featureFlags()`、`whitelist()`、`shouldDisableKeyguard()` |
| `family/lock/LockController.kt` | 新增 `emergencyDialerPackages()` / `lockTaskWhitelist()` / `lockTaskFeatures()`；`engageLock` 与 `enforceLockPolicies` 改用白名单与特性位；`setLockTaskFeatures` 加 API 28 门槛 |
| `family/ui/LockMachineActivity.kt` | `onCreate` 增加 API 27+ `setShowWhenLocked` / `setTurnScreenOn`；新增「紧急呼叫 110」按钮（`ACTION_DIAL tel:110`） |
| `NOTICE` | 新增 FreeKiosk MIT 归属、适配范围、未移植清单 |
| `app/src/test/.../LockTaskPolicyTest.kt` | **新增 6 个纯 JVM 测试**：API 28 门槛、电源菜单屏蔽、Keyguard 可选、NOTIFICATIONS 强制 HOME、白名单去重保序、紧急拨号器候选非空 |

---

## 9. 安全红线落实

| 红线 | 落实证据 |
|---|---|
| **不禁用紧急呼叫** | `EMERGENCY_DIALER_CANDIDATES` 中**仅加入本机真实已安装**的拨号器（`getPackageInfo` 探测）；锁机页提供「紧急呼叫 110」入口；`LockTaskPolicyTest.emergency_dialer_candidates_present` 断言候选表非空且含 `com.android.phone` |
| **不用本机 PIN 替代家人审批** | FreeKiosk 的「管理员 PIN 直接退出 Kiosk」**未移植**；解锁仍只认 `RecoveryManager`（恢复密码 → 申请 → 他人签名批准）或白名单成员远程签名 `unlock` |
| **不自动开无障碍** | FreeKiosk `BootReceiver` 中 DO 自动重开无障碍的实现**未移植**；FamilyGuard 无障碍仍必须用户手动开启 |
| **不虚报 DO 能力** | `LockPolicyRules.level()` 区分 `DO` / `DA_ONLY` / `NONE`，锁机页徽标按真实能力显示文案 |
| **不整包复制** | 仅 3 个原生策略方法 + 1 个锁机页增强，RN 桥接/WebView/云管理/Overlay/ScreenCapture 全部未引入 |

---

## 10. 测试与验证

| 项 | 结果 |
|---|---|
| `LockTaskPolicyTest`（纯 JVM） | 6／6 通过 |
| 全量单元测试 | **117 项，0 失败、0 错误、0 跳过**（BUILD SUCCESSFUL） |
| `compileDebugKotlin` | BUILD SUCCESSFUL |
| `assembleDebug` + `assembleRelease` | 均 BUILD SUCCESSFUL |
| 中继服务端回归 | 15 项 OK（未受本轮影响） |
| APK 签名 | v2 `Verifies`，证书 SHA-256 `2fcb1e22…`（与已装真机同证书） |

---

## 11. 尚未真机验证（如实标注）

| 项 | 原因 |
|---|---|
| DO 模式 Lock Task 真机防退出 | 当前只连到 1 台真我 RMX2200（Android 10，非 DO）；红米存在多用户/手机分身，`dpm set-device-owner` 不可用，需无账号无多用户设备 |
| 非 DO 的 `lockNow` + Keyguard 在 ColorOS/MIUI 的时序 | FreeKiosk 源码注释亦标明依赖机型行为；FamilyGuard 采用保守顺序（先拉起 → 600ms 后 lockNow → 执行前二次查 isLocked → 解锁时取消），需逐机型确认 |
| 紧急拨号器白名单在真机的实际可拨性 | 需在 DO 锁定态下真机拨测；代码层面已保证只加入真实安装的拨号器包 |

以上三项均未声称通过。
