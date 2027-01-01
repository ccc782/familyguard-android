# 第三方开源组件许可证全文与归属

本文件收录 FamilyGuard 纳入或适配的第三方开源组件的许可全文与版权归属。
FamilyGuard 整体以 **GPL-3.0** 分发（底座 Veto 为 GPL-3.0），下列组件均与 GPL-3.0 兼容。

---

## 1. Veto（底座）

- 来源：https://github.com/neubofy/Veto
- 版本：commit `ec2510d68cdeee9c42b6093f24c82cc9c6c50998`
- 许可：GNU General Public License v3.0
- 版权：Copyright (c) 2026 Neubofy
- 全文见仓库根目录 `LICENSE`（未被修改）

---

## 2. FMD Android / FMD Server / server-protocol

- 来源：
  - https://gitlab.com/fmd-foss/fmd-android （commit `74e4eaeb6f7961bad88d0c346a9d26c21587ac3f`）
  - https://gitlab.com/fmd-foss/fmd-server （commit `2e63dcccc1aa64432a4378c4eab6791a4eadc356`）
  - https://gitlab.com/fmd-foss/server-protocol
- 许可：GNU General Public License v3.0
- 使用方式：Veto 底座衍生自 FMD Android，相关能力已随底座保留。本轮**未复制** FMD 源码新增文件，仅借鉴其服务端机制（设备注册、指令投递 ACK、TTL 清理、在线状态）自行实现于 `relay-server/`。
- 依据 GPL-3.0 第 5 条，FamilyGuard 整体以 GPL-3.0 分发，并保留本归属声明。

---

## 3. FreeKiosk（本轮锁机策略适配来源）

- 来源：https://github.com/RushB-fr/freekiosk
- 版本：稳定版 `v2.2.0`，commit `bc2e9bc9299c0c7ac626d542260576315b19fc88`
- 许可：MIT License
- 版权：Copyright (c) 2025 Rushb

### 适配范围（仅 Android DevicePolicyManager 锁定行为）

1. Lock Task 白名单构建方式（本包 + 紧急拨号器，去重保序）
2. `LOCK_TASK_FEATURE_*` 位运算组合规则（GLOBAL_ACTIONS 默认开、NOTIFICATIONS 必须同时给 HOME、KEYGUARD 可选）
3. `setLockTaskFeatures` 的 **API 28 门槛**（低版本调用抛 `NoSuchMethodError`，`Error` 不被 `catch (Exception)` 捕获）
4. `lockNow()` 与 `showWhenLocked` / Keyguard 的先后兼容顺序
5. 紧急拨号器包名候选表

对应落地文件：
- `app/src/main/java/com/neubofy/veto/family/core/PolicyRules.kt`（`LockTaskPolicy`）
- `app/src/main/java/com/neubofy/veto/family/lock/LockController.kt`
- `app/src/main/java/com/neubofy/veto/family/ui/LockMachineActivity.kt`

### 明确未使用

React Native 桥接层（`KioskModule` 的 `@ReactMethod`、Promise）、WebView 数字标牌、`OverlayService`/`BlockingOverlayManager`/`ScreenCapture`、云管理、`UpdateModule`、`InAppReviewModule`、`CertificateModule`、DO 自动重开无障碍实现、本机管理员 PIN 直接退出 Kiosk、NFC 白名单。

> 特别声明：FreeKiosk 中任何可能阻碍紧急呼叫的配置**一律未采用**。FamilyGuard 反向强化救援能力——锁机状态仍可拨打紧急电话。

### MIT License 全文

```
MIT License

Copyright (c) 2025 Rushb

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## 4. Anti-Theft Android App（风险状态机与加密证据库思路）

- 来源：https://github.com/RaGR/Anti-Theft-Android-App
- 版本：commit `2a0b3b291450d58b0e6d1e780fb2d3823f23a9c5`
- 许可：MIT License
- 版权：Copyright (c) 2025 Ramtin

### 适配范围

- 多信号风险评分与等级阈值思路 → `core/RiskEngine.kt`（重新设计权重与红线，非逐行复制）
- 本地证据加密存储、开机恢复、WorkManager 重试的架构思路 → `core/SecureEventStore.kt`、`workers/EvidenceSyncWorker.kt`

### 明确未移植

紧急号码拨号（IR 110）、语音认证（voice → biometric → PIN）、其 Compose 页面与导航、产品专属流程。

### MIT License 全文

与第 3 节 MIT 全文条款一致，版权行替换为：

```
MIT License

Copyright (c) 2025 Ramtin
```

（其余条款文字完全相同，故此处不重复粘贴；完整文本以该仓库 `LICENSE` 文件为准。）

---

## 5. Google Tink

- 来源：https://github.com/tink-crypto/tink-java
- 产物：`com.google.crypto.tink:tink-android:1.17.0`
- 许可：Apache License 2.0
- 版权：Copyright 2022 Google LLC

### 使用范围

仅使用 `com.google.crypto.tink.subtle.Hkdf` 与 `com.google.crypto.tink.subtle.AesGcmJce` 两个原语，封装在 `crypto/TinkCrypto.kt`：
- `Hkdf.computeHkdf` 做用途隔离密钥派生
- `AesGcmJce` 做证据包二次加密（AAD 绑定用途标签）

**未修改** Tink 源码；未引入 `AndroidKeysetManager`（避免与既有 `KeystoreBox` 形成两套密钥管理）。

### Apache License 2.0 要点

```
Copyright 2022 Google LLC

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

---

## 6. SQLCipher for Android

- 来源：https://github.com/sqlcipher/sqlcipher-android
- 产物：`net.zetetic:sqlcipher-android:4.7.0`（含 `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64` 四套原生库）
- 许可：Zetetic 的 BSD 风格许可（SQLCipher Community Edition）
- 版权：Copyright (c) Zetetic LLC

### 使用范围

`core/SecureEventStore.kt` 使用其 `SQLiteDatabase.openOrCreateDatabase(File, byte[], ...)` 打开加密库，承载：
- `events` 离线安全事件
- `locations` 定位历史
- `evidence_meta` 证据元数据
- `sync_state` 同步任务状态

**未修改** SQLCipher 源码。原生库以预编译 AAR 形式打包。

### 许可要点

SQLCipher Community Edition 采用 BSD 风格许可，允许在保留版权声明与免责声明的前提下自由使用、修改与再分发（包括商业用途）。完整文本见 https://www.zetetic.net/sqlcipher/license/ 与所打包 AAR 内的许可声明。

---

## 7. CameraX / Camera2

- 来源：https://androidx.googlesource.com/platform/frameworks/support （GitHub 镜像 https://github.com/androidx/androidx）
- 产物：`androidx.camera:camera-core/camera-camera2/camera-lifecycle/camera-video/camera-view/camera-extensions:1.5.3`
- 许可：Apache License 2.0
- 版权：Copyright (C) The Android Open Source Project

### 使用范围

未新增代码。工程内相机实现只有一条路径：`family/capture/CaptureEngine.kt`（CameraX `ImageCapture`）＋ `ui/DummyCameraxActivity.kt`（透明 Activity 承载后台拍照）。`camera-camera2` 是 CameraX 的底层后端，属同一实现栈。

**未绕过** Android 相机权限与隐私指示器。

---

## 8. AndroidX WorkManager

- 产物：`androidx.work:work-runtime-ktx:2.11.1`
- 许可：Apache License 2.0
- 版权：Copyright (C) The Android Open Source Project

### 使用范围

新增 `workers/EvidenceSyncWorker.kt`：唯一任务名、`NetworkType.CONNECTED` 约束、指数退避、`ExistingWorkPolicy.REPLACE`。
既有 Veto `workers/TheftLocateWorker.kt`、`workers/CommandExecutionWorker.kt` 保留。
**不承担实时通信**。

---

## 9. 其他参考项目（未使用任何代码）

| 项目 | 许可 | 结论 |
|---|---|---|
| https://github.com/sheyunyang/mobile-device-security | MIT（2026 小螃蟹） | 仅借鉴「黄金一小时」处置优先级概念，未复制代码 |
| https://github.com/taha-lokhan/guardian-device-protection | 未声明许可 | **未使用**：无授权即不可用 |
| https://github.com/StarkAg/guardian | MIT | **未使用**：MQTT/TOTP 协议栈与 Ed25519 `FCMD1` 冲突 |
| https://github.com/norypt-website/norypt-protect | GPL-3.0 | **未使用**：强依赖 root/解锁 |
| https://github.com/samy4samy/flashable-android-rootkit | — | **未使用**：rootkit 需 root/刷机 |
| https://github.com/Dorian399/GreenDotHide | — | **未使用**：隐藏隐私指示器违反 Android 要求 |

---

## 10. 许可证兼容性结论

| 组合 | 兼容性 |
|---|---|
| GPL-3.0 + MIT | ✅ 兼容，MIT 代码可并入 GPL-3.0 作品 |
| GPL-3.0 + Apache-2.0 | ✅ 兼容（Apache-2.0 不与 GPLv2 兼容，但与 GPLv3 兼容） |
| GPL-3.0 + BSD 风格 | ✅ 兼容 |

因此 FamilyGuard 以 **GPL-3.0** 整体分发，并保留全部第三方版权声明。
