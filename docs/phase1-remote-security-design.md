# Phase 3 远程安全、锁机恢复与 8/9 权限确认：审计结论与冻结技术契约

- **文档性质**：Phase 3 冻结文档（Frozen Specification）。冻结后任何实现卡不得擅自修改签名、字段、枚举、正则、超时与错误码。
- **代码底座**：Veto（GPL-3.0），包名 `com.neubofy.veto` 不变，根目录 `LICENSE` 保持 GPL-3.0。
- **工作分支**：`phase1/permission-and-recovery-foundation`（禁止切分支、禁止直接改 `main`）。
- **版本标识**：`versionCode 110` / `versionName "1.1.0"`（仅改版本号，不新增任何 Gradle 依赖）。
- **路径约定**：下文相对路径均相对仓库根 `veto-family/`；Android 源码根为 `app/src/main/java/com/neubofy/veto/`。

---

## 四条全局铁律

1. **简洁复用、不过度封装**：优先复用现有 `CryptoBox`、`FamilyStore`、`PasscodeGate` 等能力；**不新增 `app/build.gradle` 依赖**（公网中继只用 JDK `HttpsURLConnection`，服务端只用 Python 3.10+ 标准库）。
2. **中文注释只在关键逻辑**：安全守卫、加密派生、退避/去重、非 DO 锁机兜底等关键逻辑写简明中文注释，不写流水账注释。
3. **契约冻结不得偏离**：本文第二部分冻结签名/字段/枚举/协议格式不得擅改；跨卡衔接消歧仅见第三部分（均不改动冻结签名）。
4. **交付必须落盘**：代码、测试、脚本、配置样例与文档必须真实写入工作区对应文件；禁止只给片段或口头说明。

**Git 纪律（冻结）**：所有开发卡**不要执行 `git commit`、`git push`**，不要切分支、不要合并 `main`，改动保留在工作区，由主理人审查后统一提交。

---

# 第一部分：源码审计结论（原文要点）

以下审计结论由 solution-architect 基于当前分支源码核实产出，原样收录。

## 一、八项通信审计根因（逐条带证据）

### 1. 离线消息队列：只有“借道成员手机同步”的局域网接力 Outbox，无可靠公网离线队列
- 位置：`family/core/FamilyEngine.kt` `readOutbox/writeOutbox/addToOutbox`（L547–593）、`sendCommand`（L604–620）、`buildSyncData`（L689–743）、`processVerifiedSyncData`（L778–811）、`runSyncRound`（L848–884）；`family/ui/FamilyActivity.kt` L797。
- 根因：直连 `PeerBroadcaster.sendEnvelopeDirect` 失败才写入 CE SharedPreferences `family_engine_state` 的 `outbox_json`。投递与清除都依赖目标/中间成员能通过已知 HTTP URL 直连互相同步：跨移动网络/不同 Wi-Fi（NAT 后无公网入站、无 Tailscale）时 URL 不可达，Outbox 永远送不出去。UI Toast 却写“任何联网/碰到成员立即锁死”，与事实不符。次要问题：`buildSyncData` L693–697 把全部目标 outbox 信封放进给任意对端的响应（params 明文泄露给对端）；清理依赖对端回传 `executed` 列表（L775–776），不经直接互同步的第三方接力清理不掉；每 target 超 30 条静默丢最旧（L590）；`sendCommand` 默认 `ttlSec=3600L` 导致锁机指令可排队 1 小时；Outbox 在 CE 存储，重启未首次解锁前不可读；`runSyncRound` 串行遍历最多 30 个 URL（单 URL connect 3.5s + read 20s + ping 探测），全不通时一轮最坏阻塞约 10 分钟，拖垮 `FamilyLinkService` 15s/30s 同步循环。

### 2. 家庭成员在线状态：只看本地 `liveInfo.lastSeenMs`（90s），来源单一，UDP 在线不计入、无服务端在线来源
- 位置：`family/ui/FamilyActivity.kt` 成员卡 `now - live.lastSeenMs < 90_000L`；`family/core/FamilyMapModel.kt` L76；`FamilyEngine.kt` `processVerifiedSyncData`（L826–845）、`handlePing`（L158–173）；`family/core/EvidenceRepo.kt` `acceptZipBundle`（L67–72）；`family/net/LanDiscovery.kt` `nearbyDevices`（L113–120）；`family/service/FamilyLinkService.kt` `checkSilentPeers`（L347–358）。
- 根因：`liveInfo.lastSeenMs` 只在收到签名 `sync` 或证据包时更新；`/api/v1/ping` 和 `/api/v1/command` 不更新。`LanDiscovery` 每 3s 收到 UDP 广播只更新自己的 15s `nearbyDevices` 列表，不回写 `store.liveInfo`——因此同 Wi-Fi 下即使 UDP 广播正常，只要 HTTP 18765 直连同步失败（AP 隔离/端口或地址过期），UI 仍显示“离线”。失联告警（>150s）只对 locked/guardActive 成员触发一次。没有任何公网中继在线/心跳时间来源。

### 3. 换 Wi-Fi：地址自学习依赖未签名广播且 URL 残留/顺序无序；换网事件不唤醒直连或中继通道
- 位置：`family/net/LanDiscovery.kt`（`buildBeacon` L122–133、`handlePacket` L135–168）、`family/net/NsdHelper.kt`（L59–76）、`family/core/FamilyStore.kt`（`learnPeerUrls` L329–340、`urlsForPeer` L363–366、`normalizeUrl` L382–388）、`family/triggers/TriggerCoordinator.kt`（`registerNetworkWatcher` L222–241、`evaluateNetwork` L243–289）。
- 根因：UDP 18888 beacon 是**未签名 JSON** 且 `familyId` 公开，同局域网攻击者可伪造 beacon 向 `peer_urls_map` 投毒学习 URL（直连 DoS/重定向；指令因验签不能被伪造执行）。`learnPeerUrls` 用 `HashSet` 累积后 `take(8)`，新 URL 不保证排在前面，换 Wi-Fi 后旧 IP 残留。`normalizeUrl` 正则不支持路径前缀（`https://域名/relay`）和 IPv6。`TriggerCoordinator` 的 `NetworkCallback` 只触发取证/公网 IP 刷新，不主动唤醒同步或中继重连；切到蜂窝网后手机在 NAT 后，入站 18765 无法被外部连入。

### 4. 拔 SIM 与移动网络：静态与动态接收器规则不一致导致空卡槽误锁；拔卡后无网络只能靠本地规则
- 位置：`family/receiver/FamilySystemReceiver.kt`（L48–59）、`family/triggers/TriggerCoordinator.kt`（`SimStateHandler` L178–203、`evaluateSimSwap` L205–220）、`family/outbound/OutboundNotifiers.kt`（`uploadEncryptedBundleToServer` L122–147）。
- 根因：Manifest 静态接收器收到 `ABSENT` 直接按 `sim_lock_auto`（默认 `"1"`）自动锁机，**没有“曾插过卡/其他卡槽有卡”判断**，双卡手机空副卡槽易误锁；动态 `SimStateHandler` 虽有 `sim_ever_present`/`stillHasAnySim` 防空卡保护，但两处同时执行会重复触发锁与取证。拔 SIM 后移动数据断开，若 Wi-Fi 也不可用设备彻底离线：本地防拔卡锁可执行，但任何公网指令（含公网中继）都无网络可达，只能等网络恢复后补投未过期指令。另：`custom_evidence_server` 上传证据 zip 虽用 AES-GCM(`mediaKey`) 加密，外层 `summary` 明文含精确坐标/SSID/公网 IP（L141）。

### 5. 锁屏（含 Direct Boot）：锁机标志在 DP 可预解锁恢复，但身份/白名单/同步引擎在 CE 区，重启未首次解锁前收不到网指令
- 位置：`family/core/FamilyStore.kt`（DP `dpPrefs` L30、`isLocked` L280–282、CE `prefs` 存 `family_id`/`whitelist_json`/`enc_seed` L28/81–115）、`family/service/FamilyLinkService.kt`（L77–115 `initializeFullComponents` 需 `isUserUnlocked`）、`family/receiver/FamilySystemReceiver.kt`（L27–45）、`AndroidManifest.xml`（`directBootAware` L107–128）。
- 根因：`isLocked` 持久化 DP 且开机广播/服务预解锁循环能恢复 DO 锁机策略（这部分正常）；但 Ed25519 私钥种子、白名单、familyId 都在 CE 存储，未首次解锁时 `FamilyEngine`（HTTP 服务/LAN 发现）和任何公网中继客户端都不会启动，公网指令无法送达，只有本地 DP 锁机策略生效。

### 6. 后台限制：FGS 保活存在，但精确闹钟可被拒、后台拉 Activity 受 BAL 限制且无 FullScreenIntent 兜底
- 位置：`family/service/FamilyLinkService.kt`（`onTaskRemoved` L210–214、`LockWatchdog.schedule` L392–402、housekeeping `delay(15_000)` L276、通知 PendingIntent 指向 `FamilyActivity` L131–147）、`family/lock/LockController.kt`（`launchLockScreen` L271–278、`enforceLockPolicies` L238–265）、`family/net/FamilyHttpServer.kt`（L35–37、L71）、`family/core/FamilyEngine.kt`（`handleMediaGet` L251–264）。
- 根因：`LockWatchdog` 直接用 `setExactAndAllowWhileIdle`，未检查 `canScheduleExactAlarms()`，Android 12+ 用户撤销精确闹钟权限后抛异常被吞导致不重启。非 DO 时后台靠每 15s `launchLockScreen` 直接 `ctx.startActivity`，受 Android 10+ 后台启动 Activity（BAL）限制且异常被静默吞掉；已有 `USE_FULL_SCREEN_INTENT` 权限却未用 FSI 兜底。另外 `FamilyHttpServer` 声明的 `ThreadPoolExecutor` 从未 `setAsyncRunner`（死代码），响应固定 `Connection: close`；`/api/v1/media` 仅靠 URL token 无信封验签。

### 7. 断网恢复：只有恢复时取证与慢速全量直连同步，无即时通道唤醒、执行前 TTL 复查与投递确认
- 位置：`family/triggers/TriggerCoordinator.kt`（`evaluateNetwork` L280–288）、`family/core/EvidenceHub.kt`（`broadcastZip` L331–335）、`family/core/FamilyEngine.kt`（`executeEnvelopeAsync` L887–900）、`family/core/EvidenceZipCodec.kt`（L40–54）、`family/net/PeerBroadcaster.kt`（L17–28）、`app/src/main/res/xml/network_security_config.xml`（`cleartextTrafficPermitted=true`）。
- 根因：网络恢复只触发一次 `gps_recovered` 取证和慢速 `runSyncRound` 直连，证据直推失败即丢、只能等以后直连 `sync` 差集 `evPush` 补发。`executeEnvelopeAsync` 直接执行不再次核对 `nowMs <= ts + ttlSec*1000`，存在跨过 TTL 执行的窗口。证据 zip 本身未加密（只 manifest 签名）却经 `http://` 直推和 `evPush` 广播，坐标/参数/照片在局域网明文可嗅探。

### 8. 公网中继：确认完全是空缺（无服务端、无 Android 出站客户端），现有“relay/outbox/自定义服务器”都是别的能力
- 位置：`family/core/FamilyEngine.kt` 注释与变量（`relayOffers` L617、`outbox` L778、Tailscale `tailscaleIp` L126–139）、`family/core/Protocol.kt` `allowSyncRelay`（L105–108，仅控制广播 target 放行）、`family/outbound/OutboundNotifiers.kt`（`custom_evidence_server` `/upload`）；仓库外参考：`server_receiver/server_receiver.py`（只处理 `/upload` 证据存盘，L106–120）、`dist/Windows本机按钮面板/panel_core.py`（本地面板作为 peer 直推手机 `/api/v1/command`，L945）。
- 根因：代码中的“relay”只是借道另一台手机 `/api/v1/sync` 搬运 outbox，不是公网服务器；`custom_evidence_server` 只上传加密证据不投递指令；Tailscale 依赖外部组网且无中继服务。因此必须本轮真正交付可运行的 `relay-server/`（纯标准库 + SQLite 队列 + HTTPS 长轮询）和 Android 主动出站客户端，不能拿接口或旧证据上传冒充公网服务。

### 审计附加安全前提（5 条）
1. **`/api/v1/join` 自签邀请码伪造入白名单**（`FamilyEngine.kt` L335–379 + `Protocol.kt` `InvitePayload.verify` L369–388）：只用邀请内自带 `inviterPubB64` 自证签名、未校验 `activeInvites`（L281 写入从未读取）且未校验 `inviterId` 为本机/可信成员，`familyId` 又可从公开 ping 获取，同 LAN 攻击者可自签 invite 加入白名单并拿到 `mediaKey`/口令哈希。
2. **重放不持久**：`EnvelopeVerifier.usedCmdIds` 纯内存（`Protocol.kt` L91–134），`FamilyStore.claimCmdOnce`（L416–426）满 20 条才写盘，进程重启后 TTL 内可重放最近指令。
3. **本机 UI 免密解锁绕过**：`FamilyActivity` `onCreate`/`onNewIntent`/`onResume` 无 `isLocked` 守卫，`isSelf` 点“解锁”直接 `runAction("unlock")`（L800、L834–840）；而常驻通知/告警通知 PendingIntent 均指向 `FamilyActivity`。
4. **家庭口令哈希全家共享经明文 HTTP 同步**（`pass`/`set_pass_hash`），`CryptoBox.pbkdf2Hash` 仅 12,000 次迭代，可离线爆破弱口令。
5. **`CryptoBox.kt` 用 `java.util.Base64`（API 26+）**，未开 desugaring，`minSdk 24` 在 Android 7.0/7.1 有 `NoClassDefFoundError` 风险。（本轮作为已知残留风险如实记录，不在各开发卡中擅自扩大修改范围。）

---

## 二、三大问题根因

### 1. 锁机退出根因（底部手势回桌面、最近任务、返回、通知栏进其他功能）
- **非 DO 根本没进 Lock Task Mode**：`LockMachineActivity.lockIntoTask`（L304–312）要求 `dpm.isLockTaskPermitted` 为 true 才 `startLockTask()`，非 DO 恒 false；`LockController.engageLock`（`LockController.kt` L144–167）的 `setLockTaskPackages`、启用 HOME 别名、DO 策略全在 `if (isDeviceOwner)` 内。非 DO 只剩普通 Activity + 15s 一次的后台重拉（受 BAL 限制）。
- **非 DO 从不调用系统锁屏 `lockNow()`**：`LockController` 全文件无 `dpm.lockNow()`（尽管 `device_admin_policy.xml` 有 `<force-lock/>`），退出锁机页后没有系统锁屏 PIN 兜底（若用户无 PIN 直接暴露桌面）。
- **DO 下被自己包内 Activity 与任务栈配置绕过**：`setLockTaskPackages` 放行整个 `app.packageName`，本包所有 Activity 都能在锁任务白名单内启动；`LockMachineActivity` 配了 `taskAffinity=""`（Manifest L89）+ `FLAG_ACTIVITY_NEW_TASK` 易形成独立任务栈；`FamilyLinkService.baseNotification`（L133）、`postLocalAlert`（L385）、`EvidenceHub`（L40）的 PendingIntent 全部指向 `FamilyActivity`，而 `FamilyActivity` 的 `onCreate`/`onNewIntent`/`onResume` 都不检查 `store.isLocked`，锁机时点通知/桌面图标即可进入完整主界面，再点本机“解锁”直调 `runAction("unlock")` 自解锁（`FamilyActivity.kt` L800、L834–840；`FamilyEngine.kt` L925–928）。
- **按键与手势覆盖不全**：`onBackPressed`（`LockMachineActivity.kt` L350–353）只拦返回键；手势 HOME/最近任务不走返回键，`KEYCODE_APP_SWITCH` 常由 SystemUI 消费不下发 Activity；`onKeyUp`（L373–378）不看 `isLocked` 无条件吞音量键。
- **无障碍只是不完整的补丁且主动闪桌面**：`A11yRules.kt` 只拦固定 8 个设置包、`systemui/android` 部分类名弹窗与下拉栏，不拦桌面 Launcher/浏览器/其他 App，且用户可关无障碍；`FamilyA11yService.kt` L139–145 处理 `BOUNCE_SETTINGS_TO_LOCK` 时先 `BACK` 再 `GLOBAL_ACTION_HOME` 再拉锁机页，主动把 Launcher 切前台。
- **恢复时延与持久化**：`isLocked` 本身在 DP `.commit()` 能跨重启/熄屏保持（`FamilyStore.kt` L280–282），但 `SCREEN_ON`（`TriggerCoordinator.kt` L143–145）只触发取证不立即拉锁屏，后台重拉间隔 15s 且受 BAL 拦截，熄屏亮屏后最长可露出其他界面约 15s。
- **能力边界结论**：普通 Device Admin 只能 `lockNow()` 与设备管理允许的能力，不能禁 HOME/最近任务/状态栏或 Lock Task；只有 Device Owner 才能 Lock Task Mode + `setLockTaskPackages`。方案不得冒充 DO，也不能用无障碍自动点系统授权绕过。

### 2. 恢复密码/审批流程根因
- **功能从未实现**：全仓无专用恢复密码或申请审批代码。现有本机解锁只有 `LockMachineActivity.tryLocalUnlock`（L282–302）校验 `FamilyStore.verifyPasscodeLocal`（`FamilyStore.kt` L247–255）成功即直接 `LockController.unlock` **本机自批直解**；网络解锁只有 `FamilyEngine.runAction("unlock")`（L925–928）收到白名单签名 `unlock` 信封直接 `LockController.unlock`。不存在申请状态机、广播给其他成员、非本机白名单成员审批守卫、防重放持久化闭环、并发批准去重、拒绝/取消/超时与重启会话恢复。
- **为什么不能用原家庭口令替代专用恢复密码**：家庭口令是全家共享的同一个 salt/hash（`FamilyStore` L247–277），通过 `buildSyncData` 的 `pass` 字段（`FamilyEngine.kt` L737）与 `set_pass_hash`（L974–976）同步到所有成员机（且走明文 HTTP），KDF 只有 PBKDF2 12,000 次迭代（`CryptoBox.kt` L82）。任何成员手机都持有该哈希，用它在本机直接解锁既不满足“本机输入密码不能自批”，也不安全。因此必须引入本机私有（仅存 DP、永不同步哈希）的专用恢复密码，本机验证正确只提交 `requestId` 解锁申请，必须由另一台白名单成员设备用自己的 Ed25519 私钥签名批准后才执行 `LockController.unlock`。

### 3. 九大类权限恒 7/9 根因
- **代码其实已有手动确认持久化，但 UI 确认按钮永远渲染不出来（直接根因）**：`PermissionCatalog.kt` L180–198、L212–219、L276–279 已实现 `MANUAL_CONFIRMED` 和 `confirmedTimestamp`（存 `perm_manual_confirm_<CAT>`），已确认时 `GrantState.MANUAL_CONFIRMED.countsAsReady = true`（`PermissionModels.kt` L27）。但 `PermissionCenterActivity.renderCategories`（`PermissionCenterActivity.kt` L222–246）**每张卡片只渲染一个按钮 `nextSub`**，子项列表行（L195–219）只是无点击事件的纯 TextView。同时 `PermissionCatalog.evaluateVendorAutostart`（L201）和 `evaluateMiuiBgPopup`（L221）未确认时把 `nextSub` 设为 `sub`（`requestKind = VENDOR_SETTINGS_PAGE`“去设置页”），已确认后又设为 `confirmSub`（此时 `requestKind = NONE` 不显示按钮）。结果唯一带 `MANUAL_CONFIRM_MARK` 的 `confirmSub` 没有任何入口可点，用户永远触发不了 `markManualConfirmed`。
- **为什么恰好是 7/9**：在小米/红米上，第 8 类 `VENDOR_AUTOSTART` 适用且第 9 类 `MIUI_BG_POPUP` 适用（`PermissionPolicyEngine.supportsMiuiBgPopup` 仅 xiaomi 为 true，`PermissionModels.kt` L114–118），两者都停在 `MANUAL_CONFIRM_NEEDED`（`countsAsReady=false`），前 7 类全开时 `computeReadyStats`（`PermissionModels.kt` L138–142）就绪数恒为 7/9。（若不在前 7 类全开的设备上则可能更低；非小米设备第 9 类为 `NOT_APPLICABLE` 不计分母。）
- **跳设置回来不自动标已开 + 诚实边界现状缺失**：现有 `confirmedTimestamp` 只存一个时间戳（`putSetting`），没有记录 `lastVisitedMs`（无法识别确认后又进过设置页），没有显示确认时间的文案，没有“重置确认/确认未开启”入口。`aggregateCategory`（`PermissionModels.kt` L126）在所有子项 ready 时把 `overall` 汇总为 `GRANTED`，把“手动确认开启”显示成了普通“已开启”；`PermissionCenterActivity` banner（L86、L146）和 `buildSummaryText`（`PermissionCatalog.kt` L272–273）笼统宣称“撤销权限也会立即识别”，但第 8、9 类无系统查询 API，撤销无法被普通 API 感知，清除应用数据会清空确认记录——这些都必须如实说明，绝不虚报。

---

# 第二部分：冻结契约摘要（完整保存，不得擅改）

## 2.1 中继选型、传输与加密

- **选型**：公网中继客户端 = HTTPS POST `/v1/send` + HTTPS 长轮询 POST `/v1/poll`（JDK `HttpsURLConnection`，`Connection: close`，connectTimeout 8s，普通读超时 15s，长轮询 `(waitSec+10)*1000`ms，长轮询 `waitSec=25`）；不引入 OkHttp/WebSocket/任何新 Gradle 依赖。服务端 = 顶层目录 `relay-server/` Python 3.10+ 纯标准库（`ThreadingHTTPServer` + `sqlite3` WAL + `Condition` 长轮询 + `ssl` 可选证书），零 pip 依赖。中继盲转发 AES-GCM 密文，不存私钥/`mediaKey`/明文密码/证据文件。
- **外层 `RelayPacket`**：`{"v":1,"msgId":"...","familyId":"...","targetId":"M_...","sentAtMs":ms,"expiresAtMs":ms,"enc":"base64(iv):base64(ct)"}`；`enc` 内层是原 `CommandEnvelope` JSON 字符串，用 AES-256-GCM 加密，key = HMAC-SHA256(key=base64Decode(mediaKey), msg=UTF8("FG_RELAY_AES_V1")) 的 32B Base64。外层不含明文 action/params/senderId。信封 `FCMD1` canonical 与 Ed25519 签名保持不变。

## 2.2 中继服务端契约（`relay-server/relay_server.py`）

- **SQLite DDL**：`messages(family_id TEXT, target_id TEXT, msg_id TEXT, enc TEXT, sent_at_ms INTEGER, expires_at_ms INTEGER, PRIMARY KEY(family_id,target_id,msg_id), CHECK(expires_at_ms>sent_at_ms)) WITHOUT ROWID` + 索引 `(family_id,target_id,expires_at_ms,sent_at_ms)`。
- **时间与幂等**：服务端用自己的时钟 `expiresAtMs = serverNowMs + ttlSec*1000`，`ttlSec` 整数 `1..3600`；`INSERT OR IGNORE` 幂等（重复 `msgId` 返回 `duplicated:true` 和首次 `expiresAtMs`）。
- **校验正则与上限**：
  - `targetId` 禁止 `*`，正则 `^[A-Za-z0-9_-]{1,64}$`；
  - `msgId` 正则 `^[A-Za-z0-9_-]{8,64}$`；
  - `enc` 正则 `^[A-Za-z0-9+/=]+:[A-Za-z0-9+/=]+$` 且长 `1..64000`；
  - body 上限 `128000` B。
- **配额与限流**：队列上限单 target `100` / 全局 `20000`（满 `429 queue_full`）；IP 令牌桶 `20r/s` 突发 `60`（超 `429 rate_limited`）。
- **鉴权与 family 隔离**：除 `GET /healthz` 外必须 `Authorization: Bearer <token>`（用 `hmac.compare_digest` 比对），`allowed_family_ids` 非空时限制 `familyId`（否则 `403 family_forbidden`）。
- **接口**：
  - `GET /healthz` -> `{"ok":true,"service":"familyguard-relay","version":"1.0.0","timeMs":...,"tls":bool}`（无需 token）。
  - `POST /v1/send` 请求 `{"familyId","targetId","msgId","ttlSec","enc"}` -> `{"ok":true,"msgId","duplicated":false,"expiresAtMs"}`。
  - `POST /v1/poll` 请求 `{"familyId","memberId","waitSec","ackIds":[...最多200],"presenceMemberIds":[...最多50]}`：
    - 处理 ACK（只删 `family_id`+`target_id=自己`+`msg_id IN ackIds`）；
    - 刷新内存 `presence[(fid,mid)] = serverNow`（poll 到达瞬间刷新；`/v1/presence` 查询**不**刷新查询者）；
    - 查未过期 `ORDER BY sent_at_ms,msg_id LIMIT 20`；有则立即返回，无则 `Condition` 等到新消息/超时/被同 `(fid,mid)` 新 poll 顶替（旧 poll 返回 `superseded:true`、空消息，客户端收到后延迟 2s 再开下一轮）。
    - 消息 at-least-once（ACK 才删除）。200 返回 `{"ok":true,"serverTimeMs":...,"superseded":bool,"messages":[{"msgId","familyId","targetId","sentAtMs","expiresAtMs","enc"}],"presence":{"M_x":{"online":bool,"lastSeenAgoMs":ms}}}`（从未 poll 过的成员不出现在 map；`online = now-lastPoll<=60000ms`）。`waitSec` 服务端钳 `0..25`。
  - `POST /v1/presence` 请求 `{"familyId","memberIds":[...0..50]}` -> `{"ok":true,"serverTimeMs":...,"presence":{...}}`。
- **路径前缀**：可选 `--prefix`（如 `/fg`）：客户端 `baseUrl + path`，服务端先去掉 prefix 再路由。
- **令牌桶错误码补充**：鉴权失败 `401`；body 超限 `413`；字段/正则/`ttlSec` 校验失败 `400`；队列满 `429 queue_full`；限流 `429 rate_limited`（错误响应含 `{"ok":false,"error":"<code>"}` 便于客户端与测试判定）。

## 2.3 客户端发送/接收/在线规则（`RelayManager` 遵循）

- **发送 Outbox**：发送先存 DP `relay_outbox_v1`（`OutboxQueue`，持久化 `commit()` 后再发）-> POST `/v1/send` 收到 `200 && ok` 即移除本地项（此后由中继 at-least-once 负责）；`400/403/413` 丢弃并审计一次；`401` 暂停发送直到配置变更并暴露状态文本；`429/5xx`/异常保留并指数退避。
- **`BackoffPolicy.nextDelayMs(failCount, jitterFactor=1.0)`**：`failCount<=0` 返回 `0`；序列 `failCount=1..8` 在 `jitter=1.0` 时严格为 `2000,4000,8000,16000,32000,60000,60000,60000`（即 `min(60000, 2000 shl min(failCount-1,5)) * jitterFactor`）。
- **唤醒**：收到新指令或网络恢复用 conflated `Channel` 立即唤醒。
- **ACK**：长轮询维护内存 `pendingAckIds`（上限 500，每批最多带 200 个，HTTP 200 后移除该批）；每条消息无论成功/重复/验签失败/解密失败/过期都加入 `pendingAckIds`；收到消息后若 `pendingAckIds` 非空可立即发 `waitSec=0` 快速 ACK。
- **presence 合并**：收到 presence 更新 `liveInfo[mid].lastSeenMs = maxOf(old, nowLocal-lastSeenAgoMs)`（节流 30s 持久化）。

## 2.4 纯 JVM 冻结签名（全部纯 JVM 可测，不得引用 `android.os.Build`）

### `core/ReplayBook.kt`（包 `com.neubofy.veto.family.core`）
```kotlin
class ReplayBook(entries: Map<String,Long> = emptyMap()) {
    fun claim(senderId: String, cmdId: String, retainUntilMs: Long, nowMs: Long): Boolean
    // 同 key 未过期 false；已过期允许并更新；成功立即返回由调用方持久化
    fun snapshot(): Map<String, Long>
    fun prune(nowMs: Long)
    companion object { const val MAX_ENTRIES = 10_000 }
}
```
- 存储键 `"$senderId:$cmdId"`，保留窗口 `max(nowMs, env.ts + env.ttlSec*1000) + 300_000`。
- `FamilyStore.claimCmdOnce` 改为 DP JSON `replay_book_v1` + `commit()` 原子写成功才算认领成功（替换原满 20 条才 apply 写盘）。`FamilyStore` 需额外暴露 `fun dpPrefs(): SharedPreferences` 或等价内部方法供中继/恢复模块读写 DP。

### `core/OutboxQueue.kt`（包 `com.neubofy.veto.family.core`）
```kotlin
data class OutboxItem(val msgId: String, val targetId: String, val packetJson: String, val expiresAtMs: Long)
class OutboxQueue(
    initial: List<OutboxItem> = emptyList(),
    val maxPerTarget: Int = 100,
    val maxTotal: Int = 500
) {
    fun enqueue(item: OutboxItem): Boolean
    // msgId 去重，超限先淘汰该 target 最旧或全局最旧
    fun due(nowMs: Long, limit: Int = 20): List<OutboxItem>
    // 只含 expiresAtMs>nowMs 且按时间 FIFO
    fun remove(ids: Collection<String>): Int
    fun pruneExpired(nowMs: Long): Int
    fun all(): List<OutboxItem>
}
object BackoffPolicy {
    fun nextDelayMs(failCount: Int, jitterFactor: Double = 1.0): Long
}
```

### `core/PresencePolicy.kt`（包 `com.neubofy.veto.family.core`）
```kotlin
object PresencePolicy {
    const val ONLINE_TIMEOUT_MS: Long = 60_000L
    fun isOnline(nowMs: Long, lastSeenMs: Long): Boolean // lastSeenMs>0 && nowMs-lastSeenMs<=60000
    fun mergeLastSeen(aMs: Long, bMs: Long): Long
}
```

### `core/PolicyRules.kt` 内新增纯对象 `LockPolicyRules`（不单独建文件）
```kotlin
object LockPolicyRules {
    fun level(isDo: Boolean, adminActive: Boolean): String // "DO" | "DA_ONLY" | "NONE"
    fun labelForLevel(level: String): String
    fun shouldRedirectActivity(isLocked: Boolean, isLockActivity: Boolean): Boolean // isLocked && !isLockActivity
}
```

### `net/RelayModels.kt`（包 `com.neubofy.veto.family.net`）
```kotlin
data class RelayPacket(
    val v: Int = 1,
    val msgId: String,
    val familyId: String,
    val targetId: String,
    val sentAtMs: Long,
    val expiresAtMs: Long,
    val enc: String
) {
    fun toJson(): JSONObject
    fun sendBody(ttlSec: Int): JSONObject // 含 familyId,targetId,msgId,ttlSec,enc
    companion object { fun fromJson(o: JSONObject): RelayPacket }
}
object RelayCrypto {
    fun relayKeyB64(mediaKeyB64: String): String
    fun encryptInner(mediaKeyB64: String, plainJson: String): String
    fun decryptInner(mediaKeyB64: String, enc: String): String
}
// AES-256-GCM 128bit tag 12B IV，enc 格式 "ivB64:ctB64"；复用 CryptoBox.aesEncrypt/aesDecrypt/hmacSha256B64（已核为纯 JVM）
object RelayUrlRules {
    fun normalize(baseRaw: String, allowInsecureHttp: Boolean): String?
}
// https 允许；http 仅当 localhost/127.*/10.*/192.168.*/172.16..31.* 或 allowInsecureHttp=true；
// 拒绝 @ userinfo、query、fragment；去末尾 `/`；支持路径前缀。
```
- **全部纯 JVM 可测，不得引用 `android.os.Build`。**

## 2.5 `net/RelayManager.kt`（Android 单例，`RelayManager.get(ctx)` 或 object 自定）

必须暴露：
```kotlin
fun start()
fun stop()
fun onNetworkAvailable()
fun kickPoll()
fun statusText(): String
fun testConnection(onResult: (String) -> Unit)
fun enqueueEnvelope(env: CommandEnvelope, targetIds: List<String>): Boolean
var incomingHandler: ((CommandEnvelope) -> Boolean)?
```
- `enqueueEnvelope`：把同一签名内层 JSON 分别按 targetId 加密成外层包入 DP `OutboxQueue` 并唤醒发送（sender 由 `FamilyEngine` 签好单个 target 或多个 target 逐 target 签名调用）。
- `incomingHandler`：参数为已验 Ed25519/TTL/白名单且完成持久重放认领的信封，返回是否处理成功（接线分工见第三部分消歧第 4 条，严禁双重 `claimCmdOnce`）。
- **运行条件**：仅当 `store.isUserUnlockedNow()` 且 `relay_url`/`relayToken` 非空且已加入家庭时运行。
- **TLS 与证书 pin**：`https` 用系统信任；若 `relay_cert_sha256`（64hex）非空则使用只信任 leaf cert SHA-256 == pin 的 `X509TrustManager`（`HostnameVerifier` 接受，因 pin 绑定证书）。
- **错误处理**：401 置错误状态并暂停发送；superseded 等 2s 再 poll。

## 2.6 `recovery/RecoveryModels.kt`（纯 JVM，包 `com.neubofy.veto.family.recovery`）

### 状态与模型
```kotlin
enum class RecoveryState {
    LOCKED, RECOVERY_PASSWORD_VERIFIED, UNLOCK_REQUEST_PENDING,
    UNLOCK_REQUEST_APPROVED, UNLOCK_EXECUTED
}
```
- `RecoverySession(state, requestId="", createdAtMs=0L, expiresAtMs=0L, approvedBy="", approvedCmdId="", approvedAtMs=0L, rejections: List<String> = emptyList(), lastBroadcastMs=0L, lastOutcome="NONE", lastOutcomeAtMs=0L, lastOutcomeBy="")`（`state` 类型 `RecoveryState`，首参），含 `toJson(): JSONObject` / companion `fromJson`。
- `sealed class RecoveryEffect`：`BroadcastRequest(requestId)`、`BroadcastCancel(requestId)`、`ExecuteUnlock(approvalCmdId)`、`PersistOnly`（数据类或 object 合理定义）。
- `ReduceResult(session, effects: List<RecoveryEffect>, trace: List<RecoveryState>)`。
- `object RecoveryReducer` 方法：
  - `onPasswordVerified(session, nowMs, newRequestId)`
  - `onPasswordFailed(session, nowMs)`
  - `onApproval(session, selfMemberId, activeMemberIds, approverId, approverCmdId, requestId, nowMs)`
  - `onReject(session, selfMemberId, activeMemberIds, rejectorId, requestId, nowMs)`
  - `onCancel(session, nowMs)`
  - `onTick(session, nowMs)`
  - `onLockEngaged(nowMs)`
  - `onUnlockDone(session, nowMs)`
  - `restoreOnBoot(session, nowMs, isDeviceLocked)`：APPROVED 且 `isDeviceLocked` -> 返回 session APPROVED + effect `ExecuteUnlock(approvedCmdId)`；已解锁则 `UNLOCK_EXECUTED`；PENDING/VERIFIED 未过期保持/收敛 PENDING，过期回 `LOCKED(EXPIRED)`。

### 状态规则
- `REQUEST_TTL = 600_000ms`、`RESEND_INTERVAL = 30_000ms`。
- 密码正确 -> trace 含 `LOCKED/... -> RECOVERY_PASSWORD_VERIFIED -> UNLOCK_REQUEST_PENDING`，生成 `requestId`，effect `BroadcastRequest`，**绝不直接 ExecuteUnlock**。
- PENDING 下 30s 内重复正确密码：不广播、不换 id、不延时；`>=30s` 重广播同 `requestId`、原 `expiresAtMs`（更新 `lastBroadcastMs=nowMs`）。
- 过期后再验证密码：先过期落 `LOCKED` 再创建新申请。
- `onApproval` 硬性守卫：`approverId != selfMemberId && approverId in activeMemberIds && session.state == UNLOCK_REQUEST_PENDING && requestId 非空且相等 && nowMs < session.expiresAtMs`（注意 `nowMs == expiresAtMs` 视为过期失效，走 `onTick` -> `LOCKED`/`EXPIRED`）-> state `APPROVED`、effect `ExecuteUnlock(approverCmdId)`；`onUnlockDone` -> `UNLOCK_EXECUTED`；已非 PENDING 再来批准一律忽略无 effect。
- `onReject` 只加 `rejections` 保持 PENDING，不阻止他人批准。
- `onCancel` -> `LOCKED`（`lastOutcome="CANCELLED"`）清 `requestId` 并 effect `BroadcastCancel(旧requestId)`（若有）。
- `onLockEngaged` -> 干净 `LOCKED`。

### `RecoveryPasswordGate`（放 `RecoveryModels.kt`）
- PBKDF2WithHmacSHA256 `120_000` 次，密码 `8..64` 位，salt `16B`，失败每满 5 次冻结 `min(1800, 60*2^((fail/5)-1))` 秒，常量时间比较。
- 签名：
  - `class RecoveryPasswordGate(saltB64: String, hashB64: String, iterations: Int = 120_000, failCount: Int = 0, lockedUntilMs: Long = 0L)`：`fun verify(plain: String, nowMs: Long): GateOutcome`
  - `data class GateOutcome(val saltB64: String, val hashB64: String, val iterations: Int, val failCount: Int, val lockedUntilMs: Long, val result: PasscodeGate.Result, val success: Boolean)`（复用 `PasscodeGate.Result.Success/Wrong/Frozen`，实际位置 `core/Protocol.kt`，见第三部分第 1 条）
  - companion `create(plain: String): RecoveryPasswordGate`
- **永不同步 salt/hash，密码永不出机。**

### `RecoveryInboxRules`（纯 JVM，同文件 `RecoveryModels.kt`）
- 条目：`RecoveryInboxItem(requestId, requesterId, requesterName, reason="recovery_password", requestedAtMs, expiresAtMs, senderCmdId)`。
- 规则：同 `requestId` 去重（不同 `senderCmdId` 重发不重复建卡）；校验 `senderId == requesterId` 且 `requesterId` 在白名单（activeMemberIds）且非本机；cancel 只删匹配 `requesterId + requestId`；清理过期；上限 50。

## 2.7 `recovery/RecoveryManager.kt`（Android 单例 `RecoveryManager.get(ctx)`）

- `fun interface RecoveryTransport { fun sendTo(targetMemberId: String, action: String, params: Map<String, String>, ttlSec: Long): Boolean }`
- `var transport: RecoveryTransport?`
- 方法：
  - `hasRecoveryPassword(): Boolean`
  - `setRecoveryPassword(oldPlain: String?, newPlain: String): String`（未锁且用户已解锁；已设置须验旧密码；返回 `""` 成功或中文错误）
  - `submitRecoveryPassword(plain: String): String`（在调用方工作线程跑 120k PBKDF2；`synchronized` 锁内读会话 -> reducer -> DP `recovery_session_v1` `commit` 成功后才执行 effects；`onPasswordVerified` 除走 reducer 外还需执行 gate 更新 fail/salt/hash）
  - `cancelPendingRequest()`
  - `approveInbox(requestId: String, approve: Boolean): String`（向目标 `requesterId` 发 `recovery_unlock_approval`/`reject` params `requestId`+`decision`，`ttlSec=300`，本地移除收件箱卡）
  - `onLockEngaged()`
  - `restoreAndTick()`
  - `handleRecoveryEnvelope(env: CommandEnvelope): Boolean`（处理 `recovery_*` 四种 action；request 校验 `params["requesterId"] == env.senderId`；approval 要求 `env.senderId != myMemberId` 且本地白名单有效，调 reducer 提交后执行 `LockController.unlock(app, false)` 与 `onUnlockDone` commit）
  - `onRemoteMemberUnlock(env: CommandEnvelope)`（其他成员直接签名 `unlock` 视为直接批准：校验 `env.senderId != myId` 且白名单有效 -> 锁机中则直接 `LockController.unlock` + 审计）
  - `inboxItems(): List<RecoveryInboxItem>`
- 收件箱存 CE prefs `recovery_inbox_v1`，读时清过期。入站新申请发高优先级通知（点击打开 `FamilyActivity` 并带 extra `open_recovery_inbox=1`，若本机自身处于锁机态则守卫会重定向锁机页）。

## 2.8 `Protocol.kt` 与 `FamilyEngine` 统一入口/路由

### `Protocol.kt`
- `EnvelopeVerifier.verify(...原有参数顺序..., checkReplay: Boolean = true)`（`checkReplay` 放参数列表末尾给默认值），`usedCmdIds` 仅在 `checkReplay=true` 时读写（默认行为不变保住旧测试）。
- 新增硬边界：`ttlSec in 1L..86400L`、`cmdId` 匹配 `^[A-Za-z0-9_-]{8,64}$`、`nonce` 匹配 `^[A-Za-z0-9_-]{12,64}$`（先检查旧测试用的 cmdId/nonce 长度，若旧测试 nonce 短于 12 则只要求非空且 `<=64`，不得破坏旧测试；已核查 `py_vector.json` nonce `nonce_fixed_py_001` 长 17 合规，`ProtocolCryptoTest` 的 `cmdId="fresh1"` 用例只断言 `Reject` 故 8..64 不破坏旧测试）。

### 中继 action 与 TTL / 引擎入口（B2）
- 新统一入口 `FamilyEngine.sendSignedEnvelopeTo(targetId: String, action: String, params: Map<String, String>, ttlSec: Long): Boolean`（LAN 直连 + 中继 `RelayManager` 双通道；返回是否至少进入一个可用通道）。
- `FamilyEngine.acceptAndDispatchEnvelope(env: CommandEnvelope): String?`（返回 `null` 表示接受/已入执行，非 `null` 为拒绝原因；内部 `EnvelopeVerifier.verify(..., checkReplay=false)` -> `store.claimCmdOnce(senderId, cmdId, retainUntilMs)` 原子持久认领 -> 分发；`/api/v1/command` 也改调它；`executeEnvelopeAsync` 执行前再查 `nowMs <= env.ts + env.ttlSec*1000`，过期不执行）。
- **`lock`**：`sendCommand` 对 `lock` 强制 `ttlSec` 有效值 = `min(请求的 ttlSec, 120L)`、默认 `120`，过期绝不执行。
- **`unlock`**：网络来源且 `env.senderId != myMemberId` 且白名单有效 -> `RecoveryManager.onRemoteMemberUnlock(env)`；本机 UI `FamilyActivity.sendLocalAction("unlock")` 硬编码拒绝，本机按钮不执行 unlock。
- **`peer_heartbeat`**：params `battery,locked,sirenOn,guardActive`（可选 `lat,lon,accuracy`），`ttlSec=60`，免 `TaskRegistry`/免 `audit`，仅更新 `liveInfo[senderId].lastSeenMs=now` 等并节流写盘；发送侧在 `FamilyLinkService` housekeeping 按锁机/警戒 `15s`、平时 `30s` fan-out 给所有其他白名单成员。
- **恢复四种 action**：`recovery_unlock_request`（ttl 600，params `requestId,requesterId,requesterName,requestedAtMs,expiresAtMs,reason="recovery_password"`）、`recovery_unlock_approval`（ttl 300，`requestId,decision="approve"`）、`recovery_unlock_reject`（ttl 300，`requestId,decision="reject"`）、`recovery_unlock_cancel`（ttl 300，`requestId`）全部走 `RecoveryManager.handleRecoveryEnvelope` 且免 `TaskRegistry`。广播由发送端 fan-out 给 `activeMembers.keys - myMemberId` 逐个调用 `sendSignedEnvelopeTo`。
- **修高危 `/api/v1/join`**：`handleJoin` 额外要求 `inv.inviterId == store.myMemberId() && inv.inviterPubB64 == store.pubKey() && activeInvites[inv.token] == inv.expMs`（`activeInvites` 持久化到引擎私有 prefs JSON，重启加载并清理过期），非本机签发邀请一律 `403`。
- **`buildSyncData` / `runSyncRound`**：`directForPeer` 只含发给请求方 `peerId` 的信封；`runSyncRound` 串行最多 30 URL 改为小并发（如最多 6 并发 + 总体 `withTimeoutOrNull(25_000)`）。

## 2.9 锁机防退出契约

- **DO**：保留 `setLockTaskPackages(arrayOf(packageName))`、`setLockTaskFeatures(LOCK_TASK_FEATURE_NONE)`（不得再附加允许逃逸的 flag）、禁 keyguard/状态栏/用户限制；Manifest `LockMachineActivity` 的 `taskAffinity` 改 `com.neubofy.veto.locktask`（去掉空串），`onNewIntent`/`onStart` 也 `lockIntoTask()`，`onKeyUp` 非锁机不吞键；`FamilyA11yService` 的 `BOUNCE_SETTINGS_TO_LOCK` 去掉 `GLOBAL_ACTION_HOME`。
- **非 DO**：绝不调用 DO API、绝不 `setKeyguardDisabled(true)`；激活 DA 时补 `dpm.lockNow()` 保持系统 Keyguard（注意不要把锁机页压灭，以 `lockNow()` 在屏幕已亮后触发系统锁屏底层锁定、页面 `showWhenLocked` 显示在上层为准，实现为 engageLock 非 DO `launchLockScreen(app)` 后延迟 300ms `dpm.lockNow()` 或直接 `lockNow` 后 `launchLockScreen`，避免 UI 不显示；并在文档/注释诚实说明真机未测 ROM 时序），加高优先级 `FullScreenIntent` 通知兜底拉锁机页（复用 `USE_FULL_SCREEN_INTENT`）。
- **入口守卫**：`FamilyActivity`（onCreate buildRoot 前、onNewIntent、onResume）、`FamilyMapActivity`、`PermissionCenterActivity` 在 `store.isLocked` 时重定向 `LockController.launchLockScreen` + `finish()`（`PermissionCenterActivity` 属 B1B，其余属 B2）；锁机态常驻/告警通知 PendingIntent 指向 `LockMachineActivity`（`FamilyLinkService` 由 B2 改）。
- **循环与触发**：`FamilyLinkService` 加锁机专用 3s 循环调 `LockController.enforceLockPolicies`；`TriggerCoordinator` `ACTION_SCREEN_ON` 若 `store.isLocked` 立即 `LockController.enforceLockPolicies`；`LockWatchdog.schedule`（位于 `FamilyLinkService.kt` L392）在 API31+ 无精确闹钟权限时降级 `setAndAllowWhileIdle`。
- **`LockController` 新增**：`fun lockCapabilityLevel(ctx: Context): String`（用 `LockPolicyRules.level`）与 `var onLockEngagedCallback: (() -> Unit)?`（engageLock 末尾触发调 `RecoveryManager.onLockEngaged()`）。UI 徽标按 `DO/DA_ONLY/NONE` 显示真实能力文案。

## 2.10 恢复密码 UI 与 `FamilyActivity` / `FamilyMapModel`

- **锁机页（B1B）**：输入框改「本机专用恢复密码」提示、按钮「提交解锁申请」，后台线程调 `RecoveryManager.submitRecoveryPassword` 后清空输入框，状态定时显示会话状态/剩余有效期/批准人/拒绝数/取消按钮（PENDING 时显示），未设恢复密码时提示「请联系家人远程解锁」。家庭口令不再用于本机锁机页直解。
- **`FamilyActivity`（B2）**：
  - 设置区新增本机专用恢复密码设置/修改入口；
  - 主界面（非锁机态）显示 `inboxItems()` 审批卡（批准/拒绝按钮）与 `open_recovery_inbox` extra 处理；
  - 设置「直连网络」卡新增「公网中继（跨网必备）」配置：URL、令牌（密文）、可选证书 SHA-256 pin、允许联调 HTTP 开关（默认关，开启显示警告）、保存、测试连接（调 `RelayManager.testConnection`）、状态文本；
  - 成员卡本机解锁改为引导提示，远程其他成员解锁用 `ttlSec=120` 并诚实 Toast（“已发出签名解锁指令，目标在线收到后执行”）；
  - 锁机失败 Toast 改诚实文案（局域网直连或公网中继在线可达、指令 120 秒有效）。
- **在线状态**：统一 `PresencePolicy.isOnline`（60s），`FamilyMapModel` 同步改（B2）。

## 2.11 第 8/9 类权限手动确认

- **`PermissionModels.kt`（B0）**：
  - 新增 `RequestKind.MANUAL_CONFIRM_RESET`；
  - `data class ManualConfirmRecord(val confirmedAtMs: Long = 0L, val lastVisitedMs: Long = 0L)`；
  - `object ManualPermissionRules { fun onVisited(rec, nowMs): ManualConfirmRecord; fun onConfirmed(rec, nowMs): ManualConfirmRecord; fun onReset(): ManualConfirmRecord; fun isConfirmed(rec): Boolean = rec.confirmedAtMs > 0L && rec.lastVisitedMs <= rec.confirmedAtMs }`；
  - `aggregateCategory`（即 `PermissionPolicyEngine.aggregateCategory`）全 ready 且含 `MANUAL_CONFIRMED` 时 `overall = MANUAL_CONFIRMED`（纯 GRANTED 仍 `GRANTED`）；
  - 新增 `computeReadyBreakdown(categories): Triple<Int, Int, Int>`（放 `PermissionPolicyEngine`）返回 `(系统检测 GRANTED 就绪数, MANUAL_CONFIRMED 就绪数, 适用类别总数)`，`computeReadyStats` 保持原签名/分母口径。
- **`PermissionCatalog.kt`（B1B）**：
  - 存储键 `perm_manual_confirm_<CAT>` 值改 JSON `{"confirmedAtMs":...,"lastVisitedMs":...}`，兼容读旧纯数字字符串（解析为 `confirmedAtMs=s, lastVisitedMs=0`）；
  - cat8/9 在适用时子项固定提供：`sub`（`VENDOR_SETTINGS_PAGE` “去系统设置页手动开启”，始终显示）、`confirmSub`（`MANUAL_CONFIRM_MARK`，始终显示按钮，已确认时 detail 显示确认时间，若再次访问过显示需重新确认）、`resetSub`（`MANUAL_CONFIRM_RESET` “未开启 / 重置确认”，仅 `isConfirmed` 时放进列表）；
  - 启动设置 Intent 真正 `startActivity` 成功（含回退系统应用详情页成功）后立刻 `onVisited` 持久化；`MANUAL_CONFIRM_MARK` 调 `onConfirmed`；`MANUAL_CONFIRM_RESET` 调 `onReset`。
- **`PermissionCenterActivity.kt`（B1B）**：
  - 按钮区遍历 `catState.subItems.filter { it.requestKind != RequestKind.NONE }` 每个子项渲染一个按钮（不再只渲染 `nextSub` 一个按钮！），`MANUAL_CONFIRM_RESET` 文案与点击分支补上；
  - 摘要显示 `R/T（系统检测 S + 手动确认 M）`；
  - banner 明确写第 1～7 类系统 API 实时检测、第 8/9 类无公开查询 API 仅以手动确认与确认时间为准、清除数据或再次进设置页需重新确认；
  - 轮询/onResume 只读不写确认状态；
  - 本页守卫：`store.isLocked` 时重定向 `LockController.launchLockScreen` 并 `finish()`（与入口守卫契约一致，不破坏权限页普通使用）。

## 2.12 其他集成与配置存储（除注明外均 B2）

- `TriggerCoordinator` `NetworkCallback.onAvailable` 调 `RelayManager.onNetworkAvailable()`；`ACTION_SCREEN_ON` 若 `store.isLocked` 立即 `LockController.enforceLockPolicies`。
- `FamilySystemReceiver` 的静态 SIM `ABSENT` 分支补与 `TriggerCoordinator` 一致的防空卡误锁判断（`sim_ever_present == "1"` 或当前插着 SIM 才允许自动锁）。
- `FamilyStore.urlsForPeer/learnPeerUrls` 修复 `HashSet.take(8)` 随机丢新 URL（改 `LinkedHashSet` 新 URL 优先）（B0 改 `FamilyStore.kt` 时一并落地）。
- `FamilyStore` 中继配置方法（B0）：
  - `getRelayBaseUrl(): String`
  - `setRelayConfig(baseUrl: String, token: String, certSha256: String, allowInsecureHttp: Boolean)`（token 非空才用 `KeystoreBox` 加密覆盖 CE `enc_relay_token`）
  - `relayToken(): String`
  - `relayCertSha256(): String`
  - `allowInsecureRelayHttp(): Boolean`
  - （baseUrl/pin/allowInsecure 存设置，token 绝不用 `getSetting` 明文镜像 DP）
- `OutboundNotifiers.uploadEncryptedBundleToServer` 明文 `summary` 改固定占位字符串，新加 `encryptedSummary`（用现有 `mediaKey` AES 加密原 summary JSON，签名/hash 字段算法不变，保证既有 `server_receiver.py` 兼容）。
- `.gitignore` 加 `relay-server/data/`、`relay-server/relay_config.json`、`relay-server/__pycache__/`、`*.pyc`。
- `README.md` 补 15 行左右公网中继部署、恢复密码审批流程与诚实边界（并修正 README 开头过时的“无障碍自动代开权限”描述为 Phase 1 手动授权，这是顺手修文档矛盾）。
- `app/build.gradle` 仅改 `versionCode 110`、`versionName "1.1.0"`，不加依赖。

---

# 第三部分：跨卡一致性消歧（不改动冻结签名）

为保证 B0/B1A/B1B/B2 并行后一次接通，以下实现细节作为冻结补充解释（与上文签名完全一致）：

1. **`PasscodeGate` 实际位置**：源码核实位于 `core/Protocol.kt`（`com.neubofy.veto.family.core.PasscodeGate`），嵌套类型为 `PasscodeGate.Result.Success`（object）、`Result.Wrong(val remainingUntilFreeze: Int)`、`Result.Frozen(val remainSeconds: Long)`；构造参数为 `(saltB64, hashB64, failCount=0, lockedUntilMs=0L)`。`RecoveryPasswordGate` 直接复用该 `PasscodeGate.Result`，不移动 `PasscodeGate` 类。`CryptoBox.pbkdf2Hash(passcode, saltB64, iterations)` 支持传入 `iterations=120_000`，`CryptoBox.constantTimeEquals` 用于常量时间比较，`CryptoBox.newSaltB64()` 生成 16B salt，`CryptoBox.hmacSha256B64(keyBytes, msg)` 与 `aesEncrypt/aesDecrypt` 均可直接复用。
2. **`FamilyStore.dpPrefs()` 与 `claimCmdOnce` 兼容**：`FamilyStore` 已有 `private val dpPrefs: SharedPreferences`（属性 getter 为 `getDpPrefs()`，与 `fun dpPrefs(): SharedPreferences` 在 JVM 上不冲突；也可将私有属性改名避免阅读混淆）。`claimCmdOnce` 冻结调用形式为 `claimCmdOnce(senderId, cmdId, retainUntilMs)`，同时 `FamilyEngine.kt` 现有两处 2 参数调用在 B0 阶段不改，因此签名为 `fun claimCmdOnce(senderId: String, cmdId: String, retainUntilMs: Long = 0L): Boolean`：`retainUntilMs <= 0` 时按默认窗口（如 `nowMs + 3_600_000L`）计算，B2 显式传 `maxOf(nowMs, env.ts + env.ttlSec * 1000) + 300_000L`。
3. **`ReplayBook` / `OutboxQueue` / `RecoveryPasswordGate` 确定性语义**：
   - `ReplayBook.claim` 判定过期用 `existingRetainUntil <= nowMs`（到期即过期）；成功后触发 `prune(nowMs)`，超过 `MAX_ENTRIES` 时淘汰 `retainUntil` 最小项。
   - `OutboxQueue` 用内部有序列表记录入队顺序；重复 `msgId` `enqueue` 返回 `false`；超 `maxPerTarget` 先淘汰该 target 最早入队项，超 `maxTotal` 再淘汰全局最早入队项后插入并返回 `true`；`due` 保持入队 FIFO 顺序返回最多 `limit` 条未过期项。
   - `RecoveryPasswordGate.create(plain)` 对长度不在 `8..64` 抛 `IllegalArgumentException`；`verify` 先查冻结期（`nowMs < lockedUntilMs` -> `Frozen` 且不增加失败计数），再比对哈希（长度非法也按一次失败处理），失败计数满 5 的倍数时按公式冻结并返回 `Frozen`（或 `Wrong` 并在下次进入冻结——冻结公式生成 `lockedUntilMs > nowMs` 时返回 `Frozen(remainSeconds)` 语义与现有 `PasscodeGate` 保持一致）。
4. **中继入站重放认领只发生一次**：`RelayManager` 只负责拉取外层消息、`RelayCrypto.decryptInner` 解密成内层 `CommandEnvelope` JSON、解析 `CommandEnvelope`、粗过滤明显不属于本机/本家庭的包，并把每条收到的 `msgId` 放入 `pendingAckIds`；**`RelayManager` 内部不调用 `store.claimCmdOnce` 也不重复验签消费 `usedCmdIds`**。B2 接线 `RelayManager.get(ctx).incomingHandler = { env -> FamilyEngine.get(ctx).acceptAndDispatchEnvelope(env) == null }`（若引擎单例获取方法名不同，以现有 `FamilyEngine` 单例获取方式为准）。`acceptAndDispatchEnvelope` 统一执行 `EnvelopeVerifier.verify(..., checkReplay=false)` -> `store.claimCmdOnce(...)` 原子持久认领 -> 分发。如此满足“进入业务处理时信封已验签、已白名单校验且完成持久认领”，且不会因双重认领把首条指令误判为 `replay_persisted`。
5. **恢复申请通知 extra 统一**：通知点击 Intent 指向 `FamilyActivity`，extra 键统一为 `"open_recovery_inbox"`，写 `putExtra("open_recovery_inbox", true)`（读取端兼容布尔 `true` 或字符串 `"1"`）；若 `FamilyActivity` 处于锁机态守卫，先重定向锁机页并 `finish()`，不展示审批卡。
6. **`RecoveryReducer` 状态与结果表达**：`LOCKED(EXPIRED)` 表示 `state = RecoveryState.LOCKED` 且 `lastOutcome = "EXPIRED"`；`LOCKED(CANCELLED)` 表示 `state = RecoveryState.LOCKED` 且 `lastOutcome = "CANCELLED"`（同时清空 `requestId`）。`ReduceResult.trace` 为本次状态迁移依次经过的 `RecoveryState` 列表（含起点与终点，因此密码验证路径含 `[..., RECOVERY_PASSWORD_VERIFIED, UNLOCK_REQUEST_PENDING]`）。`RecoveryEffect.PersistOnly` 作为纯状态持久化标记（`object PersistOnly : RecoveryEffect()`），`RecoveryManager` 对 reducer 返回的会话在锁内写 DP `recovery_session_v1` 且 `commit()` 成功后才遍历执行非 `PersistOnly` 的 effects；`commit` 失败不执行外部广播/解锁 effects 并返回中文错误。`RecoveryInboxRules` 具体暴露为纯 JVM 方法（建议 `upsertRequest(existing, item, senderId, activeMemberIds, selfMemberId, nowMs): List<RecoveryInboxItem>` 与 `removeCancel(existing, requesterId, requestId, nowMs): List<RecoveryInboxItem>`，或等价清晰签名，返回值满足去重/白名单/非本机/清理过期/上限 50 契约）。
7. **引擎单例与 `FamilyStore` 方法核实**：B2 接线前先读 `FamilyEngine.kt` 头部确认单例获取方法（如 `FamilyEngine.get(ctx)`）及 `PeerBroadcaster.sendEnvelopeDirect` 签名，按现有代码调用，不臆造不存在的签名。

---

# 第四部分：批次与文件独占约束（严格执行）

| 批次 | 卡编号 | 内容 | 并行关系 | 前置 |
|---|---|---|---|---|
| Batch 0 | B0 | 纯 JVM 基础（ReplayBook/OutboxQueue/PresencePolicy/LockPolicyRules/RelayModels/RecoveryModels）+ Protocol 边界与 `checkReplay` + PermissionModels 手动确认规则 + FamilyStore 中继配置/重放账本/URL 顺序/dpPrefs + 8 个新测试文件 | 单卡先行 | 无 |
| Batch 1 | B1A | 公网中继服务端（`relay-server/` 5 文件）+ Android 中继客户端 `net/RelayManager.kt` | 与 B1B 并行，文件零重叠 | B0 完成 |
| Batch 1 | B1B | 恢复密码 Android 适配 `RecoveryManager` + 锁机 `LockController`/`LockMachineActivity` + 权限 `PermissionCatalog`/`PermissionCenterActivity` + `FamilyA11yService`（仅 `BOUNCE_SETTINGS_TO_LOCK` 分支） | 与 B1A 并行，文件零重叠 | B0 完成 |
| Batch 2 | B2 | 引擎路由/双通道/修 join/同步并发/directForPeer、服务与触发器集成、UI 中继配置/审批卡/恢复密码设置/入口守卫、Manifest/版本/README/.gitignore | 单人执行 | B1A、B1B 均完成 |
| Batch 3 | — | 评审、QA、集成验收、统一 commit（由主理人另行派 code-reviewer、qa-verifier、release-integrator） | — | B2 完成 |

所有开发卡**只准新增/修改自己卡内明确列出的文件**，不执行 `git commit`/`git push`/切分支/合并 `main`。
