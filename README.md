# FamilyGuard（家庭守护）Android

基于开源防盗项目 Veto 二次开发的家庭互助防盗与紧急找回 Android 应用（包名 `com.neubofy.veto`），去除了 Google GMS / Firebase 依赖，全部功能打包在同一个 APK 中。支持中文界面。

## 主要功能

- **第一步：无障碍自动开启全部权限**
  - 主界面只保留「一键开启」「检测开启项是否完成」两个按钮；
  - 开启无障碍后，权限队列按顺序自动跳转系统设置页并代点允许/拨动开关，内部逐项打勾记录，已开项自动跳过，超时自动跳过不卡死；
  - 完成后弹出逐项结果汇总；支持基于屏幕坐标手势（`dispatchGesture`）的兜底点击，兼容 MIUI / HyperOS 自绘开关；
  - 使用开源 **ZXing Android Embedded** 提供原生扫一扫。
- **第二步：建家庭 / 进家庭房间**
  - 支持「建家庭房间（口令）」与「进家庭房间（输入同一口令）」，自动核对局域网邻近、蓝牙链路、口令与设备唯一短编号（Ed25519 签名互绑），无需扫码或粘贴长邀请码；
  - 支持设置家人称谓（爸爸/妈妈/爷爷/奶奶/哥哥/姐姐/弟弟/妹妹）显示在成员列表与地图中；
  - 同 Wi-Fi UDP 广播自动发现一键连接，保留二维码邀请与邀请码粘贴方式。
- **全家实时位置总地图与持续追踪**
  - 高德 JS API 2.0（WebView 内嵌，**无需安装高德地图 App**），用户自己在 App 内填写 Web 端 JS API Key 与安全密钥，自动同步给家庭成员；未填 Key 时内置 Canvas 点位分布兜底；
  - 原生 GPS/网络定位（WGS-84）自动转 GCJ-02 纠偏；支持持续静默追踪位置回传与轨迹绘制。
- **防拆锁机与黄金一小时取证**
  - 「挂失锁机」无二次确认直接下发：黑底红标通报页 + 家庭联系方式 + 家庭口令解锁，锁机期间默认静默追踪不拉警报，最大音量警报独立开关；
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
- **设备管理员（Device Admin）**：可通过无障碍自动激活或装机脚本激活。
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

## 许可说明
底座来源于开源项目 Veto（遵循其原开源许可证），新增家庭互助与防盗模块为自有代码。本软件仅限家庭成员授权设备间互助与防丢防盗用途。

## Phase 1：九大类权限管理系统（分支 phase1/permission-and-recovery-foundation）

安全授权原则：**所有权限均由用户本人手动在系统弹窗或系统设置页确认开启**——禁止无障碍自动点击授权按钮、禁止静默授予运行时权限、无障碍也必须由用户手动进入系统设置开启。

- 新增统一入口 `family/permissions/PermissionCenterActivity`（主界面第 1 步两个入口直达）：
  - 九大类：无障碍服务、基础运行时权限（相机/麦克风/前后台分阶段定位/电话/通知/蓝牙）、电池优化白名单、设备管理员（可选 DO 指引）、勿扰权限、悬浮窗权限、精确闹钟权限、厂商自启动、小米/红米后台弹出界面权限；
  - 实时检测：前台每 2.5 秒 + 从系统设置返回 `onResume` 立即刷新；用户在系统设置撤销权限后状态立即变为未开启；
  - 分版本适配（Android 7.0 / API 24 ～ Android 17）：API 33+ 通知运行时权限与低版本通知总开关分流；API 31+ 蓝牙运行时权限；API 29+ 后台定位严格先前台后后台两阶段；精确闹钟仅 API 31+ 启用；厂商自启动与小米后台弹出界面独立策略与手动确认标记。
- 审计、缺陷清单与分版本方案详见 `docs/phase1-permission-audit-and-design.md`。
