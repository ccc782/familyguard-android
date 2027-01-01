# 功能单元任务卡 · FamilyGuard Phase 3 远程安全、锁机恢复与 8/9 权限确认

- **仓库根**：`C:\Users\xinwang\WorkBuddy\spaces\2026_12_30_21-25-13\antitheft_suite\veto-family`（下表所有文件路径均为相对该根的相对路径）。
- **分支**：当前分支 `phase1/permission-and-recovery-foundation`；**禁止切分支、禁止改 main、禁止 `git commit` / `git push`**（所有改动留在工作区，由主理人审查后统一提交）。
- **冻结设计文档**：`docs/phase1-remote-security-design.md`（审计根因 + 完整冻结契约 + 跨卡消歧）。本文与其不一致处，签名/字段/枚举以冻结契约为准，衔接消歧按本文写明规则执行。

## 四条全局铁律（每张卡都必须遵守）

1. **简洁复用、不过度封装，不新增 `app/build.gradle` 依赖**（唯一允许的 `app/build.gradle` 改动在 B2：`versionCode 110`、`versionName "1.1.0"`，其余依赖一行不动）。公网中继客户端只用 JDK `HttpsURLConnection`，服务端只用 Python 3.10+ 标准库。
2. **中文注释只在关键逻辑**：加密派生、防重放原子认领、审批硬守卫、非 DO `lockNow` 时序、退避与去重等关键处写简明中文注释，不写流水账注释。
3. **契约冻结不得偏离**：严格按冻结签名/字段/枚举/正则/超时实现；纯 JVM 文件严禁 `import android.os.Build` 或其他 Android 类（`org.json` 已有 `testImplementation 'org.json:json:20240303'`，可用于纯 JVM 测试）。
4. **交付必须落盘**：所有代码/测试/脚本/文档写入指定文件，UTF-8 编码；**只准新增或修改本卡「精确文件清单」中列出的文件**，即使发现其他文件有 bug 也只记录并报告主理人，不越界修改（B1A 与 B1B 并行编译若因对方半成品报错，记录现象即可，严禁改对方文件）。

---

## 1. 批次总览

| 批次 | 说明 | 单元数 | 可否并行 | 前置批次 |
|---|---|---|---|---|
| Batch 0 | 公共基础与纯 JVM 契约层（含 `FamilyStore`/`Protocol`/`PermissionModels` 基础改动） | 1（B0） | 单卡先行 | 无 |
| Batch 1 | 公网中继服务端+客户端（B1A）与恢复密码/锁机/权限执行端（B1B） | 2（B1A、B1B） | **可并行，文件零重叠** | Batch 0 完成且单测全绿 |
| Batch 2 | 引擎路由、双通道接线、服务/触发器/UI/Manifest/文档集成 | 1（B2） | 单人执行 | B1A 与 B1B 都完成 |
| Batch 3 | 代码评审、QA 验证、统一 commit/推送（主理人另行派单，不在开发卡内） | 主理人分配 | — | Batch 2 完成 |

## 2. 依赖关系图与文件独占核对

```text
                 [B0 公共基础 + 8 新测试文件]
                    /                  \
                   v                    v
          [B1A 中继服务端+客户端]   [B1B 恢复管理+锁机页+权限UI]
                    \                    /
                     v                  v
                    [B2 引擎/服务/UI/Manifest/文档 集成]
                                   |
                                   v
                       [Batch 3 主理人统一评审/QA/commit]
```

| 文件/目录 | B0 | B1A | B1B | B2 |
|---|---|---|---|---|
| `core/ReplayBook.kt`、`OutboxQueue.kt`、`PresencePolicy.kt`、`PolicyRules.kt`、`Protocol.kt`、`FamilyStore.kt`、`net/RelayModels.kt`、`recovery/RecoveryModels.kt`、`permissions/PermissionModels.kt` + 8 个新测试 | **独占** | — | — | — |
| `relay-server/*`（5 个文件）、`net/RelayManager.kt` | — | **独占** | — | — |
| `recovery/RecoveryManager.kt`、`lock/LockController.kt`、`ui/LockMachineActivity.kt`、`permissions/PermissionCatalog.kt`、`permissions/PermissionCenterActivity.kt`、`a11y/FamilyA11yService.kt` | — | — | **独占** | — |
| `core/FamilyEngine.kt`、`service/FamilyLinkService.kt`、`ui/FamilyActivity.kt`、`ui/FamilyMapActivity.kt`、`core/FamilyMapModel.kt`、`triggers/TriggerCoordinator.kt`、`receiver/FamilySystemReceiver.kt`、`outbound/OutboundNotifiers.kt`、`AndroidManifest.xml`、`app/build.gradle`（仅版本号）、`.gitignore`、`README.md` | — | — | — | **独占** |

> 已核实 `LockWatchdog` 位于 `FamilyLinkService.kt` 内（`object LockWatchdog`，约 L392），归 B2；`LockMachineActivity` 归 B1B，但 `AndroidManifest.xml` 中其 `taskAffinity` 归 B2；`PermissionCenterActivity` 的锁机重定向守卫归 B1B，`FamilyActivity`/`FamilyMapActivity` 守卫归 B2。各归属无交叉。

## 3. 跨卡冻结衔接约定（开发前必读，省去相互询问）

1. **可复用现有纯 JVM 工具（已核实）**：
   - `com.neubofy.veto.family.crypto.CryptoBox`（纯 JVM）：
     - `aesEncrypt(keyB64: String, plain: ByteArray): String`（返回 `"ivB64:ctB64"`，12B IV、128bit tag）与 `aesDecrypt(keyB64, packed): ByteArray`；
     - `hmacSha256B64(keyBytes: ByteArray, msg: String): String`（返回 Base64）；
     - `pbkdf2Hash(passcode: String, saltB64: String, iterations: Int = 12_000): String`（显式传 `iterations = 120_000`）；
     - `newSaltB64(): String`（16B salt）、`constantTimeEquals(a: String, b: String): Boolean`、`b64`/`unb64`、`randomToken(bytes: Int = 16): String`（URL-safe Base64，12 字节随机 -> 16 字符，满足 `cmdId`/`msgId`/`nonce` 长度正则）。
   - `PasscodeGate` 实际定义在 `core/Protocol.kt`（`com.neubofy.veto.family.core.PasscodeGate`），`Result` 分支为 `Result.Success`（object）、`Result.Wrong(val remainingUntilFreeze: Int)`、`Result.Frozen(val remainSeconds: Long)`。
   - `KeystoreBox` 提供 `encryptB64(plain: ByteArray): String` / `decryptB64(packed: String): ByteArray`。
   - `FamilyEngine` 单例：`FamilyEngine.get(ctx: Context): FamilyEngine`；`PeerLiveInfo` 字段：`memberId, deviceName, lastSeenMs, battery, lat, lon, accuracy, publicIp, locked, sirenOn, guardActive, lastReportTs, offlineAlertSent`；`FamilyStore` 有 `getSetting(key, def)` / `putSetting(key, value)` / `liveInfo` / `activeMembers()` / `activePublicKeys()` / `myMemberId()` / `familyId()` / `pubKey()` / `privateSeed()` / `mediaKey`（使用前 grep 确认 `mediaKey` 属性/方法名）/ `audit(...)`。
2. **入站验签与重放认领只发生一次**：`RelayManager` 解密解析出 `CommandEnvelope` 后，不做 `claimCmdOnce`，也不消费 `usedCmdIds`；统一调用 `incomingHandler?.invoke(env)`。B2 将 `incomingHandler` 接为 `{ env -> FamilyEngine.get(app).acceptAndDispatchEnvelope(env) == null }`。每条从 `/v1/poll` 收到的 `msgId`（不论解密/验签/过期/重复/处理成功失败）都加入 `pendingAckIds`。
3. **恢复通知 extra**：统一键名 `"open_recovery_inbox"`，写 `putExtra("open_recovery_inbox", true)`；`FamilyActivity` 读取时兼容布尔 `true` 或字符串 `"1"`。
4. **Android `Context` 获取与包名**：`RecoveryManager`、`RelayManager` 均用 `context.applicationContext`，包名 `com.neubofy.veto.family.recovery` / `com.neubofy.veto.family.net`。

---

# 4. 任务卡

## 【B0】公共基础与纯 JVM 契约层 + Protocol/FamilyStore/PermissionModels 基础扩展

- **所属批次**：Batch 0（先行单卡，B0 全绿后 B1A 与 B1B 才能开工）
- **负责人**：指定 1 名单独开发（公共模块唯一负责人，禁止其他人代写本卡文件）
- **前置依赖**：无
- **并行说明**：执行期间其他开发不得改 Android 主源码中本卡占用的 9 个文件。

### 目标
落地全部纯 JVM 数据结构与策略/状态机（重放账本、发件箱与退避、在线判定、锁能力分级、中继包/加密/URL 规则、恢复状态机/恢复口令门/审批收件箱规则、8/9 手动确认规则），扩展 `Protocol` 硬边界与 `checkReplay` 开关、`FamilyStore` 中继配置与原子持久重放认领/URL 顺序修复、`PermissionModels` 汇总与就绪分解，并用 8 个新测试文件充分覆盖，保证包括旧 62 个测试在内全部通过。

### 输入输出
- **输入**：现有 `CryptoBox`、`Protocol.kt`（含 `PasscodeGate`、`CommandEnvelope`、`EnvelopeVerifier`）、`FamilyStore.kt`（CE `prefs`、DP `dpPrefs`、`KeystoreBox`）、`PermissionModels.kt`（`PermissionPolicyEngine`、`GrantState`、`RequestKind`）。
- **输出**：下述 9 个主源码文件 + 8 个新测试文件落盘；`gradlew.bat testDebugUnitTest --offline` 全绿（旧 62 + 新增测试）。

### 精确文件清单（只允许新增/修改以下文件）
主源码（相对 `app/src/main/java/com/neubofy/veto/family/`）：
1. `core/ReplayBook.kt`（新建，包 `com.neubofy.veto.family.core`）
2. `core/OutboxQueue.kt`（新建，同包）
3. `core/PresencePolicy.kt`（新建，同包）
4. `core/PolicyRules.kt`（修改：在 `package com.neubofy.veto.family.core` 下追加 `object LockPolicyRules`，保留现有内容不动）
5. `core/Protocol.kt`（修改：只改 `EnvelopeVerifier`，不动 `CommandEnvelope` canonical/签名与 `PasscodeGate`）
6. `core/FamilyStore.kt`（修改：`claimCmdOnce`、新增 `dpPrefs()` 与中继配置方法、`learnPeerUrls`/`urlsForPeer` 改 LinkedHashSet 新 URL 优先）
7. `net/RelayModels.kt`（新建，包 `com.neubofy.veto.family.net`）
8. `recovery/RecoveryModels.kt`（新建，包 `com.neubofy.veto.family.recovery`）
9. `permissions/PermissionModels.kt`（修改：`RequestKind` 增枚举值、新增 `ManualConfirmRecord`/`ManualPermissionRules`、`PermissionPolicyEngine` 内改 `aggregateCategory` 与新增 `computeReadyBreakdown`，其余既有 API 不动）

测试文件（全部新建，放在 `app/src/test/java/com/neubofy/veto/family/` 下，**不得修改任何已有测试文件**）：
10. `core/ReplayBookTest.kt`
11. `core/OutboxQueueTest.kt`（同时覆盖 `BackoffPolicy`）
12. `core/PresencePolicyTest.kt`
13. `core/LockPolicyRulesTest.kt`（同时覆盖 `EnvelopeVerifier` 新增硬边界与 `checkReplay` 行为）
14. `net/RelayModelsTest.kt`
15. `recovery/RecoveryReducerTest.kt`（同时覆盖 `RecoveryInboxRules`）
16. `recovery/RecoveryPasswordGateTest.kt`
17. `permissions/ManualPermissionRulesTest.kt`（同时覆盖 `aggregateCategory` 的 `MANUAL_CONFIRMED` 与 `computeReadyBreakdown`）

### 冻结签名与接口契约（一字不差实现）

#### 1) `core/ReplayBook.kt`
```kotlin
class ReplayBook(entries: Map<String, Long> = emptyMap()) {
    fun claim(senderId: String, cmdId: String, retainUntilMs: Long, nowMs: Long): Boolean
    fun snapshot(): Map<String, Long>
    fun prune(nowMs: Long)
    companion object { const val MAX_ENTRIES = 10_000 }
}
```
- 键为 `"$senderId:$cmdId"`；已存在且 `existingRetainUntil > nowMs` 时返回 `false` 且不更新；不存在或已过期（`<= nowMs`）则写入 `retainUntilMs` 并返回 `true`。
- `claim` 成功后内部清理过期项；若总数超 `MAX_ENTRIES`，淘汰 `retainUntil` 最小项至不超过 `MAX_ENTRIES`。`prune(nowMs)` 删除 `retainUntil <= nowMs` 项并执行同样上限收敛；`snapshot()` 返回独立副本（外部修改不影响内部状态）。

#### 2) `core/OutboxQueue.kt`
```kotlin
data class OutboxItem(val msgId: String, val targetId: String, val packetJson: String, val expiresAtMs: Long)
class OutboxQueue(initial: List<OutboxItem> = emptyList(), val maxPerTarget: Int = 100, val maxTotal: Int = 500) {
    fun enqueue(item: OutboxItem): Boolean
    fun due(nowMs: Long, limit: Int = 20): List<OutboxItem>
    fun remove(ids: Collection<String>): Int
    fun pruneExpired(nowMs: Long): Int
    fun all(): List<OutboxItem>
}
object BackoffPolicy {
    fun nextDelayMs(failCount: Int, jitterFactor: Double = 1.0): Long
}
```
- `OutboxQueue` 内部用 `ArrayList`/`LinkedHashMap` 保持入队顺序；`enqueue` 遇重复 `msgId` 返回 `false` 且不改变队列；超 `maxPerTarget` 先淘汰该 `targetId` 最早入队项、仍超 `maxTotal` 再淘汰全局最早入队项后插入并返回 `true`。
- `due(nowMs, limit)` 只返回 `expiresAtMs > nowMs` 的项，按入队 FIFO 顺序最多 `limit` 条；`remove(ids)` 返回实际删除条数；`pruneExpired(nowMs)` 删除 `expiresAtMs <= nowMs` 项并返回删除数；`all()` 返回副本。
- `BackoffPolicy.nextDelayMs`：`failCount <= 0` 返回 `0L`；否则 `val base = minOf(60_000L, 2_000L shl minOf(failCount - 1, 5))`，返回 `(base * jitterFactor).toLong()`（`jitterFactor=1.0` 时 `failCount=1..8` 严格为 `2000,4000,8000,16000,32000,60000,60000,60000`）。

#### 3) `core/PresencePolicy.kt`
```kotlin
object PresencePolicy {
    const val ONLINE_TIMEOUT_MS: Long = 60_000L
    fun isOnline(nowMs: Long, lastSeenMs: Long): Boolean // lastSeenMs > 0 && nowMs - lastSeenMs <= ONLINE_TIMEOUT_MS
    fun mergeLastSeen(aMs: Long, bMs: Long): Long // maxOf(aMs, bMs)
}
```

#### 4) `core/PolicyRules.kt` 中追加
```kotlin
object LockPolicyRules {
    fun level(isDo: Boolean, adminActive: Boolean): String // isDo -> "DO"；否则 adminActive -> "DA_ONLY"；否则 "NONE"
    fun labelForLevel(level: String): String // 三种已知 level 返回诚实中文能力说明（DO 可 Lock Task 防退出；DA_ONLY 仅设备管理员 lockNow 系统锁屏兜底、不能禁 HOME/最近任务；NONE 无设备管理锁机能力），未知 level 给 NONE 文案
    fun shouldRedirectActivity(isLocked: Boolean, isLockActivity: Boolean): Boolean = isLocked && !isLockActivity
}
```

#### 5) `core/Protocol.kt` 的 `EnvelopeVerifier`
- 保持现有参数顺序与名称，末尾追加 `checkReplay: Boolean = true`：
  `verify(env, myFamilyId, myMemberId, activePublicKeysById, nowMs: Long = ..., allowSyncRelay: Boolean = false, checkReplay: Boolean = true): Result`。
- `usedCmdIds` 只在 `checkReplay == true` 时读写（`checkReplay=false` 时不查重也不写入；其余 family/target/白名单/时间窗/Ed25519 验签照常执行）。
- 新增硬边界（放在签名验证前后均可，但必须在放行前拒绝）：
  - `env.ttlSec !in 1L..86400L` -> `Reject("invalid_ttl")`；
  - `env.cmdId` 不匹配 `Regex("^[A-Za-z0-9_-]{8,64}$")` -> `Reject("invalid_cmd_id")`；
  - `env.nonce`：先用 `Regex("^[A-Za-z0-9_-]{12,64}$")` 跑全量旧测试。已预核查旧测试：默认 nonce 为 `randomToken(12)`（16 字符 URL-safe）、`py_vector.json` 为 `nonce_fixed_py_001`（17 字符合规）、`ProtocolCryptoTest` 的 `cmdId="fresh1"`（6 字符）所在断言只检查 `is Reject` 故仍通过。若实测发现某旧用例 nonce 短于 12 导致失败，则 nonce 规则放宽为「非空且长度 `<=64` 且不含空白/分隔控制字符」，**绝不修改旧测试文件**，并在自测结果中记录采用哪条规则。

#### 6) `core/FamilyStore.kt`
- 暴露 `fun dpPrefs(): SharedPreferences`：直接返回现有 `private val dpPrefs`（Kotlin 属性 getter 为 `getDpPrefs()`，与函数 `dpPrefs()` JVM 签名不冲突；也可把私有属性改名 `dpStorage` 后返回，避免阅读歧义，但不要改动现有读写行为）。
- `claimCmdOnce` 改为：
  `fun claimCmdOnce(senderId: String, cmdId: String, retainUntilMs: Long = 0L): Boolean`（保留默认参数是为了让本阶段尚未修改的 `FamilyEngine.kt` 第 181、191 行两参数调用继续编译）。
  - 读取 DP `replay_book_v1`（JSON 对象 `{key: retainUntilMs}`）恢复 `ReplayBook`（可在内存缓存 map 但必须以 DP 落盘成功为准）；
  - `nowMs = System.currentTimeMillis()`，`window = if (retainUntilMs > 0L) retainUntilMs else maxOf(nowMs, nowMs + 3_600_000L)`；
  - 用**候选副本** `ReplayBook(currentSnapshot)` 调 `claim(senderId, cmdId, window, nowMs)`：返回 `false` 直接返回 `false`；返回 `true` 时把候选 `snapshot()` 序列化 JSON `putString("replay_book_v1", json).commit()`，**只有 `commit()` 返回 true 才替换内存状态并返回 true**，`commit()` 失败返回 `false`（宁可拒绝也不放行未持久认领的指令）。
- 中继配置方法（`baseUrl/pin/allowInsecure` 存 CE 设置（`getSetting`/`putSetting`），token 存 CE `enc_relay_token` 加密值，**绝不写入 DP、绝不用 `getSetting` 明文镜像 token**）：
  ```kotlin
  fun getRelayBaseUrl(): String // getSetting("relay_url", "")
  fun setRelayConfig(baseUrl: String, token: String, certSha256: String, allowInsecureHttp: Boolean)
  // putSetting("relay_url", baseUrl.trim())；putSetting("relay_cert_sha256", certSha256.trim().lowercase())；
  // putSetting("allow_insecure_relay_http", if (allowInsecureHttp) "1" else "0")；
  // 仅当 token 非空（trim 后非空）时：putSetting("enc_relay_token", KeystoreBox.encryptB64(token.toByteArray(Charsets.UTF_8)))；token 为空则保留原已存 token 不覆盖（与“token 非空才加密覆盖”一致）
  fun relayToken(): String // 读 getSetting("enc_relay_token", "")，非空则 try KeystoreBox.decryptB64 -> String(UTF_8)，异常返回 ""
  fun relayCertSha256(): String // getSetting("relay_cert_sha256", "")
  fun allowInsecureRelayHttp(): Boolean // getSetting("allow_insecure_relay_http", "0") == "1"
  ```
  （先核对 `KeystoreBox` 是否 object/单例调用方式，按其现有声明调用。）
- `learnPeerUrls` / `urlsForPeer`：把 `HashSet` 改为 `LinkedHashSet` 且**新 URL 优先**（新学到的 URL 放在前面，原有未过期/未重复 URL 保持相对顺序排后，去重后再 `take(8)`），解决换 Wi-Fi 后新 IP 被随机丢弃问题。

#### 7) `net/RelayModels.kt`（纯 JVM，禁 Android import）
- `RelayPacket`：
  - `toJson(): JSONObject` 输出 `v, msgId, familyId, targetId, sentAtMs, expiresAtMs, enc`（注意 `Long` 精度，`put("sentAtMs", sentAtMs)`）。
  - `sendBody(ttlSec: Int): JSONObject` 输出 `familyId, targetId, msgId, ttlSec, enc`。
  - `companion object { fun fromJson(o: JSONObject): RelayPacket }`：读上述字段（`o.optInt("v", 1)`，`getString`/`optString` 合理选择，必需字段缺失应抛异常或明确处理，`sentAtMs`/`expiresAtMs` 用 `optLong`/`getLong`）。
- `RelayCrypto`：
  - `relayKeyB64(mediaKeyB64: String): String` = `CryptoBox.hmacSha256B64(CryptoBox.unb64(mediaKeyB64), "FG_RELAY_AES_V1")`（结果即 32 字节 HMAC 的 Base64）。
  - `encryptInner(mediaKeyB64, plainJson)` = `CryptoBox.aesEncrypt(relayKeyB64(mediaKeyB64), plainJson.toByteArray(Charsets.UTF_8))`。
  - `decryptInner(mediaKeyB64, enc)` = `String(CryptoBox.aesDecrypt(relayKeyB64(mediaKeyB64), enc), Charsets.UTF_8)`。
- `RelayUrlRules.normalize(baseRaw: String, allowInsecureHttp: Boolean): String?`：
  - `trim()`，空串返回 `null`；含 `@`（userinfo）、`?`（query）、`#`（fragment）一律返回 `null`；用 `java.net.URI` 解析，`scheme` 必须为 `http` 或 `https`（大小写统一转小写），`host` 非空，非法端口/解析异常返回 `null`。
  - `https` 允许；`http` 仅当 host 等于 `localhost`、或以 `127.`、`10.`、`192.168.` 开头、或为 `172.16.`~`172.31.` 网段（`172.(16..31).` 正则或拆分判断），或 `allowInsecureHttp == true` 时允许，否则 `null`。
  - 去掉末尾 `/`（保留非根路径前缀如 `/fg` 为 `https://example.com/fg`；若路径全为 `/` 则去掉后返回 scheme+authority）。支持非默认端口与路径前缀。

#### 8) `recovery/RecoveryModels.kt`（纯 JVM）
- 冻结类型：`RecoveryState` 5 枚举、`RecoverySession`（`data class`，首参 `state: RecoveryState`，其余默认值与字段名严格按冻结文档：`requestId=""`、`createdAtMs=0L`、`expiresAtMs=0L`、`approvedBy=""`、`approvedCmdId=""`、`approvedAtMs=0L`、`rejections: List<String> = emptyList()`、`lastBroadcastMs=0L`、`lastOutcome="NONE"`、`lastOutcomeAtMs=0L`、`lastOutcomeBy=""`，含 `toJson(): JSONObject` 与 `companion object { fun fromJson(o: JSONObject): RecoverySession }`）。
- `RecoveryEffect`（`sealed class`）：
  - `data class BroadcastRequest(val requestId: String) : RecoveryEffect()`
  - `data class BroadcastCancel(val requestId: String) : RecoveryEffect()`
  - `data class ExecuteUnlock(val approvalCmdId: String) : RecoveryEffect()`
  - `object PersistOnly : RecoveryEffect()`
- `data class ReduceResult(val session: RecoverySession, val effects: List<RecoveryEffect>, val trace: List<RecoveryState>)`（`trace` 含起点与本次依次经过的目标状态）。
- `object RecoveryReducer` 常量 `const val REQUEST_TTL_MS: Long = 600_000L`、`const val RESEND_INTERVAL_MS: Long = 30_000L`（名称若额外加常量不影响契约，方法签名严格如下）：
  - `fun onPasswordVerified(session: RecoverySession, nowMs: Long, newRequestId: String): ReduceResult`
  - `fun onPasswordFailed(session: RecoverySession, nowMs: Long): ReduceResult`（失败不改状态、不广播；若 PENDING 已过期则先收敛过期 `LOCKED/EXPIRED`）
  - `fun onApproval(session: RecoverySession, selfMemberId: String, activeMemberIds: Set<String>, approverId: String, approverCmdId: String, requestId: String, nowMs: Long): ReduceResult`
  - `fun onReject(session: RecoverySession, selfMemberId: String, activeMemberIds: Set<String>, rejectorId: String, requestId: String, nowMs: Long): ReduceResult`
  - `fun onCancel(session: RecoverySession, nowMs: Long): ReduceResult`
  - `fun onTick(session: RecoverySession, nowMs: Long): ReduceResult`
  - `fun onLockEngaged(nowMs: Long): ReduceResult`（或按调用方友好给定默认参，但需兼容 `RecoveryManager` 调用；建议签名 `(session: RecoverySession? = null, nowMs: Long)` 不便混用，直接定为 `fun onLockEngaged(nowMs: Long): ReduceResult` 返回干净 `LOCKED` 会话、`PersistOnly` 或无外部 effect、`trace` 含 `LOCKED`）
  - `fun onUnlockDone(session: RecoverySession, nowMs: Long): ReduceResult`
  - `fun restoreOnBoot(session: RecoverySession, nowMs: Long, isDeviceLocked: Boolean): ReduceResult`
  - **状态细节规则**（测试须逐条覆盖）：
    - 终态/初始过期判定统一 `nowMs >= session.expiresAtMs` 为过期（与 approval 守卫 `nowMs < session.expiresAtMs` 互补，保证 `nowMs == expiresAtMs` 走 `onTick` 过期分支）。
    - 干净 `LOCKED` 会话生成辅助：`requestId=""`、`expiresAtMs=0L`、`rejections=emptyList()`，过期/取消/锁机/解锁完成后清理残留批准字段；过期置 `lastOutcome="EXPIRED"`、`lastOutcomeAtMs=nowMs`，取消置 `lastOutcome="CANCELLED"`、`lastOutcomeAtMs=nowMs`，新申请 `lastOutcome` 可设 `"REQUEST_PENDING"`（非冻结枚举字符串，仅描述字段）。
    - `onPasswordVerified`：先检查现有 PENDING/VERIFIED 是否已过期（`nowMs >= expiresAtMs`），过期先落 `LOCKED(EXPIRED)` 再走新建流程。若当前已是未过期 `UNLOCK_REQUEST_PENDING`：当 `nowMs - session.lastBroadcastMs < 30_000L` 时**不广播、不换 requestId、不改 expiresAtMs/lastBroadcastMs**，仅返回原 session（或 `PersistOnly` 空操作）与空广播 effect；当 `nowMs - session.lastBroadcastMs >= 30_000L` 时重发 `BroadcastRequest(session.requestId)`，`requestId` 与 `expiresAtMs` 不变、`lastBroadcastMs=nowMs`，trace 含 PENDING。其他状态（如 LOCKED）下：生成 `state=UNLOCK_REQUEST_PENDING`（中间经过 `RECOVERY_PASSWORD_VERIFIED`，trace 必须依次包含 `session.state`（或 LOCKED）、`RECOVERY_PASSWORD_VERIFIED`、`UNLOCK_REQUEST_PENDING`），`requestId=newRequestId`、`createdAtMs=nowMs`、`expiresAtMs=nowMs + 600_000L`、`lastBroadcastMs=nowMs`，`effects` 只含 `BroadcastRequest(newRequestId)`（可另含 `PersistOnly`，但**绝不包含 `ExecuteUnlock`**）。**绝不直接返回 ExecuteUnlock**。
    - `onApproval` 硬守卫：`approverId != selfMemberId && approverId in activeMemberIds && session.state == RecoveryState.UNLOCK_REQUEST_PENDING && requestId.isNotEmpty() && requestId == session.requestId && nowMs < session.expiresAtMs`。任一不满足：原 session 不动（若已过期顺手按 `onTick` 收敛过期属允许，但测试主路径断言非 PENDING 或自批时**忽略且无 effect**），绝不返回 `ExecuteUnlock`。通过：state=`UNLOCK_REQUEST_APPROVED`、`approvedBy=approverId`、`approvedCmdId=approverCmdId`、`approvedAtMs=nowMs`、`lastOutcome="APPROVED"`，effect 含 `ExecuteUnlock(approverCmdId)`（可用 `listOf(PersistOnly, ExecuteUnlock(approverCmdId))` 或直接 `listOf(ExecuteUnlock(approverCmdId))`，在卡片/测试保持一致并在 KDoc 说明 `PersistOnly` 只是提示标记）。
    - `onReject`：守卫 `rejectorId != selfMemberId && rejectorId in activeMemberIds && session.state == UNLOCK_REQUEST_PENDING && requestId == session.requestId` 满足时只把 `rejectorId` 追加进 `rejections`（重复 `rejectorId` 可不重复计数或去重，测试按追加语义写）并保持 `state=PENDING`、`expiresAtMs` 不变，不阻止后续他人 `onApproval` 成功；不满足守卫则忽略。effect 无 `ExecuteUnlock`。
    - `onCancel`：保存旧 `requestId` -> 新会话 `state=LOCKED`、清空 `requestId`/`expiresAtMs`、`lastOutcome="CANCELLED"`、`lastOutcomeAtMs=nowMs`；若旧 `requestId` 非空则 `effects` 含 `BroadcastCancel(旧requestId)`，否则无广播 effect。
    - `onTick`：对 `UNLOCK_REQUEST_PENDING`/`RECOVERY_PASSWORD_VERIFIED` 且 `nowMs >= expiresAtMs` -> `LOCKED` + `lastOutcome="EXPIRED"`，无 `ExecuteUnlock`；PENDING 未过期且 `nowMs - lastBroadcastMs >= 30_000L` -> effect 含 `BroadcastRequest(session.requestId)` 且 `lastBroadcastMs=nowMs`（原 `expiresAtMs` 不变）；其余不变。
    - `onUnlockDone`：state=`UNLOCK_EXECUTED`，`lastOutcome="UNLOCK_DONE"`、`lastOutcomeAtMs=nowMs`，清空 requestId/有效期（保留 approvedBy 供 UI 显示也可，但状态为 `UNLOCK_EXECUTED`）。
    - `restoreOnBoot(session, nowMs, isDeviceLocked)`：若 `state == UNLOCK_REQUEST_APPROVED`：`isDeviceLocked` 为 true -> 保持 `UNLOCK_REQUEST_APPROVED` 且 `effects` 含 `ExecuteUnlock(session.approvedCmdId)`；为 false（已解锁）-> `UNLOCK_EXECUTED` 且不重复 `ExecuteUnlock`。PENDING/VERIFIED：过期 -> `LOCKED(EXPIRED)`，未过期 -> 保持/收敛为 `UNLOCK_REQUEST_PENDING`（不重发则不强求 `BroadcastRequest`，若距 `lastBroadcastMs >= 30s` 可发重播 effect）。其他状态过期会话清理为 `LOCKED`。
- `RecoveryPasswordGate`（同文件）：
  - `class RecoveryPasswordGate(val saltB64: String, val hashB64: String, val iterations: Int = 120_000, val failCount: Int = 0, val lockedUntilMs: Long = 0L)`（构造函数参数名严格一致，`val` 保证 `RecoveryManager` 可取值持久化）。
  - `data class GateOutcome(val saltB64: String, val hashB64: String, val iterations: Int, val failCount: Int, val lockedUntilMs: Long, val result: PasscodeGate.Result, val success: Boolean)`。
  - `companion object { fun create(plain: String): RecoveryPasswordGate }`：`plain.length !in 8..64` 抛 `IllegalArgumentException`；否则用 `CryptoBox.newSaltB64()`（16B）与 `CryptoBox.pbkdf2Hash(plain, saltB64, 120_000)` 生成新门，`failCount=0, lockedUntilMs=0L`。
  - `fun verify(plain: String, nowMs: Long): GateOutcome`：返回**新的不可变 `GateOutcome`**（不依赖调用方传旧对象覆盖，管理器据 outcome 字段保存）：
    - `nowMs < lockedUntilMs` -> `result = PasscodeGate.Result.Frozen(((lockedUntilMs - nowMs + 999) / 1000))`、`success=false`、计数不变；
    - 用 `CryptoBox.pbkdf2Hash(plain, saltB64, iterations)` + `CryptoBox.constantTimeEquals` 比对：相等 -> `failCount=0, lockedUntilMs=0L`、`result=Success`、`success=true`；
    - 不等或 `plain.length !in 8..64` -> `failCount+1`；若新 `failCount % 5 == 0`，冻结秒数 `freezeSec = minOf(1800L, 60L * (1L shl minOf((failCount / 5) - 1, 20)))`（`min(1800, 60*2^((fail/5)-1))`：fail=5 冻结 60s、fail=10 冻结 120s、fail=15 冻结 240s…上限 1800s），`lockedUntilMs = nowMs + freezeSec*1000`，返回 `result=Frozen(freezeSec)`（若 `PasscodeGate` 调用方更习惯 Wrong 后才 Frozen，测试统一按“达到 5 倍数即进入冻结并返回 Frozen”断言）；未达倍数 `lockedUntilMs=0`、`result=Wrong(5 - failCount % 5)`。
- `RecoveryInboxRules` 与 `RecoveryInboxItem`（同文件，纯 JVM）：
  - `data class RecoveryInboxItem(val requestId: String, val requesterId: String, val requesterName: String, val reason: String = "recovery_password", val requestedAtMs: Long, val expiresAtMs: Long, val senderCmdId: String)`，含 `toJson()` / `companion fromJson()` 方便 CE 持久化。
  - `object RecoveryInboxRules` 提供纯函数（供 `RecoveryManager` 与单测调用）：
    - `fun upsert(existing: List<RecoveryInboxItem>, item: RecoveryInboxItem, senderId: String, activeMemberIds: Set<String>, selfMemberId: String, nowMs: Long): Pair<List<RecoveryInboxItem>, Boolean>`（返回 Pair 便于调用方判断“是否新建卡以决定是否发通知”；或定义清晰数据类，二选一固定后在 B1B 卡说明中保持一致）。规则：`item.senderId` 校验通过参数 `senderId`（即信封 `env.senderId`）满足 `senderId == item.requesterId && item.requesterId in activeMemberIds && item.requesterId != selfMemberId && item.requestId.isNotEmpty() && item.expiresAtMs > nowMs` 才接收，否则只清理过期后返回 `Pair(清理后列表, false)`；同 `requestId` 已存在（即便 `senderCmdId` 不同）不重复建卡返回 `false`（可保留原卡或更新展示字段但不得重复计数）；新建后清理 `expiresAtMs <= nowMs` 过期项并截断/淘汰最旧保持最多 50 条。
    - `fun removeCancel(existing: List<RecoveryInboxItem>, requesterId: String, requestId: String, nowMs: Long): List<RecoveryInboxItem>`：只删除 `it.requesterId == requesterId && it.requestId == requestId` 的项，同时清理 `expiresAtMs <= nowMs` 过期项，绝不误删其他申请者的同名/不同 id 卡。

#### 9) `permissions/PermissionModels.kt`
- `RequestKind` 末尾新增 `MANUAL_CONFIRM_RESET`。
- 新增：
  ```kotlin
  data class ManualConfirmRecord(val confirmedAtMs: Long = 0L, val lastVisitedMs: Long = 0L)
  object ManualPermissionRules {
      fun onVisited(rec: ManualConfirmRecord, nowMs: Long): ManualConfirmRecord = rec.copy(lastVisitedMs = nowMs)
      fun onConfirmed(rec: ManualConfirmRecord, nowMs: Long): ManualConfirmRecord = rec.copy(confirmedAtMs = nowMs)
      fun onReset(): ManualConfirmRecord = ManualConfirmRecord()
      fun isConfirmed(rec: ManualConfirmRecord): Boolean = rec.confirmedAtMs > 0L && rec.lastVisitedMs <= rec.confirmedAtMs
  }
  ```
- `PermissionPolicyEngine.aggregateCategory`：在 `applicableSubs.all { it.state.countsAsReady }` 分支中，若 `applicableSubs.any { it.state == GrantState.MANUAL_CONFIRMED }` 则 `overall = GrantState.MANUAL_CONFIRMED`，否则（纯 `GRANTED`/`NOT_APPLICABLE` 子项组合）仍 `GrantState.GRANTED`。其他分支逻辑不变。
- `PermissionPolicyEngine` 新增：
  `fun computeReadyBreakdown(categories: List<CategoryPermissionState>): Triple<Int, Int, Int>`：在 `overall != NOT_APPLICABLE` 的适用类别集合 T 中，`S` = `overall == GrantState.GRANTED`（或 `overall == GrantState.NOT_APPLICABLE`？**不含**，T 已排除 `NOT_APPLICABLE`；只计系统实时 `GRANTED`）的数量，`M` = `overall == GrantState.MANUAL_CONFIRMED` 的数量，返回 `Triple(S, M, T.size)`。注意 `S + M <= T.size`（`PARTIAL` 等未就绪类别计入 T 但不计入 S/M）。`computeReadyStats` 原签名 `Pair<Int, Int>` 与分母口径保持不变。

### 验收标准
1. 上述所有冻结签名、默认参数、字段名、正则、常量值与代码片段一致；纯 JVM 新文件（`ReplayBook`/`OutboxQueue`/`PresencePolicy`/`RelayModels`/`RecoveryModels`/`PermissionModels`）零 Android import（不引用 `android.os.Build`）。
2. `FamilyStore.claimCmdOnce` 使用 DP `replay_book_v1` + `commit()` 原子持久化成功才返回 true，替换原满 20 条才写盘逻辑；`dpPrefs()`、5 个中继配置方法可用且 token 密文存储不镜像明文；URL 学习新 URL 优先且最多 8 个。
3. `EnvelopeVerifier.verify` 末尾 `checkReplay: Boolean = true`：默认行为与旧测试完全兼容；`checkReplay=false` 时不读写 `usedCmdIds`；`ttlSec`/`cmdId`/`nonce` 硬边界生效。
4. 只新增了列出的 9 个主源码改动与 8 个新测试文件，未改其他文件、未改 `app/build.gradle`、未改旧测试、未执行 git commit。
5. 新增测试覆盖：重放过期/未过期/上限 10000、Outbox 去重/配额淘汰/FIFO/过期清理/退避 8 档精确序列与 jitter、`PresencePolicy` 60s 边界（60000 在线、60001 离线、0 离线）与 `mergeLastSeen`、`LockPolicyRules` 三档与跳转判定、`Protocol` 边界与 `checkReplay` 双向行为、`RelayPacket` JSON 往返、`RelayCrypto` 跨密钥加密解密与错误 mediaKey 解密失败、`RelayUrlRules` https/http 私网/IP 段/172.16..31 边界/localhost/allowInsecureHttp/userinfo/query/fragment/路径前缀规范化、`RecoveryReducer` 全部状态规则（30s 节流重播同 id 原有效期、过期后重输先 EXPIRED 再新申请、自批拒绝/非白名单拒绝/requestId 不符拒绝/恰好到期拒绝/并发非 PENDING 忽略/拒绝不阻止他人批准/取消发 BroadcastCancel/重启 APPROVED 且未解锁重放 ExecuteUnlock）、`RecoveryPasswordGate` 8..64 长度、120k 参数、5/10/15 次冻结时长 60/120/240 与 1800 封顶、Frozen 期不增加失败计数、正确密码重置计数、`RecoveryInboxRules` 去重/白名单/非本人/非本机/取消精确删除/过期/50 上限、`ManualPermissionRules` 与 `aggregateCategory`/`computeReadyBreakdown`（含 `MANUAL_CONFIRMED` 与纯 `GRANTED` 区分、S+M+未就绪=T）。

### 自测方法（在仓库根 PowerShell / Git Bash 执行）
1. 跑指定新测试：
   `./gradlew.bat testDebugUnitTest --offline --tests "com.neubofy.veto.family.core.ReplayBookTest" --tests "com.neubofy.veto.family.core.OutboxQueueTest" --tests "com.neubofy.veto.family.core.PresencePolicyTest" --tests "com.neubofy.veto.family.core.LockPolicyRulesTest" --tests "com.neubofy.veto.family.net.RelayModelsTest" --tests "com.neubofy.veto.family.recovery.RecoveryReducerTest" --tests "com.neubofy.veto.family.recovery.RecoveryPasswordGateTest" --tests "com.neubofy.veto.family.permissions.ManualPermissionRulesTest"`
   （Git Bash 下路径写法 `./gradlew.bat` 或 `cmd //c gradlew.bat ...`；Windows PowerShell 下用 `.\gradlew.bat ...`。）
2. 跑完整离线单测回归：
   `./gradlew.bat testDebugUnitTest --offline`
   要求旧 62 个测试 + 全部新测试 0 failure / 0 error。若离线缓存缺文件导致 `--offline` 失败，先记录原始错误再跑不带 `--offline` 的同命令确认（不允许为此改 `build.gradle`）。
3. `git status --short` 核对只有本卡 17 个文件为新增/修改，且 `git diff app/build.gradle` 为空。**不要 `git add` / `git commit`**，完成后向主理人报告测试结果与 `LockPolicyRulesTest` 采用的 nonce 规则。

---

## 【B1A】公网中继服务端（Python 标准库）+ Android 中继客户端 `RelayManager`

- **所属批次**：Batch 1（与 B1B 并行，文件零重叠）
- **负责人**：1 名全栈开发
- **前置依赖**：B0 完成且 `testDebugUnitTest --offline` 全绿（依赖 `RelayModels.kt`、`OutboxQueue.kt`、`BackoffPolicy.kt`、`PresencePolicy.kt`、`FamilyStore` 中继配置/`dpPrefs()`/`claimCmdOnce` 新契约）。

### 目标
交付可直接部署的 Python 3.10+ 纯标准库 HTTPS/HTTP 中继服务端（SQLite WAL 队列 + `Condition` 长轮询 + 幂等/配额/令牌桶/令牌鉴权/presence/prefix），以及 Android 侧基于 `HttpsURLConnection` 的持久 Outbox + 指数退避 + 长轮询 + ACK + presence 合并 + 证书 pin 的 `RelayManager`。

### 输入输出
- **输入**：B0 的 `RelayPacket`/`RelayCrypto`/`RelayUrlRules`、`OutboxQueue`/`OutboxItem`/`BackoffPolicy`、`FamilyStore`（`getRelayBaseUrl()`、`relayToken()`、`relayCertSha256()`、`allowInsecureRelayHttp()`、`dpPrefs()`、`isUserUnlockedNow()`、`isInFamily()`、`familyId()`、`myMemberId()`、`activeMembers()`、`liveInfo`、`mediaKey` 获取方式、审计接口 `audit`）。启动前先 grep 核对 `FamilyStore` 中 `mediaKey` 的确切属性/方法名与 `audit` 方法签名并原样使用。
- **输出**：`relay-server/` 可运行服务（含配置样例、启动脚本、使用说明、unittest 测试）与 `RelayManager.kt`。

### 精确文件清单（只允许新增以下 6 个文件；不准碰 `FamilyStore`/`FamilyEngine` 或任何其他文件）
1. `relay-server/relay_server.py`
2. `relay-server/config.example.json`
3. `relay-server/start_relay.bat`
4. `relay-server/启动说明.txt`
5. `relay-server/test_relay_server.py`
6. `app/src/main/java/com/neubofy/veto/family/net/RelayManager.kt`

### 服务端契约（严格按冻结契约实现）

1. **运行与存储**：Python 3.10+ 零 pip 依赖；`ThreadingHTTPServer`（设 `daemon_threads = True`）+ `sqlite3`（开启 `WAL`、`synchronous=NORMAL`、多线程写用 `threading.RLock` 串行化事务或每请求独立连接）+ 一把 `threading.Condition` 驱动长轮询唤醒与同成员顶替 + 可选 `ssl.SSLContext` 证书（`--cert`/`--key` 或配置文件 `tls_cert`/`tls_key` 非空时启用 TLS）。
2. **DDL**（逐字语义一致）：
   ```sql
   CREATE TABLE IF NOT EXISTS messages(
     family_id TEXT, target_id TEXT, msg_id TEXT, enc TEXT,
     sent_at_ms INTEGER, expires_at_ms INTEGER,
     PRIMARY KEY(family_id,target_id,msg_id),
     CHECK(expires_at_ms>sent_at_ms)
   ) WITHOUT ROWID;
   ```
   索引：`ON messages(family_id,target_id,expires_at_ms,sent_at_ms)`。不存任何私钥/mediaKey/密码/文件。
3. **配置与启动**：`config.example.json` 至少含 `host`（如 `"0.0.0.0"`）、`port`（如 `18766`）、`token`（强随机占位提示修改）、`allowed_family_ids`（默认 `[]` 表示不限）、`db_path`（默认 `data/relay.db`）、`prefix`（默认 `""`）、`tls_cert`/`tls_key`（默认 `""`）。`relay_server.py` 支持 `--config <path>` 及命令行覆盖 `--host --port --token --prefix --cert --key --db`；启动打印监听地址、prefix、是否 TLS，token 未配置或为空时拒绝启动（或仅允许环境变量 `FG_RELAY_TOKEN` 注入，禁止硬编码默认弱 token）。`start_relay.bat` 默认读取同目录 `relay_config.json`（不存在则提示用户从 `config.example.json` 复制并修改 token，退出码非 0）。`启动说明.txt` 用中文写清：Windows/Linux 直接运行命令、反向代理 Nginx HTTPS 终结配置要点、防火墙放行、token 生成方法（`python -c "import secrets;print(secrets.token_urlsafe(32))"`）、证书 pin 提取（`openssl x509 ... -fingerprint -sha256` 去冒号转小写）、`/healthz` 自检、客户端 `https://域名:端口` 或带 `/fg` 前缀填写方式、at-least-once 与 60s 在线边界。
4. **路由与鉴权**：可选 `--prefix`（如 `/fg`）：请求路径先规范化去掉该 prefix（精确匹配 `path == prefix` 或 `path.startswith(prefix + "/")` 后截取剩余部分），未命中 prefix 直接 `404`。除 `GET /healthz` 外全部要求 `Authorization: Bearer <token>` 且 `hmac.compare_digest` 比对，失败 `401 {"ok":false,"error":"unauthorized"}`。`allowed_family_ids` 非空列表时校验请求中的 `familyId` 在列表内，否则 `403 family_forbidden`。所有写接口只接受 JSON body，读 `Content-Length` 超过 `128000` 直接 `413`（`413` 响应后安全关闭连接，不阻塞读包），body 非合法 JSON 或非 object 返回 `400`。
5. **`GET /healthz`**：免鉴权返回 200 `{"ok":true,"service":"familyguard-relay","version":"1.0.0","timeMs":<serverNowMs>,"tls":<bool>}`。
6. **`POST /v1/send`**：
   - 请求字段 `familyId,targetId,msgId,ttlSec,enc`。校验：`familyId` 非空字符串且长度 `1..64`；`targetId` 匹配 `^[A-Za-z0-9_-]{1,64}$` 且 `!= "*"`；`msgId` 匹配 `^[A-Za-z0-9_-]{8,64}$`；`ttlSec` 为 `int`（注意 Python `bool` 是 `int` 子类，须 `isinstance(ttlSec, int) and not isinstance(ttlSec, bool)`）且 `1 <= ttlSec <= 3600`；`enc` 匹配 `^[A-Za-z0-9+/=]+:[A-Za-z0-9+/=]+$` 且字符串总长 `1..64000`。任一失败 `400`（附 `error` 简述）。
   - 服务端时钟 `serverNowMs = int(time.time()*1000)`，计算 `expiresAtMs = serverNowMs + ttlSec*1000`；先删过期行释放配额；检查全局行数 `< 20000`、该 `(family_id,target_id)` 未过期行数 `< 100`（若是重复 msgId 不触发配额满，走幂等分支）——超限 `429 {"ok":false,"error":"queue_full"}`。
   - `INSERT OR IGNORE INTO messages ...`：`cur.rowcount == 0` 表示已存在（或已删过期后无冲突但需查首次记录），对重复 `msgId` 查询首次的 `expires_at_ms` 返回 `200 {"ok":true,"msgId":...,"duplicated":true,"expiresAtMs":<首次值>}`；新插入返回 `200 {"ok":true,"msgId":...,"duplicated":false,"expiresAtMs":expiresAtMs}`。若已存在但原消息已过期已清理，则按新消息插入（`duplicated:false`）。成功后 `Condition.notify_all()` 唤醒长轮询。
7. **`POST /v1/poll`**：
   - 请求 `familyId`（同 family 校验）、`memberId`（同 targetId 正则，作为本机成员 id）、`waitSec`（数字则钳 `0..25` 整数，缺省/非法按 0 或默认合理处理，建议缺省 0 便于测试确定性）、`ackIds`（数组，最多取前 200 个合法字符串元素）、`presenceMemberIds`（数组，最多取前 50 个）。
   - **ACK**：在一个写事务中 `DELETE FROM messages WHERE family_id=? AND target_id=? AND msg_id IN (...)`（只删发给自己 `target_id=memberId` 的，绝不删发给别人的）。
   - **presence**：poll 到达瞬间刷新内存 `presence[(familyId, memberId)] = serverNowMs`（`/v1/presence` 查询**绝不刷新**查询者或他人的 presence）。presence map 查找 `presenceMemberIds` 中成员：只包含曾经 poll 过的成员，返回 `{"online": (now - lastPoll <= 60000), "lastSeenAgoMs": (now - lastPoll)}`；从未 poll 过的成员**不出现在 map**。可定期清理内存中很久未活跃的 presence 条目（如超过 24h），不影响 60s 判定。
   - **同 `(fid,mid)` 新 poll 顶替**：维护 `active_polls: dict[(fid,mid), PollToken]`，每个长轮询持有唯一 token；新 poll 进入时将同 key 旧 token 标记 superseded 并 `cond.notify_all()`，把自己设为当前 token（旧 poll 循环检查发现 token 失效立即返回 `200 {"ok":true,"serverTimeMs":...,"superseded":true,"messages":[],"presence":...}`）。服务 shutdown 时也要 `notify_all()` 唤醒所有 Condition 防止测试/退出挂死。
   - **查询与长轮询**：循环查未过期（`expires_at_ms > serverNow`）且 `family_id=? AND target_id=?` 的 `SELECT msg_id,family_id,target_id,sent_at_ms,expires_at_ms,enc ... ORDER BY sent_at_ms,msg_id LIMIT 20`；有消息或 `waitSec<=0` 或超时（`deadline = monotonic() + waitSec`）或被顶替立即组装返回；无消息则 `cond.wait(timeout=剩余秒数)` 被唤醒后再查一次 DB（防止虚假唤醒/notify 早于查询）。返回 200 `{"ok":true,"serverTimeMs":nowMs,"superseded":false,"messages":[{"msgId","familyId","targetId","sentAtMs","expiresAtMs","enc"}],"presence":{...}}`（消息字段名严格 camelCase）。消息不删除（at-least-once），除非下次 poll 带 `ackIds`。
8. **`POST /v1/presence`**：请求 `familyId`、`memberIds`（`0..50` 个，超 50 截断或 400，建议超 50 截断前 50），按上面相同规则只读返回 `{"ok":true,"serverTimeMs":...,"presence":{...}}`，**不刷新查询者 presence**。
9. **IP 令牌桶限流**：按客户端 IP（`self.client_address[0]`；如信任反代可在说明文档写清，不要默认盲信 X-Forwarded-For）实现令牌桶：速率 `20` token/秒、容量（突发）`60`。所有请求（含 healthz 或除 healthz 外——建议除 healthz 外或全部非 healthz 接口都限流，测试聚焦 `/v1/*`）先扣 1 token，不足返回 `429 {"ok":false,"error":"rate_limited"}`。令牌桶时间源用 `time.monotonic()`，结构独立成 `RateLimiter` 类方便单测直接注入假时间验证 `20r/s` 与 `burst=60`，避免集成测试 sleep 60 秒。

### Android `net/RelayManager.kt` 契约（包 `com.neubofy.veto.family.net`）

- **形式**：`class RelayManager private constructor(private val app: Context) { companion object { fun get(ctx: Context): RelayManager } ... }` 或单例 `object`（若用 `object` 忽略 ctx 需内部保存 applicationContext）。必须暴露：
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
- **线程模型**：内部专用 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`（或用协程/线程均可，建议协程配合 `Mutex` 串行化网络循环；注意不新增协程依赖，项目已有 `kotlinx-coroutines`）。发送循环与长轮询循环独立运行（**不要串在同一个循环里导致长轮询 25s 阻塞 Outbox 发送**）。
  - 用 conflated `Channel<Unit>(Channel.CONFLATED)` 作为 sendKick / pollKick 唤醒信号：`enqueueEnvelope` 成功后 `trySend` 唤醒发送循环；`kickPoll()` 与 `onNetworkAvailable()` 唤醒长轮询循环（取消/跳过当前长等待或尽快发起下一轮——简单做法：`kickPoll` 使下一轮立即开始并延迟 2s 标志清零，或取消当前 poll Job 重启；注意 cancel `HttpsURLConnection` 可在断开时 `disconnect()`）。新指令入站后如有非空 `pendingAckIds`，可紧接着发 `waitSec=0` 快速 ACK poll。
- **运行门控**：仅当 `store.isUserUnlockedNow() && store.getRelayBaseUrl().isNotBlank() && store.relayToken().isNotBlank() && store.isInFamily()` 时循环发 `/v1/send` 与 `/v1/poll`。配置变化后 `start()`/`onNetworkAvailable()`/`kickPoll()` 应重新检查并清除 401 暂停标志（B2 保存中继配置后会调用 `start()`/`kickPoll()`，也可用 `setRelayConfig` 保存后调 `RelayManager.stop(); RelayManager.start()`，确保 401 暂停在配置变更后可恢复——在 `start()` 中重置 401 暂停状态即可满足“401 暂停直到配置变更”）。
- **TLS 与 `HttpsURLConnection` 细节**：
  - URL 拼接：`baseUrl = store.getRelayBaseUrl().trim().trimEnd('/')`，请求地址 `baseUrl + "/v1/send"`（或 `/v1/poll`、`/v1/presence`），若 `getRelayBaseUrl()` 已带 `/fg` 前缀自然拼为 `baseUrl + "/v1/poll"`（与契约 `客户端 baseUrl + path` 一致）。
  - `baseUrl` 以 `https://` 开头时用 `HttpsURLConnection`；若 `allowInsecureRelayHttp()` 为 true 且 baseUrl 是 `http://`，允许退回 `HttpURLConnection` 供联调（默认配置 `allowInsecure=false` 时 `RelayUrlRules` 已限制私网/localhost http）。
  - 请求头：`Content-Type: application/json; charset=utf-8`、`Accept: application/json`、`Connection: close`、`Authorization: Bearer ${store.relayToken()}`。`connectTimeout = 8000`；普通（`/v1/send`、`/healthz`、`/v1/presence`）`readTimeout = 15_000`；长轮询 `/v1/poll` 读超时 `((waitSec + 10) * 1000)`（`waitSec=25` 时 35000ms）。
  - 证书 pin：若 `store.relayCertSha256()` 非空（规范化为小写去冒号的 64 hex），自定义 `X509TrustManager`：`checkServerTrusted(chain, authType)` 仅当 `chain` 非空且 `chain[0]`（leaf cert）`cert.encoded` 的 SHA-256 hex 等于 pin 时放行，否则抛 `CertificateException`（`checkClientTrusted` 抛异常或空，`getAcceptedIssuers` 返回空数组）；设置 `conn.sslSocketFactory` 与 `conn.hostnameVerifier = HostnameVerifier { _, _ -> true }`（因 pin 绑定证书）。未配置 pin 则用系统默认信任。
  - `testConnection(onResult)`：在 IO 线程执行，不阻塞调用线程；请求 `GET <baseUrl>/healthz`（或 baseUrl 已含 path 时取 origin+prefix——直接用 `baseUrl.trimEnd('/') + "/healthz"`，与服务端先剥 prefix 后匹配 `/healthz` 完全吻合），带 Bearer token（`/healthz` 服务端虽不强制 token 但带上无害，且能顺带测试 TLS/pin 连通；建议再调一次轻量 `POST /v1/poll`（`waitSec=0, ackIds=[], presenceMemberIds=[]`）以验证 token 有效——简单起见先 GET `/healthz` 验证 TLS/可达性，若 healthz ok 则 `onResult` 回调中文成功/状态说明，401/403 回调明确中文鉴权失败文案）。回调须切回主线程或明确约定并在 UI 用 runOnUiThread 包裹（实现里统一 `Handler(Looper.getMainLooper()).post { onResult(text) }` 最稳妥）。
- **发送（Outbox + DP `relay_outbox_v1`）**：
  - DP 通过 `store.dpPrefs()` 读写 key `"relay_outbox_v1"`（存 `OutboxItem` 数组 JSON：`msgId,targetId,packetJson,expiresAtMs`）。读写用同一锁 `synchronized(outboxLock)`。
  - `enqueueEnvelope(env, targetIds)`：仅当 `store.isUserUnlockedNow()` 时执行；内层明文 `plainInner = env.toJson().toString()`（**同一个 `env` 的签名内层 JSON 不改写**，只按各 `targetId` 封装外层包）；对每个 `t`（非空、排除 `"*"`）：`outer = RelayPacket(msgId = env.cmdId + "_" + t.take(8) + "_" + 随机后缀或直接随机 msgId, ...)` ——**注意外层 `msgId` 正则要求 `^[A-Za-z0-9_-]{8,64}$` 且服务端按 `(familyId,targetId,msgId)` 幂等**，同一 `env` 发给不同 target 若共用 `env.cmdId`（16 字符合规）也可，因服务端主键含 `target_id`；但更稳妥使用 `outerMsgId = "${env.cmdId}_${t.hashCode().toUInt().toString(36)}"`（保证字符集合规且长度 `8..64`）或直接 `CryptoBox.randomToken(12)`。推荐：外层 `msgId` 用 `env.cmdId`（已合规 `8..64`、同 target 重发天然幂等），`targetId = t`，`sentAtMs = env.ts`（或 `nowMs`），`expiresAtMs = minOf(env.ts + env.ttlSec*1000 + 300_000L, nowMs + 3_600_000L)` 且必须 `> nowMs`（若已过期不 enqueue 该 target），`enc = RelayCrypto.encryptInner(mediaKeyB64, plainInner)`（`mediaKeyB64` 取 `FamilyStore` 现有 `mediaKey`，先 grep 核实其名字/类型为 32B Base64）。`packetJson = packet.toJson().toString()`。`OutboxQueue` 持久化用 `commit()`，全部目标至少一个持久入队成功返回 `true` 并 `sendKick.trySend(Unit)` 唤醒；DP 不可写/异常返回 `false`。
  - 发送循环：先 `pruneExpired(nowMs)` 清理过期项并持久化；取 `due(nowMs, 1)`（或批量循环逐条发）逐条 POST `/v1/send`（body 直接取 `OutboxItem.packetJson` 解析成 `RelayPacket` 再 `sendBody(ttlSec)`——`OutboxItem` 不存 `ttlSec` 字段，因此外层包构造时可把 `sendBody` 需要的 `ttlSec` 一并从 `packetJson` 存成外层 JSON 或发送时按剩余有效期/固定合理 `ttlSec` 计算：`ttlSec = ((item.expiresAtMs - nowMs)/1000).toInt().coerceIn(1, 3600)`，既满足 `ttlSec` `1..3600` 整数校验又不超过本地包过期；推荐此方式简单可靠）。**先把持久化 `commit()` 做好再发**。
  - HTTP 结果处理：
    - `200` 且响应 `ok == true`：`outbox.remove(listOf(item.msgId))` 持久化 `commit()` 移除本地项（此后由中继 at-least-once 负责），清零发送 `failCount`。
    - `400 / 403 / 413`：从本地 Outbox 移除并 `commit()`，调用 `store.audit(...)` 记录一次丢弃审计（不重复刷屏——移除后即不会重发，天然只审计一次），不计指数退避失败。
    - `401`：置 `unauthorizedPaused = true`，`statusText` 暴露如 `"中继令牌无效(401)，发送已暂停，请检查配置"`，暂停发送直到 `start()` 或配置变更重置。
    - `429 / 5xx / IOException`：保留本地项，`failCount++`，按 `BackoffPolicy.nextDelayMs(failCount, jitterFactor = 0.8 + Random.nextDouble()*0.4)` 延迟后重试（未到期不空转）。
- **长轮询与 ACK**：
  - 内存 `pendingAckIds`（`LinkedHashSet<String>` 加锁，上限 500，超 500 淘汰最旧），每轮从 `pendingAckIds` 取最多 200 个作为本批 `ackIds` 放入 `/v1/poll` body，同时带 `waitSec=25`、`presenceMemberIds`（白名单其他成员 id，最多 50 个）、`memberId=store.myMemberId()`、`familyId=store.familyId()`。
  - HTTP 200 且 `ok`：从 `pendingAckIds` 移除本批发送的 `ackIds`（**注意：若 `superseded == true`，服务端是否处理了 ACK？契约规定客户端收到 superseded 延迟 2s 再 poll；稳妥做法：仅 `superseded == false` 时移除本批 ACK，superseded 时保留 ACK 下一轮重发——服务端 ACK 是幂等 DELETE，重复删安全**）。更新 `failCount=0`、更新 `statusText` 为在线状态（含最近同步时间）。
  - 遍历 `messages`：构造外层 `RelayPacket.fromJson(JSONObject)`（或直接读 `enc`）-> `RelayCrypto.decryptInner(mediaKeyB64, enc)` 得内层 JSON -> `CommandEnvelope.fromJson(JSONObject(innerJson))`；每条 `msgId` **无论解密成功、失败、过期、重复、后续 handler 返回 true 或 false，都立刻加入 `pendingAckIds`**。外层 `expiresAtMs <= nowMs` 可跳过解密直接 ACK。解密与解析成功后调用 `incomingHandler?.invoke(env)`（用 `runCatching` 包住防异常打断循环，不要因 handler 返回 false 就不 ACK）。若本批收到过消息且处理完后 `pendingAckIds` 非空，立刻发起一轮 `waitSec=0` 快速 ACK poll。
  - `superseded == true`：空消息，延迟 `2_000ms` 再开下一轮长轮询。
  - `401`：置鉴权错误状态文本，暂停 poll 循环（或退避至配置变更）；`429/5xx`/超时/异常：`failCount++` 并按 `BackoffPolicy` 退避后继续。
  - **presence 合并**：响应 `presence` JSON 遍历每个 `mid` -> `lastSeenAgoMs`，当 `online` 或给出 `lastSeenAgoMs` 时计算 `seenMs = nowLocal - lastSeenAgoMs`，更新 `store.liveInfo[mid]?.lastSeenMs = PresencePolicy.mergeLastSeen(oldLastSeen, seenMs)`（若 `liveInfo` 无该成员且有白名单记录，参考现有 `PeerLiveInfo` 构造新条目或仅更新已存在条目，避免破坏结构；优先仅更新已存在或按 `PeerLiveInfo(memberId=mid, lastSeenMs=seenMs)` 补齐）。内存更新即时生效，落盘节流 30s 一次（调用 `FamilyStore` 现有的持久化 liveInfo 的方法——grep 查 `liveInfo` 写盘方法名，如没有公开方法则仅在内存更新并通过心跳/sync 持久，或按现有公开方法调用，不要改 `FamilyStore.kt`）。`/v1/presence` 接口客户端可选封装用于 UI 主动查询，非必须启动。
- **隔离边界**：不 `import` `FamilyEngine`（避免循环依赖），不调用 `store.claimCmdOnce`（重放认领由 B2 的 `acceptAndDispatchEnvelope` 统一完成）；`incomingHandler` 由 B2 注入。

### 验收标准
1. `python -m unittest discover -s relay-server -v` 全部通过，测试在 Windows Python 3.10+ 下总耗时建议 `< 30s`，结束后无残留非 daemon 线程挂住进程（测试 tearDown 关闭 HTTP server、关闭 sqlite 连接、`server.shutdown()` 唤醒长轮询）。
2. 服务端覆盖测试至少包括：
   - `/healthz` 无 token 200 且字段齐全（`version=1.0.0`、`service=familyguard-relay`、`tls` 布尔）；
   - 缺/错 Bearer token 401；`allowed_family_ids` 非空时跨 family 403 `family_forbidden`；
   - `targetId="*"`、短/非法 `msgId`、超长 `msgId`、`ttlSec=0/3601/1.5/True`、非法 `enc`（缺冒号/含空格/超长 64000+）、`body > 128000B` 分别返回正确 400/413；
   - `/v1/send` 正常返回 `duplicated:false` 与服务端计算的 `expiresAtMs`，同 `(familyId,targetId,msgId)` 重发返回 `duplicated:true` 和首次 `expiresAtMs`；相同 `msgId` 发给不同 target 互不冲突；
   - 服务端过期清理：`ttlSec=1` 发消息，时间推进（可单测内部时钟注入或短 sleep 1.1s 少量用例）后不再投递且新消息不受过期占额影响；
   - ACK 只删 `target_id=自己` 的消息（目标 B 用 ACK id 删目标 A 收不到的队列，目标 A 再 poll 仍能拿到自己的消息；ACK 后再次 poll 为空）；
   - at-least-once：不 ACK 时下一轮 poll 仍收到同一 `msgId`；`ORDER BY sent_at_ms,msg_id LIMIT 20` 顺序与上限正确（发 21 条首批 20 条）；
   - 长轮询：无消息 `waitSec=0` 立即返回空；后台线程 `waitSec=5` 挂起时另一线程 `/v1/send`，挂起请求在远小于 5s 内被唤醒返回消息；
   - superseded：同 `(fid,mid)` 第一个 `waitSec=10` 长轮询挂起后，发起第二个同成员 poll，第一个很快返回 `superseded:true` 且 `messages=[]`，第二个正常返回；
   - presence：A、B 都 poll 后 `online=true`、`lastSeenAgoMs` 非负；从未 poll 的 C 不在 `presence` map；`/v1/presence` 查询不刷新查询者自己的 `lastSeenAgoMs`（通过注入时钟或记录 lastPoll 验证）；
   - 队列上限单 target 100 / 全局 20000 与 429 `queue_full`（可把上限做成 `RelayServer`/`RelayStore` 构造函数默认参数 `max_per_target=100, max_global=20000`，单测传入小值如 3/5 测逻辑 + 断言默认值 100/20000）；
   - 令牌桶 20r/s 突发 60：`RateLimiter` 独立单测（突发 60 次通过、第 61 次拒绝、时间前进 0.5s 补充 10 token），集成层验证超限返回 429 `rate_limited`；
   - `--prefix=/fg` 时 `/fg/healthz`、`/fg/v1/send`、`/fg/v1/poll` 正常，不带 `/fg` 的 `/v1/send` 404。
3. `RelayManager.kt` 严格实现 7 个方法 + `incomingHandler` 属性；`Connection: close`、connectTimeout 8000、普通读超时 15000、长轮询 `(waitSec+10)*1000` 且默认 `waitSec=25`；证书 pin 只信 leaf cert SHA-256；401 暂停与状态文本、superseded 2s 延迟、`pendingAckIds` 上限 500/每批 200/200 后移除、所有结果均 ACK、presence 30s 节流合并均符合契约。
4. 只新增 6 个列出的文件，未改其他文件、未改 `build.gradle`、无新增 Gradle/pip 依赖、未 git commit。

### 自测方法
1. 服务端单测（仓库根执行）：
   `python -m unittest discover -s relay-server -v`
   （Windows 无 `python` 命令时用 `py -3 -m unittest discover -s relay-server -v`。）
2. 手动冒烟（可选但推荐）：用临时目录配置与随机端口启动 `python relay-server/relay_server.py --config <临时配置>`，用 `curl.exe http://127.0.0.1:<port>/healthz` 与带 token 的 `curl` POST `/v1/send` / `/v1/poll` 验证一次即关闭服务、删除临时数据库文件（不要在工作区留下 `data/*.db` 未清理垃圾；`relay-server/data/` 本就会被 gitignore，但也不要保留测试临时 token 配置）。
3. Kotlin 编译检查：
   `./gradlew.bat compileDebugKotlin --offline`
   - 若编译报错来自 **B1B 正在并行编写的** `RecoveryManager.kt` 等他人文件，**不要修改对方文件**，把报错原文记录到给主理人的交付说明中（主理人会合并后统一编译验证）。
   - 若报错来自本卡自己的 `RelayManager.kt`（或 B0 已提交文件接口理解错误——若是 B0 接口疑问先联系主理人，不得改 B0 文件），修复自身文件直到通过或仅剩 B1B 并行半成品错误。
4. `git status --short` 确认只有本卡 6 个文件新增。**不要执行 `git commit` / `git push`**。

---

## 【B1B】恢复密码 Android 适配 + 锁机防退出执行端 + 8/9 权限确认执行与 UI

- **所属批次**：Batch 1（与 B1A 并行，文件零重叠）
- **负责人**：1 名 Android 全栈开发
- **前置依赖**：B0 完成且全绿（依赖 `RecoveryModels.kt` 的 `RecoverySession`/`RecoveryState`/`RecoveryReducer`/`RecoveryEffect`/`RecoveryPasswordGate`/`RecoveryInboxRules`/`RecoveryInboxItem`，`PermissionModels.kt` 的 `ManualPermissionRules`/`RequestKind.MANUAL_CONFIRM_RESET`，`LockPolicyRules`，`FamilyStore.dpPrefs()`）。

### 目标
实现本机私有恢复密码的门禁与持久化审批闭环（`RecoveryManager`）、本机锁机页「提交解锁申请」交互、DO/DA_ONLY/NONE 三档真实锁机能力与防退出兜底（`LockController`/`LockMachineActivity`/`FamilyA11yService`）、第 8/9 类权限手动确认三按钮与 7/9 统计展示修复（`PermissionCatalog`/`PermissionCenterActivity`）。

### 输入输出
- **输入**：B0 纯 JVM 类与 `FamilyStore`/`LockController` 现有 API。开始前先读：
  - `LockController.kt`（`engageLock` L138 起、`enforceLockPolicies` L238 起、`unlock` L207、`applyBaseAntiTamper`、`applyLockdownRestrictions`、`launchLockScreen` L271）、
  - `ui/LockMachineActivity.kt`（`tryLocalUnlock` L282–302、`lockIntoTask` L304–312、`onNewIntent`/`onStart`/`onKeyUp`/`onBackPressed`、UI 构建代码）、
  - `PermissionCatalog.kt`（`MANUAL_CONFIRM_MARK` 现有 `performManualAction` 分支、`markManualConfirmed`、`evaluateVendorAutostart`/`evaluateMiuiBgPopup`、厂商 Intent 启动与回退逻辑）、
  - `PermissionCenterActivity.kt`（`renderCategories` 按钮区、`buildSummaryText`/摘要/banner/轮询代码）。
- **输出**：`RecoveryManager` 可被 B2 注入 `transport` 与接收信封驱动；锁机页与权限页可直接编译运行（引用 `FamilyActivity` 仅用于通知点击 Intent，类本身已存在）。

### 精确文件清单（只允许新增/修改以下 6 个文件）
1. `app/src/main/java/com/neubofy/veto/family/recovery/RecoveryManager.kt`（新建，包 `com.neubofy.veto.family.recovery`）
2. `app/src/main/java/com/neubofy/veto/family/lock/LockController.kt`（修改）
3. `app/src/main/java/com/neubofy/veto/family/ui/LockMachineActivity.kt`（修改）
4. `app/src/main/java/com/neubofy/veto/family/permissions/PermissionCatalog.kt`（修改）
5. `app/src/main/java/com/neubofy/veto/family/permissions/PermissionCenterActivity.kt`（修改）
6. `app/src/main/java/com/neubofy/veto/family/a11y/FamilyA11yService.kt`（**只准改 `BOUNCE_SETTINGS_TO_LOCK` 分支去掉 `GLOBAL_ACTION_HOME`，其余一行不动**）

> `FamilyA11yService.kt` 有 3 处 `GLOBAL_ACTION_HOME`：约 L134（非本分支）、约 L143（`A11yRules.Action.BOUNCE_SETTINGS_TO_LOCK` 分支内）、约 L189（其他函数）。**只改 `BOUNCE_SETTINGS_TO_LOCK` 分支那一处**：去掉 `BACK -> GLOBAL_ACTION_HOME -> 拉锁机页` 中的 `GLOBAL_ACTION_HOME`，保留返回或直接重拉锁机页（如 `LockController.launchLockScreen(applicationContext)` 或启动 `LockMachineActivity` 的 `FLAG_ACTIVITY_NEW_TASK|FLAG_ACTIVITY_REORDER_TO_FRONT` Intent），不主动把桌面 Launcher 拉到前台。绝不动其他两处。

### 冻结签名与接口契约

#### A. `RecoveryManager.kt`（Android 单例 `RecoveryManager.get(ctx)`，包 `com.neubofy.veto.family.recovery`）
- 传输接口与属性：
  ```kotlin
  fun interface RecoveryTransport {
      fun sendTo(targetMemberId: String, action: String, params: Map<String, String>, ttlSec: Long): Boolean
  }
  var transport: RecoveryTransport? // 默认 null
  ```
  **严禁 `import` 或直接引用 `RelayManager`**；也不直接 `import FamilyEngine`（通过注入的 `transport` 发包）。
- 持久化位置：
  - 恢复密码门（DP，用 `store.dpPrefs()`）：键自定义清晰常量（如 `rec_gate_salt`、`rec_gate_hash`、`rec_gate_iter`（默认 120000）、`rec_gate_fail`、`rec_gate_until`）。**salt/hash 只写本机 DP，永不写 CE、永不放进任何广播/sync params**。
  - 会话（DP）：`"recovery_session_v1"` 存 `RecoverySession.toJson().toString()`，写盘一律 `.commit()`。
  - 收件箱（CE）：`app.getSharedPreferences("recovery_inbox_v1", Context.MODE_PRIVATE)` 内 `"items"` JSON 数组；每次读取时先按 `nowMs` 清理 `expiresAtMs <= nowMs` 的过期项（有清理则写回），上限 50。
- 内部串行与事务规则：
  - 用一把私有锁 `private val lock = Any()` 保护 gate、session、inbox 读改写；**`submitRecoveryPassword` 的 PBKDF2 计算本身在调用方工作线程执行（不要在函数内部切线程/异步化）**，但 120k PBKDF2 计算不要长时间持有会话 `synchronized` 锁阻塞网络回调：先读取当前 gate 快照 -> 在锁外执行 `gate.verify(plain, nowMs)`（含 120k PBKDF2）-> 再进入 `synchronized(lock)` 内重读最新 gate/session 做合并或更新 gate 失败/成功状态 -> reducer -> 写 DP `commit()` 成功后才执行 effects。（简单实现也可把 `gate.verify` 放锁外、结果与计数落 DP 放锁内原子 commit，注意并发失败计数不丢；测试与功能以“单线程调用语义严格符合契约”为准）。
  - **执行顺序铁律**：`synchronized` 锁内读会话 -> 调 reducer -> DP `recovery_session_v1` `commit()` 成功后才执行返回的 effects（`PersistOnly` 不触发外部动作；`BroadcastRequest` 遍历 `store.activeMembers().keys.filter { it != store.myMemberId() }` 逐个调 `transport?.sendTo(memberId, "recovery_unlock_request", paramsMap, 600L)`；`BroadcastCancel` 同样 fan-out `"recovery_unlock_cancel"` params `mapOf("requestId" to rid)`，`ttlSec=300L`；`ExecuteUnlock` 见下）。若 `commit()` 返回 false：不执行任何广播/解锁 effect，返回中文持久化失败错误。若 `transport == null`：`Broadcast*` 发送失败计数/记日志，不崩溃；`status`/返回文案如实提示中继或直连通道未就绪（已持久化的 PENDING 会话可由后续 `restoreAndTick()` 的 30s 重发 effect 补发）。
- 方法契约：
  - `fun hasRecoveryPassword(): Boolean`：DP 中 `salt` 与 `hash` 均非空。
  - `fun setRecoveryPassword(oldPlain: String?, newPlain: String): String`：
    - 若 `store.isLocked` 或 `!store.isUserUnlockedNow()`：返回 `"锁机中或尚未完成首次解锁，不能设置/修改恢复密码"`；
    - 若 `hasRecoveryPassword()`：必须先有 `oldPlain` 且用现有 gate `verify(oldPlain, nowMs)` 验证，失败（含 Frozen/Wrong）返回中文错误（如 `"原恢复密码错误"` 或 `"恢复密码已冻结，请 X 秒后再试"`）；
    - 校验 `newPlain.length in 8..64` 否则返回 `"恢复密码长度须为 8～64 位"`；`RecoveryPasswordGate.create(newPlain)` 生成新 salt/hash（重置 fail/until），DP `.commit()` 成功返回 `""`，失败返回中文错误。同时若当前非锁机会话残留可保持不动。
  - `fun submitRecoveryPassword(plain: String): String`（返回 `""` 表示已受理/进入申请状态，`非空` 为中文提示/错误，供锁机页状态栏显示；建议成功提交也返回非空中文状态说明或按 UI 约定——契约只规定 `setRecoveryPassword` 返回 `""` 成功，`submitRecoveryPassword` 返回 String 供 UI 提示，在 `LockMachineActivity` 中直接展示返回值或追加会话状态即可，保持自洽并在方法 KDoc 写清）：
    - 未设恢复密码：返回 `"本机未设置恢复密码，请联系家人远程解锁"`，不生成申请。
    - 冻结中（`nowMs < gate.lockedUntilMs`）：返回 `"恢复密码尝试过于频繁，请 X 秒后再试"`（不跑 PBKDF2 也可，若跑了由 gate 处理亦可）。
    - 调 `gate.verify(plain, nowMs)` 得到 `outcome`，先把 gate 更新（salt/hash/iter/fail/until）写 DP（与 session 更新协调，确保成功和失败计数都持久化，失败也落 DP commit）。
    - 密码错误：调 `RecoveryReducer.onPasswordFailed`（若有过期清理一并 commit），返回中文错误（剩余可尝试次数或冻结秒数）。
    - 密码正确：调 `RecoveryReducer.onPasswordVerified(session, nowMs, newRequestId = CryptoBox.randomToken(12))`（注意 PENDING 30s 内重复提交 reducer 不生成新广播、不换 id 不延时——但注意传入的 `newRequestId` 只在新建分支使用，不得覆盖原 id）。commit session 成功后执行 effects：`BroadcastRequest` 广播 params 必须严格为 `mapOf("requestId" to requestId, "requesterId" to store.myMemberId(), "requesterName" to 本机设备名(从 store.activeMembers()[myId]?.deviceName 或 Build.MODEL 获取), "requestedAtMs" to session.createdAtMs.toString(), "expiresAtMs" to session.expiresAtMs.toString(), "reason" to "recovery_password")`，action `"recovery_unlock_request"`，`ttlSec = 600L`。
  - `fun cancelPendingRequest()`：调 `RecoveryReducer.onCancel` 并 commit，成功后执行 `BroadcastCancel`（fan-out `"recovery_unlock_cancel"`，`mapOf("requestId" to oldRid)`，`ttlSec = 300L`）。
  - `fun approveInbox(requestId: String, approve: Boolean): String`：从 CE 收件箱找 `requestId` 对应项；找不到返回中文 `"申请不存在或已过期"`；目标成员为 `item.requesterId`（须仍在本机白名单 active 成员中，否则提示并移除卡）；调用 `transport?.sendTo(item.requesterId, if (approve) "recovery_unlock_approval" else "recovery_unlock_reject", mapOf("requestId" to requestId, "decision" to if (approve) "approve" else "reject"), 300L)`；发送返回 true 后本地移除该收件箱卡并保存，返回 `""`；若 `transport == null` 或发送 false，返回 `"直连/中继通道未就绪，批准/拒绝指令未发出"`（卡可保留供重试，或按契约本地移除——契约写“本地移除收件箱卡”，为严格对齐：**本地移除收件箱卡并持久化**，但发送失败时返回非空中文提示告知未送达，发送成功返回 `""`）。
  - `fun onLockEngaged()`：调 `RecoveryReducer.onLockEngaged(nowMs)` 得干净 `LOCKED` 会话并 DP commit（触发时机由 B1B `LockController.engageLock` 末尾回调或 B2 回调触发；若 `LockController` 内部直接调 `RecoveryManager.get(app).onLockEngaged()` 与 `onLockEngagedCallback` 会重复但幂等，二选一避免重复——统一按契约：`LockController` 暴露 `var onLockEngagedCallback: (() -> Unit)?`，在 `engageLock` 末尾触发 `onLockEngagedCallback?.invoke()`，并在 `engageLock` 末尾若无回调也可安全调用 `RecoveryManager.get(app).onLockEngaged()`；推荐 `LockController` 内直接 `runCatching { RecoveryManager.get(app).onLockEngaged() }` + 调 `onLockEngagedCallback?.invoke()`，二者都幂等无副作用）。
  - `fun restoreAndTick()`：读取 DP 会话；先按 `isDeviceLocked`（用 `KeyguardManager.isDeviceLocked`（API 23+，minSdk 24 可用）或 `KeyguardManager.isKeyguardLocked`）与 `nowMs` 在会话恢复路径调用 `restoreOnBoot` / 常态路径调用 `onTick`（**服务周期调用 `restoreAndTick()` 走 `onTick` 处理 30s 重播和过期；开机/服务启动首次恢复时先用 `restoreOnBoot`**——可用一个 `@Volatile private var restoredOnce = false` 标记，首次 `restoreAndTick()` 调 `restoreOnBoot`，之后调 `onTick`）；若会话变化先 commit，commit 成功再执行 effects（含 `restoreOnBoot` 返回的 `ExecuteUnlock(session.approvedCmdId)`——执行后记得调 `onUnlockDone` commit，防止每次 tick 重复解锁）。
  - `fun handleRecoveryEnvelope(env: CommandEnvelope): Boolean`：只处理以下 4 种 action，其他 action 返回 `false`：
    - 通用校验：`env.senderId` 在本机 active 白名单（`store.activeMembers()[env.senderId] != null` 或 `store.activePublicKeys().containsKey(env.senderId)`）——所有 `recovery_*` 均要求有效白名单发送者。
    - `"recovery_unlock_request"`：`env.params["requesterId"] == env.senderId`（不等直接返回 false）；解析 `requestId`（非空）、`requesterName`（默认 `env.params["requesterName"] ?: ""`）、`requestedAtMs`（`toLongOrNull` 默认 `env.ts`）、`expiresAtMs`（`toLongOrNull` 默认 `now + 600_000`），`reason` 默认 `"recovery_password"`，`senderCmdId = env.cmdId`；调 `RecoveryInboxRules.upsert(...)`（activeMemberIds 传 `store.activeMembers().keys`，`selfMemberId = store.myMemberId()`），有变化写 CE prefs；**仅当新建卡（isNew=true）时发高优先级通知**：渠道 `"family_recovery_requests"`（IMPORTANCE_HIGH，小图标复用 `com.neubofy.veto.R.drawable.ic_notifications`），标题如 `"家人申请远程解锁（待审批）"`，内容显示申请人名称，点击 Intent 指向 `Class.forName("com.neubofy.veto.family.ui.FamilyActivity")` 或直接 `com.neubofy.veto.family.ui.FamilyActivity::class.java`（推荐直接引用已存在的类，避免字符串写错），`putExtra("open_recovery_inbox", true)`，flags `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_CLEAR_TOP`，用 `PendingIntent.getActivity(..., FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE)`。若本机自身 `store.isLocked` 也照发通知（用户点通知会到 `FamilyActivity`，被其锁机守卫重定向回锁机页，符合契约描述）。返回 `true`。
    - `"recovery_unlock_approval"`：仅当 `env.params["decision"] == "approve"`（或无 decision 字段默认 approve，兼容起见检查 `decision != "reject"` 且 action 为 approval）且 `env.senderId != store.myMemberId()` 时，调 `RecoveryReducer.onApproval(session, store.myMemberId(), activeIds, approverId = env.senderId, approverCmdId = env.cmdId, requestId = env.params["requestId"] ?: "", nowMs)`；若会话有变化 commit，commit 成功后若 effects 含 `ExecuteUnlock`：执行 `LockController.unlock(app, false)` 并审计 `store.audit(...)`，随后调 `RecoveryReducer.onUnlockDone(session, System.currentTimeMillis())` 再 commit `UNLOCK_EXECUTED`。返回是否接受了本次审批（accepted 为 true，重复/过期/非 PENDING 忽略返回 false 或 true 均可——建议 reducer 实际产生 `ExecuteUnlock` 时返回 true，忽略返回 false，并在测试中固定）。
    - `"recovery_unlock_reject"`：校验 `env.senderId != store.myMemberId()`，调 `RecoveryReducer.onReject(..., rejectorId = env.senderId, requestId = ...)`，commit 后返回 true（无 effect）。
    - `"recovery_unlock_cancel"`：**对方（申请者）撤销广播**，用 `RecoveryInboxRules.removeCancel(existing, requesterId = env.senderId, requestId = env.params["requestId"] ?: "", nowMs)` 删除收件箱里属于该申请者的匹配卡并保存（不要误调本地 `onCancel` 把自己作为申请者的会话也取消掉，除非本机也是该申请者——此处只清收件箱最干净安全），返回 true。
  - `fun onRemoteMemberUnlock(env: CommandEnvelope)`：`env.senderId != store.myMemberId()` 且 `env.senderId` 在白名单 active 成员中 -> 若 `store.isLocked` 则 `LockController.unlock(app, false)` 并 `store.audit(...)` 记录由哪位成员签名解锁（同时可把当前 PENDING/APPROVED 会话收敛为 `onUnlockDone` 清掉避免悬挂，可选但推荐）。
  - `fun inboxItems(): List<RecoveryInboxItem>`：读 CE 收件箱，清理过期并写回后按 `requestedAtMs` 倒序或原顺序返回副本。
  - 供 UI 查询会话状态辅助方法（可额外暴露 `fun currentSession(): RecoverySession`）：`LockMachineActivity` 定时刷新状态需要读 `RecoveryManager.get(app).currentSession()`，请在本卡自行增加该 public 只读方法（不违反冻结契约，冻结契约列出的是必须有的方法，允许补充 UI 必需的简单 getter）。

#### B. `LockController.kt` 契约
- 新增：
  ```kotlin
  fun lockCapabilityLevel(ctx: Context): String = LockPolicyRules.level(isDeviceOwner(ctx), isAdminActive(ctx))
  var onLockEngagedCallback: (() -> Unit)? = null
  ```
  （放 `object LockController` 内，确认 `LockController` 当前声明形式——前面 grep 看是 `object` 风格静态调用 `LockController.unlock(ctx, ...)`，按现有声明加成员）。
- **DO 锁机策略**（仅 `isDeviceOwner(app)` 分支）：
  - 保留 `dpm.setLockTaskPackages(a, arrayOf(app.packageName))`；
  - `dpm.setLockTaskFeatures(a, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)`：**把现有代码里的 `LOCK_TASK_FEATURE_NONE or DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK` 去掉附加 flag，严格改为 `LOCK_TASK_FEATURE_NONE`**（`engageLock` 与 `enforceLockPolicies` 两处都改，最小防退出面）；
  - 保留 `setKeyguardDisabled(a, true)`（仅 DO！）、`setStatusBarDisabled(a, true)`、禁用用户限制等原有 DO 限制；绝不把 DO 专属调用放到非 DO 分支。
- **非 DO 锁机**（`!isDeviceOwner(app)` 且 `isAdminActive(app)` 时）：
  - **绝不调用任何 DO API（如 `setLockTaskPackages`/`setKeyguardDisabled`/`setStatusBarDisabled`）**，**绝不 `setKeyguardDisabled(true)`**。
  - 在 `engageLock` 非 DO 路径：先 `launchLockScreen(app)`，然后延迟约 `300ms` 调 `dpm.lockNow()`（激活 DA 前提下；用现有协程/Handler 延迟，例如 `Handler(Looper.getMainLooper()).postDelayed({ runCatching { dpm(app).lockNow() } }, 300L)`），依靠锁机页 Manifest 已有的 `showWhenLocked=true`/`turnScreenOn=true` 让锁机页显示在系统 Keyguard 上层；在关键逻辑中文注释与 `lockCapabilityLevel` 文档中诚实写明「非 DO 依赖系统 Keyguard + lockNow 兜底，时序未经全部 ROM 真机验证」。`enforceLockPolicies` 非 DO 路径若屏幕已亮/锁机页不可见时也做兜底拉起（不要每 3s 无意义循环 `lockNow()` 把正在输密码的锁机页反复压灭——只在页面不可见或刚 engage 时 `lockNow`，重点靠 3s 循环检查 `launchLockScreen` + FSI 通知兜底）。
  - **高优先级 `FullScreenIntent` 通知兜底拉锁机页**：在 `LockController` 增加私有/内部方法（如 `postLockFullScreenIntent(ctx)`），创建通知渠道（如 `"family_lock_shield"`，IMPORTANCE_HIGH），用 `NotificationCompat.Builder` 设置 `setCategory(NotificationCompat.CATEGORY_CALL)`、`setPriority(NotificationCompat.PRIORITY_MAX)`、`setFullScreenIntent(PendingIntent.getActivity(app, reqCode, Intent(app, LockMachineActivity::class.java).addFlags(FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP), FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE), true)` 并 `setContentIntent` 同一 PendingIntent、`setOngoing(true)`，`NotificationManager.notify(...)` 发出。`USE_FULL_SCREEN_INTENT` 权限已在 Manifest 声明，无需改 Manifest；本方法在 `engageLock` 非 DO 分支与 `enforceLockPolicies` 非 DO 发现 `!LockMachineActivity.isVisible` 时调用。注意非 DO 用户撤销通知权限时 FSI 也可能受限——注释诚实说明，不夸口 100% 防退出。
  - `launchLockScreen(ctx)` 可增加 `FLAG_ACTIVITY_REORDER_TO_FRONT` 或保持现有 flags 视实测效果而定（不要破坏 singleTask 语义），异常不静默吞到无痕迹（至少 `VetoLog` 或 `runCatching` 记录）。
- **`engageLock` 末尾**：调用 `onLockEngagedCallback?.invoke()`（用 `runCatching` 包住防异常中断锁机流程），并触发 `RecoveryManager.get(app).onLockEngaged()`（若直接调用则 B2 不必重复接线回调，但保留回调供外部扩展）。

#### C. `LockMachineActivity.kt` 契约
- `taskAffinity` 由 B2 在 Manifest 改为 `com.neubofy.veto.locktask`（本卡不改 Manifest）。
- `lockIntoTask()` 在非 DO 时不要因 `isLockTaskPermitted=false` 强抛异常；`onStart()` 与 `onNewIntent(intent)` 中都调用 `lockIntoTask()`（仅当 `store.isLocked` 为 true 时），并确保 `store.isLocked` 为 true 时页面保持前台。
- `onKeyUp`：非锁机态（`!FamilyStore.get(this).isLocked`）**不吞键**（返回 `super.onKeyUp(keyCode, event)`）；仅锁机态拦截音量键等导航/音量键。
- `onBackPressed`：锁机态继续拦截（`return` 或仅提示不可退出）；非锁机态允许正常退出或保持原逻辑。
- **恢复密码 UI 改造**（替换现有 `tryLocalUnlock` 家庭口令直解路径）：
  - 家庭口令不再用于本机锁机页直解：移除/停用点击按钮直接调 `FamilyStore.verifyPasscodeLocal` 成功后 `LockController.unlock` 的逻辑；若界面需保留提示文案，明确写「家庭口令不能解锁本机，请使用本机专用恢复密码或联系家人远程解锁」。
  - 输入框 hint 改为「本机专用恢复密码」，提交按钮文字改为「提交解锁申请」。
  - 点击按钮：先禁用按钮防重复点击，起后台线程（如 `Thread { ... }.start()` 或协程 IO）调用 `RecoveryManager.get(app).submitRecoveryPassword(plain)`，**UI 线程回调里立即把输入框 `setText("")` 清空**并恢复按钮可用，把返回文案/当前会话状态显示到状态 TextView（不要只弹 Toast）。
  - 状态定时刷新：用 `Handler(Looper.getMainLooper())` + `Runnable` 每 `2_000ms`（页面 `onResume` 启动、`onPause`/`onDestroy` removeCallbacks 防泄漏）读取 `RecoveryManager` 的当前会话与 `hasRecoveryPassword()`：
    - 未设置恢复密码：显示「未设置本机专用恢复密码，请联系家人远程解锁」；
    - `UNLOCK_REQUEST_PENDING`：显示「等待家人审批 · 剩余约 X 秒 · 拒绝数 N」等（剩余秒数 `maxOf(0, (expiresAtMs - now)/1000)`），并显示**取消申请按钮**（调用 `RecoveryManager.get(app).cancelPendingRequest()` 后刷新）；非 PENDING 隐藏或禁用取消按钮；
    - `UNLOCK_REQUEST_APPROVED`：显示「已获 X 批准，正在执行解锁…」；
    - `LOCKED` 且 `lastOutcome == "EXPIRED"`：显示「申请已超时，请重新提交」；`lastOutcome == "CANCELLED"`：显示「申请已取消」；
    - 其他状态显示基础说明；锁机已解除时 Activity 按原有 unlock 广播/`LockController.unlock` 流程 finish（确保 `LockController.unlock` 原有释放锁机与 finish 行为不被破坏）。

#### D. `PermissionCatalog.kt` 契约
- 存储键 `perm_manual_confirm_<CAT>`（`<CAT>` 用现有代码的 key 后缀，如 `category.name`，与现有代码保持一致）：
  - 值改为 JSON 字符串 `{"confirmedAtMs":...,"lastVisitedMs":...}`；
  - 读函数兼容旧值：若字符串 trim 后全为数字（`toLongOrNull() != null` 且非 JSON 对象），解析为 `ManualConfirmRecord(confirmedAtMs = s, lastVisitedMs = 0L)`；解析失败/空返回 `ManualConfirmRecord()`。
  - 私有/内部读写辅助 `readManualConfirm(cat)` / `writeManualConfirm(cat, rec)`。
- cat8（`VENDOR_AUTOSTART`）与 cat9（`MIUI_BG_POPUP`）在**适用时**（现有 `supportsAutostartStrategy` / `supportsMiuiBgPopup` 判定不变；不适用时保持原有 `NOT_APPLICABLE` 单条子项逻辑不变）的子项列表固定提供：
  - `sub`：`requestKind = RequestKind.VENDOR_SETTINGS_PAGE`，label 含「去系统设置页手动开启」，`state` 根据是否 `isConfirmed` 给 `MANUAL_CONFIRMED` 或 `MANUAL_CONFIRM_NEEDED`（保持计数语义清晰）；
  - `confirmSub`：`requestKind = RequestKind.MANUAL_CONFIRM_MARK`，**始终放进子项列表**（按钮始终显示，key 固定如 `"confirm_manual"` 供 UI/测试识别）；detail 文案：`isConfirmed` 时显示确认时间（格式化日期时间字符串），若 `lastVisitedMs > confirmedAtMs`（即 `!isConfirmed` 但 `confirmedAtMs > 0`）显示「上次确认后又进入过设置页，需重新确认」，未确认时显示「无系统查询 API，请手动开启后点此确认」；`state` 相应为 `MANUAL_CONFIRMED` 或 `MANUAL_CONFIRM_NEEDED`；
  - `resetSub`：`requestKind = RequestKind.MANUAL_CONFIRM_RESET`，label「未开启 / 重置确认」，**仅当 `ManualPermissionRules.isConfirmed(rec)` 为 true 时才放进 `subItems` 列表**（`!isConfirmed` 时不放进列表）。
  - 子项列表包含上述项后，确保 `PermissionPolicyEngine.aggregateCategory` 汇总正确（**注意**：若 `resetSub` 的 `state` 设为 `MANUAL_CONFIRM_NEEDED`（`countsAsReady=false`）放进已确认类别的 `subItems`，会把 `aggregateCategory` 拉成 `PARTIAL` 从而破坏已确认状态！**正确做法**：`resetSub` 作为操作按钮项，其 `state` 设为 `MANUAL_CONFIRMED`（与已确认整体一致，`detail` 写明“点击可撤销本次手动确认标记”）或 `NOT_APPLICABLE`（不计入 applicable 子项）——推荐 `state = GrantState.MANUAL_CONFIRMED` 或 `NOT_APPLICABLE`，并在自测中验证“已确认时类别 overall 为 `MANUAL_CONFIRMED` 且 `computeReadyStats` 就绪数 +1”）。同理 `confirmSub` 已确认时 `state = MANUAL_CONFIRMED`，`sub` 在 `isConfirmed` 时 `state` 也给 `MANUAL_CONFIRMED`（detail 注明状态依据为手动确认），保证未重置前整类状态稳定为 `MANUAL_CONFIRMED`。
- 动作分发（`performManualAction` 或对应 Intent 执行函数）：
  - `VENDOR_SETTINGS_PAGE`：执行现有跳厂商设置页逻辑（含候选 Intent `resolveActivity` 与回退系统应用详情页 `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`）；**只有 `startActivity` 真正成功（try 内未抛 `ActivityNotFoundException`/`SecurityException` 完成调用，含回退 `startActivity` 成功）后**立刻 `rec = ManualPermissionRules.onVisited(rec, nowMs)` 持久化，返回成功；全部 Intent 启动失败则不写 `onVisited`。
  - `MANUAL_CONFIRM_MARK`：调 `ManualPermissionRules.onConfirmed(rec, nowMs)` 持久化并触发刷新回调。
  - `MANUAL_CONFIRM_RESET`：调 `ManualPermissionRules.onReset()` 持久化并触发刷新回调。
  - 旧的 `markManualConfirmed` 若被外部引用，改为内部走 `ManualPermissionRules.onConfirmed` 保持兼容，不破坏公开签名。

#### E. `PermissionCenterActivity.kt` 契约
- 锁机守卫：`onCreate`（`setContentView`/buildRoot 之前尽早检查）与 `onResume` 中：若 `FamilyStore.get(this).isLocked` 为 true，立即 `LockController.launchLockScreen(this)` 并 `finish()`、`return`，不再展示权限页。注意避免正常非锁机状态下误触发。
- 按钮区：在 `renderCategories` 中，**遍历 `catState.subItems.filter { it.requestKind != RequestKind.NONE }` 每个子项各渲染一个按钮**（删除或替换原来只渲染 `catState.nextSub` 单按钮的逻辑）；点击按钮调用 `PermissionCatalog` 对应的动作分发并立即触发一次界面刷新。`MANUAL_CONFIRM_RESET` 按钮文案使用子项 label（或明确「未开启 / 重置确认」），点击分支调 reset 逻辑并刷新。未确认时 cat8/9 至少能看到「去系统设置页手动开启」和「我已开启（确认）」两个按钮（确认按钮 label 含清晰手动确认含义，避免误导为系统已检测开启）。
- 摘要显示：用 `PermissionPolicyEngine.computeReadyBreakdown(categories)` 得 `Triple(S, M, T)`，摘要显示 `R/T（系统检测 S + 手动确认 M）`（其中 `R = S + M`，同时核对 `computeReadyStats` 的 `ready` 等于 `R`——若 `aggregateCategory` 按契约实现二者必然一致；写代码时直接展示 `R/T（系统检测 S + 手动确认 M）` 并断言/自测一致）。
- banner 与 `buildSummaryText` 文案：明确写清
  - 第 1～7 类权限基于系统公开 API 实时检测，撤销后可识别；
  - 第 8/9 类（厂商自启动/后台弹出界面）**无公开查询 API**，App 无法自动感知系统内真实开关或撤销，仅以手动确认与确认时间为准；
  - 清除应用数据或再次进入系统设置页（回来后需重新确认）会使原确认失效/需重新确认。
  （删除或修正任何笼统的「9 类全部撤销都能立即识别」措辞。）
- 轮询（每 2.5s）与 `onResume` 刷新只读取 `evaluateAll` 与存储，**绝不调用** `onConfirmed`/`onVisited`/`onReset` 写确认状态。

### 验收标准
1. `RecoveryManager` 未 `import` `RelayManager` 或 `FamilyEngine`，发送一律走 `transport`；密码 salt/hash 仅存本机 DP 不出现在任何网络参数；`submitRecoveryPassword` 由调用方线程执行 120k PBKDF2；reducer 会话在锁内 DP `commit()` 成功后才执行 effects；非白名单/自批（`approverId == myMemberId`）/错误 requestId/过期/非 PENDING 审批一律不触发 `LockController.unlock`。
2. 本机锁机页不再能通过家庭口令直解；输入正确恢复密码只发起申请并广播给 `activeMembers - self`；30s 内重复正确密码不重广播不换 id；批准到位且 reducer commit 成功后执行 `LockController.unlock(app, false)` + `onUnlockDone` commit；拒绝只计数不影响后续他人批准；取消/30s 重播/过期/重启恢复均符合契约。
3. `LockController` 非 DO 分支无 `setKeyguardDisabled(true)` 或 `setLockTaskPackages` 等 DO 调用；DO `setLockTaskFeatures` 参数为 `LOCK_TASK_FEATURE_NONE`；新增 `lockCapabilityLevel` 与 `onLockEngagedCallback`；非 DO 有 `lockNow()`（激活 DA 时）与 FSI 高优先级通知兜底，并有真机时序诚实注释；`LockMachineActivity` `onStart`/`onNewIntent` 重入锁任务、`onKeyUp` 非锁机不吞键。
4. `PermissionCenterActivity` 按所有非 `NONE` 子项渲染按钮，不再只渲染 `nextSub`；手动确认后第 8/9 类进入 `MANUAL_CONFIRMED` 且 `computeReadyBreakdown` 的 `M` 与 `R` 增加；再次访问设置页后 `isConfirmed` 变 false（需重新确认）、重置后 `M` 减 1；轮询/onResume 不写确认状态；摘要与 banner 文案诚实；锁机时本 Activity 也重定向锁机页。
5. `FamilyA11yService.kt` 除 `BOUNCE_SETTINGS_TO_LOCK` 分支去掉 `GLOBAL_ACTION_HOME` 外无任何 diff。仅改 6 个列出的文件，未改 `FamilyEngine`/`FamilyActivity`/`FamilyLinkService`/`AndroidManifest`/`build.gradle`，未 git commit。

### 自测方法
1. 编译主源码（B1A 并行期间若 `RelayManager.kt` 半成品报错，只记录不改对方文件）：
   `./gradlew.bat compileDebugKotlin --offline`
   要求输出无 `RecoveryManager.kt`、`LockController.kt`、`LockMachineActivity.kt`、`PermissionCatalog.kt`、`PermissionCenterActivity.kt`、`FamilyA11yService.kt` 自身的编译错误（可以额外用 `./gradlew.bat testDebugUnitTest --offline` 确认 B0 纯 JVM 测试仍全绿）。
2. `git diff app/src/main/java/com/neubofy/veto/family/a11y/FamilyA11yService.kt` 人工检查只动 `BOUNCE_SETTINGS_TO_LOCK` 分支；`git diff --stat` 核对只动本卡 6 个文件。
3. 代码内自审静态检查（命令辅助）：
   - `grep -n "GLOBAL_ACTION_HOME\|setKeyguardDisabled\|setLockTaskPackages\|setLockTaskFeatures\|lockNow" app/src/main/java/com/neubofy/veto/family/lock/LockController.kt` 核对非 DO 分支无 DO 调用、`setLockTaskFeatures` 只用 `LOCK_TASK_FEATURE_NONE`；
   - `grep -n "RelayManager\|FamilyEngine" app/src/main/java/com/neubofy/veto/family/recovery/RecoveryManager.kt` 应无输出。
4. 如本地有可用的 Android 模拟器/真机，安装 debug 包手测：权限中心第 8/9 类出现多个按钮 -> 点去设置页 -> 点确认 -> 状态显示 `MANUAL_CONFIRMED` 且摘要 `M+1` -> 再点去设置页返回后提示需重新确认 -> 重置后恢复待确认；恢复密码设置与锁机页提交/取消流程（无网络时 `transport` 未注入也应诚实提示不崩溃）。没有设备则在交付说明中注明「未跑真机 UI，已做静态与编译验证」。
5. **不要执行 `git commit` / `git push`**，完成后向主理人报告文件清单与自测输出。

---

## 【B2】引擎路由、双通道发送、锁机与恢复集成、UI 配置与审批入口、Manifest/版本/文档

- **所属批次**：Batch 2（集成单卡，单人执行）
- **负责人**：1 名核心 Android 全栈开发
- **前置依赖**：B1A、B1B 均已完成并通过各自自测（B0 已合入工作区基础）。B2 开始前先通读 B1A `RelayManager` 与 B1B `RecoveryManager` 的真实 public 方法签名与返回约定，按本文契约接线，不臆造方法。

### 目标
把中继客户端、LAN 直连、Ed25519 信封路由、重放认领、锁机防退出守卫、恢复审批与恢复密码管理、peer 心跳在线、权限/锁机入口守卫、SIM 防空卡误锁、证据 summary 加密与文档版本全部串成闭环，做到可编译、可跑全量单测、逻辑自洽且文案诚实。

### 输入输出
- **输入**：B0/B1A/B1B 已完成的所有模块与现有 `FamilyEngine.kt`、`FamilyLinkService.kt`、`FamilyActivity.kt`、`FamilyMapActivity.kt`、`FamilyMapModel.kt`、`TriggerCoordinator.kt`、`FamilySystemReceiver.kt`、`OutboundNotifiers.kt`、`AndroidManifest.xml`、`app/build.gradle`、`.gitignore`、`README.md`。
- **输出**：上述 12 个文件修改落盘；`compileDebugKotlin --offline` 与 `testDebugUnitTest --offline` 通过。

### 精确文件清单（只允许修改以下 12 个文件，不得新建或改动其他文件）
1. `app/src/main/java/com/neubofy/veto/family/core/FamilyEngine.kt`
2. `app/src/main/java/com/neubofy/veto/family/service/FamilyLinkService.kt`
3. `app/src/main/java/com/neubofy/veto/family/ui/FamilyActivity.kt`
4. `app/src/main/java/com/neubofy/veto/family/ui/FamilyMapActivity.kt`
5. `app/src/main/java/com/neubofy/veto/family/core/FamilyMapModel.kt`
6. `app/src/main/java/com/neubofy/veto/family/triggers/TriggerCoordinator.kt`
7. `app/src/main/java/com/neubofy/veto/family/receiver/FamilySystemReceiver.kt`
8. `app/src/main/java/com/neubofy/veto/family/outbound/OutboundNotifiers.kt`
9. `app/src/main/AndroidManifest.xml`
10. `app/build.gradle`（**只允许改 `versionCode` 和 `versionName` 两行**）
11. `.gitignore`
12. `README.md`

### 分文件冻结改造要求

#### 1) `core/FamilyEngine.kt`

**(a) 新统一发送入口**
```kotlin
fun sendSignedEnvelopeTo(targetId: String, action: String, params: Map<String, String>, ttlSec: Long): Boolean
```
- 若 `targetId.isBlank()` 返回 `false`；若 `!store.isUserUnlockedNow()` 返回 `false`（CE 私钥不可用时不伪造/崩溃）。
- 对 `action == "lock"`：`effectiveTtl = minOf(ttlSec, 120L).coerceAtLeast(1L)`；其他 action 用 `ttlSec`（必要时 `coerceAtLeast(1L)`）。
- 用 `CommandEnvelope.createSigned(store.privateSeed(), store.familyId(), store.myMemberId(), targetId, action, params, ttlSec = effectiveTtl)` 生成签名信封 `env`（先 grep 核对 `createSigned` 参数顺序与默认参数，按现有签名传参）。
- **LAN 直连**：`val lanOk = runCatching { PeerBroadcaster.sendEnvelopeDirect(store, env) }.getOrDefault(false)`（若目标为自己或需要保留原直连 outbox 兜底，可在 `!lanOk` 时沿用 `addToOutbox(env)` 入原直连同步队列，但注意 `lock` 指令原直连 outbox 不能超 TTL 被执行——`executeEnvelopeAsync` 已加执行前 TTL 复查兜底）。
- **公网中继**：`val relayOk = runCatching { RelayManager.get(appContext).enqueueEnvelope(env, listOf(targetId)) }.getOrDefault(false)`（`enqueueEnvelope` 返回 Boolean 表示是否成功写入 DP Outbox 队列——**注意**：入中继队列即代表进入可用通道，返回值 `lanOk || relayOk`；如果 `lanOk` 为 false 但成功放入 DP Outbox 队列，`relayOk` 为 true 时函数返回 true 表示至少进入一个可用通道）。
- 返回 `lanOk || relayOk`。**不要在此自动做全员 fan-out**（fan-out 由调用方或恢复模块的 `transport` 逐 target 调用本函数完成）。

**(b) 新统一接收入口 `acceptAndDispatchEnvelope(env: CommandEnvelope): String?`**
- 返回 `null` 表示接受/已入执行；返回非 `null` 字符串为拒绝原因。
- 内部顺序：
  1. `nowMs = System.currentTimeMillis()`；`val vr = EnvelopeVerifier.verify(env, store.familyId(), store.myMemberId(), store.activePublicKeys(), nowMs = nowMs, allowSyncRelay = false, checkReplay = false)`；若 `vr !is EnvelopeVerifier.Result.Ok` 返回 `(vr as EnvelopeVerifier.Result.Reject).reason`。目标检查：`verify` 默认要求 `env.targetId == myMemberId`（已满足点对点与 `sendSignedEnvelopeTo` 逐目标投递）；若确有广播 `targetId == "family_broadcast"` 需要支持，按现有业务白名单规则谨慎处理，默认保持 `allowSyncRelay = false`。
  2. 重放持久认领：`retainUntil = maxOf(nowMs, env.ts + env.ttlSec * 1000) + 300_000L`；若 `!store.claimCmdOnce(env.senderId, env.cmdId, retainUntil)` 返回 `"replay_persisted"`。
  3. 分发（按 action）：
     - `"recovery_unlock_request"`、`"recovery_unlock_approval"`、`"recovery_unlock_reject"`、`"recovery_unlock_cancel"`：`val ok = RecoveryManager.get(appContext).handleRecoveryEnvelope(env)`；**免 `TaskRegistry`**；返回 `if (ok) null else "recovery_not_accepted"`（或返回 null 表示已消费避免上游报错重投——返回 `null` 更合理因为已 ACK，被忽略的申请属于业务结果，在 KDoc 说明返回 null 表示已接收消费）。
     - `"peer_heartbeat"`：免 `TaskRegistry`、免 `audit`，仅更新 `store.liveInfo[env.senderId]`：`lastSeenMs = nowMs`，`battery`（`params["battery"]?.toIntOrNull()` 若非空更新）、`locked`/`sirenOn`/`guardActive`（`params[...]?.toBoolean()` 非空更新），可选 `lat`/`lon`/`accuracy`（`toDoubleOrNull` 非空更新），并调用现有 `liveInfo` 节流持久化方法（grep 找 `FamilyStore` 写 `peer_live_json` 的方法名；若无公开方法则直接更新内存 `liveInfo` 并做 30s 节流调用现有持久化入口，**不准改 `FamilyStore.kt`**——`FamilyStore` 内现有 public 持久化方法请先查）。返回 `null`。
     - `"unlock"`（网络来源）：若 `env.senderId != store.myMemberId()` 且 `store.activeMembers()[env.senderId] != null`（白名单有效）：**免重复执行 `runAction("unlock")` 的直解分支**，改调 `RecoveryManager.get(appContext).onRemoteMemberUnlock(env)`（内部校验锁机中且非本人后 `LockController.unlock` + 审计），返回 `null`。若 `env.senderId == myMemberId` 的网络 unlock 一律拒绝返回 `"self_network_unlock_forbidden"`。
     - 其他 action：若现有流程对非恢复指令需要 `TaskRegistry.register(env.cmdId)`，保持注册后调用 `executeEnvelopeAsync(env)`（先核对现有 `handleCommandPost` 是否已 `TaskRegistry.register`，避免重复注册），返回 `null`。
- `/api/v1/command` 的 `handleCommandPost` 改为：解析 body 得到 `CommandEnvelope` 后**直接调用 `acceptAndDispatchEnvelope(env)`**（或先对 `unlock`/`lock` 等来源判断，再调它），`null` 返回 `200 {"ok":true,...}`，非 null 返回 `403`/`400` JSON 错误。**注意删除/绕开原来在 `handleCommandPost` 里重复的 `verifyEnvelope(..., consumeReplay=true)` 与 `claimCmdOnce` 调用，确保同一条信封不会验签两次或重放认领两次**（否则第一条指令必因第二次 `claimCmdOnce` 返回 false 被拒！）。`handleAlertBroadcast` 若复用 `claimCmdOnce` 也检查签名与兼容（它用 `allowSyncRelay=true` 保持原逻辑即可，其 2 参数 `claimCmdOnce` 有默认值可编译）。

**(c) `sendCommand` 与 `executeEnvelopeAsync` / `runAction` 的 TTL 与解锁约束**
- `sendCommand(targetId, action, params, ttlSec)`：
  - `action == "lock"` 时强制 `effectiveTtl = minOf(ttlSec, 120L)`（默认请求 ttlSec 为 120 时即 120；若调用方传默认 3600 也被压到 120）。为让 `lock` 走双通道，可在 `action == "lock"` 的远程分支调用 `sendSignedEnvelopeTo(targetId, "lock", params, 120L)` 构造信封（或保证 `sendCommand` 构造的 `env` `ttlSec=120` 同时投递 `PeerBroadcaster` 与 `RelayManager.enqueueEnvelope`），返回 `Pair(任一通道成功, cmdId)`，Toast 文案由 UI 卡负责诚实展示。
- `executeEnvelopeAsync(env)`：在 `scope.launch` 内、`runAction` 之前增加硬检查：`if (System.currentTimeMillis() > env.ts + env.ttlSec * 1000L)` 则**不执行 `runAction`**，记录过期结果/状态（如 `TaskRegistry.complete(env.cmdId, "expired")` 或直接 `return@launch` 并 `markCommandExecutedLocally` 视现有清理逻辑而定，确保过期 lock/unlock 绝不执行）。
- `runAction("lock")` 保持锁机；`runAction("unlock")` 作为直接执行分支只应被 `onRemoteMemberUnlock` 或白名单直连授权路径调用（`onRemoteMemberUnlock` 内部直接调 `LockController.unlock` 即可，`runAction("unlock")` 保留兼容但要确保本机 `FamilyActivity.sendLocalAction("unlock")` 永远不到达这里——见 UI 卡）。

**(d) 修高危 `/api/v1/join` 与 `activeInvites` 持久化**
- `activeInvites` 当前是内存 `ConcurrentHashMap<String, Long>`（token -> expMs），签发邀请处（约 L281 `activeInvites[inv.token] = inv.expMs`）除了写 map，还要把全量未过期 map 以 JSON 对象字符串持久化到引擎私有 SharedPreferences（如 `appContext.getSharedPreferences("family_engine_invites", Context.MODE_PRIVATE)` 的 `"active_invites_json"`，用 `.apply()` 或 `.commit()`）。`FamilyEngine` 初始化时（init 块）从该 prefs 读取 JSON 加载到 `activeInvites` 并清理 `expMs <= nowMs` 的过期项。
- `handleJoin` 在现有 `InvitePayload.verify` 与 `joinerPub` proof 校验基础上（建议把本机校验放在验签 joiner proof 附近、签发 `MemberRecord` 之前）额外硬性要求：
  - `inv.inviterId == store.myMemberId()`
  - `inv.inviterPubB64 == store.pubKey()`
  - `activeInvites[inv.token] == inv.expMs`（且 `inv.expMs > System.currentTimeMillis()`）
  任一不满足返回 `HttpReply.json(403, "{\"ok\":false,\"error\":\"invite_not_issued_by_this_device\"}")`。**非本机签发邀请一律 403**，本机绝不替别人的邀请签名背书。

**(e) `buildSyncData` `directForPeer` 过滤与 `runSyncRound` 并发**
- `buildSyncData` 增加参数（放在参数末尾给默认值，兼容现有调用）：如 `fun buildSyncData(peerKnownEvidenceIds: Set<String> = emptySet(), forPeerId: String? = null): JSONObject`（也可把 `forPeerId` 放第一个参数并同步改本文件内两处调用点——本文件内调用点 B2 全权负责改齐）。构造 `directForPeer` 时**只写入发给请求方 `forPeerId` 的信封**：例如 `directForPeer.put(forPeerId, 仅含 targetId == forPeerId 的 JSONArray)`，不得把所有 target 的 outbox 信封塞给任意对端（修复 params 明文泄露）。找到 `handleSync` 中调用 `buildSyncData` 与响应 `directEnvs` 的位置：若 `directEnvs` 是在 `handleSync` 里塞入响应或 `processVerifiedSyncData` 按自己 `memberId` 读取，确保给对端的响应里 `directEnvs` 只含对方 `peerId` 那一份（最简单：`handleSync` 已验签拿到对端 `env.senderId` 作为 `peerId`，`buildSyncData(forPeerId = peerId, ...)` 生成的 `directForPeer` 只含 key=`peerId` 的数组，接收端原 `optJSONArray(自己 mid)` 逻辑完全兼容）。
- `runSyncRound`：把串行 `for (u in urls.distinct().take(30))` 改为**小并发（最多 6 并发）+ 总体 `withTimeoutOrNull(25_000)`**：
  - 先用 `urls.distinct().filter { it !in ownUrls() }.take(30)` 列表；在 `withTimeoutOrNull(25_000) { coroutineScope { ... } }` 内用 `Semaphore(6)`（`kotlinx.coroutines.sync.Semaphore` / `withPermit`）或每次 chunk 6 个 `async(Dispatchers.IO)` 并发执行单 URL 探测/同步逻辑（把单 URL 逻辑抽成私有 `suspend fun syncOneUrl(u: String): Int` 供 `async` 调用，逻辑从原循环体平移，保留 `discoverPeerMemberId`、跳过自身 `peerMid`、签名 `sync` 信封、POST `/api/v1/sync`、验签响应等原有检查），用 `AtomicInteger` 累加成功数 `okCount` 返回。
  - 总体超 25s 未完成时 `withTimeoutOrNull` 取消挂起并返回已完成 `okCount`（非阻塞 Socket 在 IO 线程阻塞连接超时会随后自然结束，不影响调用线程 25s 上限返回）。

#### 2) `service/FamilyLinkService.kt`
- **中继与恢复传输接线**（放在服务初始化完成、用户已解锁后执行，如 `initializeFullComponents` 或 engine 可用处，避免 Direct Boot 未解锁时读取 CE 崩溃——用 `runCatching` 包裹）：
  - `RecoveryManager.get(app).transport = RecoveryTransport { target, action, params, ttl -> runCatching { FamilyEngine.get(app).sendSignedEnvelopeTo(target, action, params, ttl) }.getOrDefault(false) }`（若 `RecoveryTransport` 是 `fun interface`，Kotlin 用 `RecoveryTransport { ... }` 或 `RecoveryManager.RecoveryTransport { ... }` 按声明位置写）。
  - `LockController.onLockEngagedCallback` 可选设置（B1B 已在 `engageLock` 调 `RecoveryManager.onLockEngaged()`，若重复设置确保幂等即可，不必重复设置）。
  - 启动/确保启动 `RelayManager.get(app).start()`；注入 `RelayManager.get(app).incomingHandler = { env -> runCatching { FamilyEngine.get(app).acceptAndDispatchEnvelope(env) == null }.getOrDefault(false) }`。服务销毁时（或进程内保留单例由服务管理生命周期，在 `onDestroy` 若停 engine 则同步 `RelayManager.get(app).stop()`，避免重启后单例状态残留）。
- **锁机 3s 专用循环**：在服务内另起一个轻量循环（协程 `scope.launch` 或 Handler，服务销毁时取消）：当 `store.isLocked` 时每 `3_000ms` 调用 `LockController.enforceLockPolicies(app)`（未锁机时可挂起/delay 3s 空转检查标志位，勿在未锁机时调用 `enforceLockPolicies` 以外副作用）。同时周期调用 `RecoveryManager.get(app).restoreAndTick()`（例如每 3～5s 一次）驱动 30s 申请重播与超时收敛。
- **`peer_heartbeat` 发送侧**：在 `housekeeping`（现有 15s/30s 循环处）按**锁机或警戒态 15s、平时 30s** 节流（用 `lastHeartbeatBroadcastMs` 记录，周期判断间隔是否到达）：向所有其他白名单成员（`store.activeMembers().keys.filter { it != store.myMemberId() }`）fan-out 调用 `FamilyEngine.get(app).sendSignedEnvelopeTo(m, "peer_heartbeat", params, 60L)`，`params` 含 `battery`（读现有电量方法或 `BatteryManager`）、`locked = store.isLocked.toString()`、`sirenOn = store.sirenOn.toString()`、`guardActive = store.guardActive.toString()`，可选附带最近一次定位 `lat`/`lon`/`accuracy`（有缓存定位时加，无则不传，不强拉 GPS 耗电）。同时把本地 `liveInfo` 更新口径对齐。
- **锁机态通知 PendingIntent**：常驻前台通知 `baseNotification`（约 L131–147）与告警/本地通知 `postLocalAlert`（约 L385）中，若 `store.isLocked` 为 true，PendingIntent 目标改为 `LockMachineActivity`（Intent `Intent(app, LockMachineActivity::class.java)`，flags `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP`），非锁机态保持指向 `FamilyActivity` 不变（可在构建通知时读取 `FamilyStore.get(this).isLocked` 动态选择）。
- **`LockWatchdog.schedule`（本文件约 L392 的 `object LockWatchdog`）**：API 31+（`Build.VERSION.SDK_INT >= Build.VERSION_CODES.S`）先判断 `alarmManager.canScheduleExactAlarms()`：为 true 用原 `setExactAndAllowWhileIdle`（或原方法），为 false **降级 `setAndAllowWhileIdle`**；API < 31 保持原可用方法（非精确或 `setExactAndAllowWhileIdle` 均可按原实现），所有调用 `try/catch` 保底降级 `setAndAllowWhileIdle`。
- **锁机能力徽标文案**：若服务通知里展示能力或锁机状态文案，可按 `LockController.lockCapabilityLevel(app)` 区分（非强制，UI 徽标主要在 `FamilyActivity`）。

#### 3) `ui/FamilyActivity.kt`
- **锁机守卫与 `LockPolicyRules.shouldRedirectActivity`**：
  - 在 `onCreate`（**`buildRoot`/`setContentView` 之前尽早检查**，先 `super.onCreate` 后判断）检测 `if (LockPolicyRules.shouldRedirectActivity(store.isLocked, isLockActivity = false)) { LockController.launchLockScreen(this); finish(); return }`；
  - `onNewIntent` 与 `onResume` 中也做同样判断：若 `store.isLocked` -> `LockController.launchLockScreen(this)` + `finish()` + `return`。
- **`open_recovery_inbox` 处理**：非锁机态下（通过上述守卫后），检查 `intent.getBooleanExtra("open_recovery_inbox", false) || intent.getStringExtra("open_recovery_inbox") == "1"`（`onCreate` 与 `onNewIntent` 均处理；若 intent 为 null 安全跳过），为 true 时滚动/定位到审批卡区域或弹出/展开审批卡提示（至少保证主界面审批卡可见并把 extra 消费掉，避免重复弹窗：处理后把 intent extra remove 或置标志）。
- **`sendLocalAction("unlock")` 与本机解锁按钮硬拒绝**：
  - 成员卡对**本机（`isSelf`）**：解锁按钮改为引导提示（如 Toast「本机锁机后不能在此直解；请在锁机页提交恢复密码申请，或用另一台家人手机远程解锁」），点击绝不执行 `unlock`；原 `sendLocalAction("unlock")` 函数入口对 `action == "unlock"` 直接 `return`/Toast 拒绝（**硬编码拒绝本机直解**），双保险即使别处调 `sendLocalAction("unlock")` 也不生效。
- **远程其他成员解锁**：点击其他成员的「解锁」使用 `ttlSec = 120L` 调用 `sendSignedEnvelopeTo(peerId, "unlock", emptyMap(), 120L)`（或 `sendCommand` 对应双通道入口，优先新统一入口并诚实 Toast）：无论 `sendSignedEnvelopeTo` 返回 true/false，Toast 文案诚实——成功入队/直达时 Toast **「已发出签名解锁指令，目标在线收到后执行」**（可补充未直连时走中继/离线队列，但仍需对方在线收到未过期指令才执行）；返回 false 时 Toast 明确「未找到可用发送通道，指令未发出（目标离线且中继未配置/不可达）」。
- **锁机按钮与失败 Toast 诚实文案**：远程锁机调用使用 `ttlSec = 120`（`lock` 本身已被引擎压到 120s）；若发送返回失败/未能直连，Toast 改为诚实说明，例如「锁机指令未即时直达：已尝试局域网直连/公网中继通道，目标需在线可达（中继未配置或对方离线时无法保证送达），指令 120 秒内有效」，**删除任何“任何联网/碰到成员立即锁死”之类夸大承诺**。
- **设置区：本机专用恢复密码设置/修改入口**：在 `buildSettingsPanel()`（或设置区域合适位置，保持纯代码 View 风格简洁）新增一个卡片/按钮「本机专用恢复密码」：
  - 点击弹出输入对话框（可用纯代码 `LinearLayout` + 两个/三个 `EditText`，`inputType = TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_PASSWORD`）：首次设置输入新密码（8～64 位）两遍或一遍确认；已设置（`RecoveryManager.hasRecoveryPassword()`）则显示「原恢复密码」+「新恢复密码」输入项；
  - 点击确定后在工作线程（`Thread` 或协程 IO）调 `RecoveryManager.get(this).setRecoveryPassword(oldPlainOrNull, newPlain)`，主线程 `Handler` Toast 结果（返回 `""` 显示「恢复密码已保存（仅存本机，不会同步）」，非空直接 Toast 中文错误），输入框清空。
- **主界面审批卡（非锁机态显示）**：在主界面（`buildRoot` 或刷新成员/状态区域）增加一个审批卡容器，用定时刷新（复用现有 UI refresh Runnable，或每 3s 刷新 `inboxItems()`）展示 `RecoveryManager.get(this).inboxItems()`：
  - 空列表时隐藏容器（`visibility = View.GONE`）或显示无待审批申请（简洁起见空时 GONE）；
  - 非空时每项一张卡片：显示申请人 `requesterName`、剩余有效期秒数（`expiresAtMs - now`）、申请原因，以及「批准解锁」和「拒绝」两个按钮；点击在后台线程调 `RecoveryManager.get(this).approveInbox(item.requestId, true/false)`，回调后刷新审批卡与 Toast 返回信息。
- **设置「直连网络」卡新增「公网中继（跨网必备）」配置块**：
  - 控件：URL `EditText`（hint `https://你的域名或IP:端口` 或带前缀 `/fg`）、令牌 `EditText`（密文输入 `TYPE_TEXT_VARIATION_PASSWORD`，hint 显示「令牌（已存加密，留空保持不变）」或首次为空提示必填——与 `FamilyStore.setRelayConfig` 的“token 非空才覆盖”逻辑一致：已存有 token 时 UI 不回填明文 token 到输入框，只提示已保存）、可选证书 SHA-256 pin `EditText`（64 hex，可留空）、「允许联调 HTTP（仅限内网/localhost 或调试，开启降低安全性）」`CheckBox`（默认读 `allowInsecureRelayHttp()`，默认关；勾选开启时立即 Toast/弹窗显示警告文案「HTTP 明文连接可能被窃听或篡改，正式使用请用 HTTPS 与强令牌」）、「保存中继配置」按钮、「测试连接」按钮、状态文本 `TextView`（显示 `RelayManager.get(this).statusText()`）。
  - 保存按钮：先用 `RelayUrlRules.normalize(urlText, allowInsecureCheckBox.isChecked)` 校验 URL（为 null 则 Toast「URL 不合法或明文 HTTP 不被允许」且不保存）；合法则调 `store.setRelayConfig(normalizedUrl, tokenText, certPinText.trim(), allowInsecureCheckBox.isChecked)`，然后 `RelayManager.get(this).start()`（重新启动以清除 401 暂停并应用新 URL/token/pin）和 `RelayManager.get(this).kickPoll()`，刷新状态文本并 Toast「中继配置已保存」。若 pin 非空但不是 64 位十六进制，Toast 提示校验失败不保存（防止配错 pin 导致永久连不上）。
  - 测试连接按钮：先保存或直接用已保存配置（建议先执行上述保存校验再测，保证测的是框里的值，并在状态文本提示测试中），调 `RelayManager.get(this).testConnection { msg -> runOnUiThread { statusText.text = msg } }`（`testConnection` 若已切主线程则直接设置）。可每 3s 顺便刷新状态文本 `statusText()`。
- **在线状态与锁机能力徽标统一**：
  - 成员卡在线判断把 `now - live.lastSeenMs < 90_000L`（或其他硬编码秒数）统一替换为 `PresencePolicy.isOnline(System.currentTimeMillis(), live.lastSeenMs)`（60s）；
  - 增加或更新锁机能力徽标文案：调 `LockController.lockCapabilityLevel(this)` -> `LockPolicyRules.labelForLevel(level)`，明确展示当前为「Device Owner 强锁（可防退出）」/「设备管理员锁（仅系统锁屏兜底，不能禁止 Home/最近任务）」/「未激活设备管理员（防退出能力有限，需家人远程/手动配合）」之类真实能力文案（可用 `LockPolicyRules.labelForLevel` 返回值直接展示）。

#### 4) `ui/FamilyMapActivity.kt`
- 在 `onCreate`（尽早于 UI 构建前）、`onNewIntent`（若有）、`onResume` 检查 `store.isLocked`（或 `LockPolicyRules.shouldRedirectActivity(store.isLocked, false)`）：为 true 时立即 `LockController.launchLockScreen(this)` + `finish()` + `return`。

#### 5) `core/FamilyMapModel.kt`
- 把 L76 附近 `isOnline = nowMs - info.lastSeenMs < 90_000L`（及其他硬编码在线判断）改为 `isOnline = PresencePolicy.isOnline(nowMs, info.lastSeenMs)`；L50 附近自身节点 `isOnline = true` 保持合理（本机在线）；确保纯 JVM 可编译（`PresencePolicy` 同包 `core` 无需 import）。

#### 6) `triggers/TriggerCoordinator.kt`
- `NetworkCallback.onAvailable`：在现有逻辑基础上立即调用 `runCatching { RelayManager.get(appContext).onNetworkAvailable() }`（并保留/触发原有同步 kick，使网络恢复同时唤醒直连同步与中继客户端）。
- `ACTION_SCREEN_ON` 分支：若 `FamilyStore.get(appContext).isLocked` 为 true，立即调用 `LockController.enforceLockPolicies(appContext)`（在现有取证触发之外立即执行，不要放在延迟任务里）。

#### 7) `receiver/FamilySystemReceiver.kt`
- 静态 SIM 状态接收分支（L48–59，`state == "ABSENT" || state == "PERM_DISABLED"` 且 `sim_lock_auto` 允许处）：补上与 `TriggerCoordinator` 一致的防空卡误锁判断（参考 `TriggerCoordinator.kt` L183–195 的实现）：
  - `val everHadSim = store.getSetting("sim_ever_present", "0") == "1"`
  - `val stillHasAnySim = ...`（直接参考 `TriggerCoordinator` 用的 `SimInfoReader.snapshot(context)` 的 `rawSimCount > 0` 或 `stillHasAnySim` 判断方式，先读该段代码照搬条件）
  - **只有 `everHadSim || stillHasAnySim` 成立时才允许触发自动锁机与后续取证**；从未插过卡的空卡槽 `ABSENT` 直接忽略不锁。若当前状态为 `PERM_DISABLED` 也按同一条件守卫，逻辑与 `TriggerCoordinator` 对齐。

#### 8) `outbound/OutboundNotifiers.kt`
- `uploadEncryptedBundleToServer`（约 L122–147）：上传 JSON 外层原来的明文 `summary`（含精确坐标/SSID/公网 IP 的摘要字符串或 JSON 字符串）改为**固定占位字符串**（例如 `"encrypted_summary_in_encryptedSummary"` 或 `"[encrypted]"` 固定常量字符串——调用方固定不变），同时新增字段 `encryptedSummary`：用现有 `mediaKey` 通过 `CryptoBox.aesEncrypt(mediaKeyB64, originalSummaryJsonString.toByteArray(Charsets.UTF_8))` 加密原 summary 内容后放入该字段（`mediaKey` 获取方式参照该函数上方 zip 加密所用 `mediaKey` 变量，保证同源）。
- **签名/hash 字段算法不变**：先读该函数确认 `hash`/签名字段是对 zip 文件字节还是 bundle 摘要做的——只改外层 `summary` 为占位 + 新增 `encryptedSummary` 字段，保持原有文件 zip 密文、`sha256`/签名计算字段的字节输入与算法完全不变，确保既有 `server_receiver.py` 接收兼容（服务端只验签名/hash 存 zip 时不因多一个 `encryptedSummary` 字段而失败）。注释写明原 summary 已加密入 `encryptedSummary` 防止元数据明文泄露。

#### 9) `app/src/main/AndroidManifest.xml`
- 找到 `.family.ui.LockMachineActivity` 声明（约 L86–93）：把 `android:taskAffinity=""` 改为 `android:taskAffinity="com.neubofy.veto.locktask"`，其余属性（`launchMode="singleTask"`、`showWhenLocked="true"`、`turnScreenOn="true"` 等）保持不动。检查 `LockHomeAlias` 等其他节点不受影响，不新增/删除权限声明。

#### 10) `app/build.gradle`
- **仅**把 `versionCode 109` 改为 `versionCode 110`、`versionName "1.0.9"` 改为 `versionName "1.1.0"`。除此之外任何一行（依赖、SDK、签名、混淆、testOptions）都不许改动。

#### 11) `.gitignore`
- 追加（保留原有内容）：
  ```gitignore
  relay-server/data/
  relay-server/relay_config.json
  relay-server/__pycache__/
  *.pyc
  ```

#### 12) `README.md`
- **修正开头过时描述**：把 `## 主要功能` 下第一条 `- **第一步：无障碍自动开启全部权限**` 及其子项（自动代点允许/拨开关、`dispatchGesture` 代点等不实描述）改为符合 Phase 1 手动授权事实的描述，例如：
  - 「**第一步：九大类权限管理（全部用户手动授权）**」：说明主界面进入九大类权限中心，仅弹出系统原生授权框或跳转系统设置页由用户本人开启，App 只做实时检测、分版本分阶段引导与返回刷新，不代点授权按钮、不静默改无障碍/权限；第 8/9 类厂商自启动与后台弹出界面无公开查询 API，采用带确认时间的手动确认机制；保留 ZXing 原生扫一扫说明。
- 同时检查「防拆锁机」一节中「家庭口令解锁」等过时表述，顺手更新为「本机专用恢复密码申请 + 家人远程审批解锁（或白名单家人直接签名远程解锁）」，避免文档与新行为矛盾（保持精简，不大改无关段落）。
- **新增约 15 行左右说明块**（标题如「公网中继部署与恢复密码远程审批（Phase 3）」），内容覆盖：
  - 中继部署：服务端在 `relay-server/`，Python 3.10+ 零依赖，复制 `config.example.json` 为 `relay_config.json` 填强随机 token，公网 VPS 用 Nginx HTTPS 终结或直接证书运行（详见 `relay-server/启动说明.txt`），启动后手机在「直连网络 → 公网中继」填 URL/令牌/可选证书 SHA-256 pin；
  - 中继只盲转发 AES-256-GCM 密文（密钥由家庭 `mediaKey` 派生），不接触私钥、密码、明文 action 或证据文件；采用 at-least-once + ACK，客户端在收到指令或网络恢复时立即唤醒，退避 `2s→…→60s`；
  - 恢复密码流程：每台手机在设置里单独设置**本机专用恢复密码**（8～64 位，PBKDF2 120,000 次，仅存本机、绝不同步）；锁机页输入正确密码不会自解，只生成 10 分钟有效申请并广播其他家人；任一其他白名单成员在自己手机审批卡点批准（其手机 Ed25519 签名发送批准）后目标才解锁，拒绝不阻止他人批准，申请人可取消；本机 UI 无「一键自解锁」绕过；
  - 诚实边界：非 Device Owner（仅 DA）不能禁止 Home/最近任务，只能 `lockNow` 系统锁屏 + 锁机页/全屏通知兜底（ROM 时序有差异）；重启后未首次解锁（Direct Boot CE 锁定期）内网/公网指令均无法接收；拔掉 SIM 且无 Wi-Fi 时公网指令不可达需等联网补投未过期指令；锁机/解锁指令 120 秒 TTL 过期不执行；第 8/9 类权限无系统查询 API，手动确认不等于系统实时状态。

### 验收标准
1. `FamilyEngine.sendSignedEnvelopeTo` 与 `acceptAndDispatchEnvelope` 签名与语义符合冻结契约；`/api/v1/command` 与 `RelayManager.incomingHandler` 均汇入 `acceptAndDispatchEnvelope` 且无双重 `claimCmdOnce`（首条合法指令不因重放误判被拒）；`/v1/poll` 或 `/api/v1/command` 收到的重放 `cmdId` 在重启后也能被 `replay_book_v1` 拦截。
2. `lock` 指令 `ttlSec <= 120` 且 `executeEnvelopeAsync` 执行前复查 TTL 过期不执行；`unlock` 本机 UI 硬拒绝、网络来源仅非本人白名单成员可经 `onRemoteMemberUnlock` 解锁；四种 `recovery_*` 与 `peer_heartbeat` 免 `TaskRegistry`；`peer_heartbeat` 免审计且节流发送/更新。
3. `/api/v1/join` 非本机邀请（`inviterId`/`inviterPubB64` 非本机或 `activeInvites[token] != expMs`）一律 403；`activeInvites` 重启从私有 prefs 恢复并清过期。`directForPeer` 只含请求方 `peerId` 的信封；`runSyncRound` 最多 6 并发且总体 25s `withTimeoutOrNull`。
4. 锁机守卫覆盖 `FamilyActivity`（onCreate buildRoot 前、onNewIntent、onResume）、`FamilyMapActivity`（onCreate/onNewIntent/onResume）、`PermissionCenterActivity`（B1B 已做），以及 `FamilyLinkService` 3s `enforceLockPolicies`、`TriggerCoordinator` `SCREEN_ON` 立即 `enforceLockPolicies`、`LockWatchdog` 无精确闹钟权限降级、锁机通知 PendingIntent 指向 `LockMachineActivity`、Manifest `taskAffinity="com.neubofy.veto.locktask"`。
5. UI 包含：本机专用恢复密码设置/修改、主界面审批卡（批准/拒绝）与 `open_recovery_inbox` 处理、「公网中继（跨网必备）」完整配置与测试连接、真实能力徽标与诚实 Toast；在线判断全部走 `PresencePolicy.isOnline` 60s（含 `FamilyMapModel`）。SIM 静态 `ABSENT` 不再空卡槽误锁；证据 `summary` 外层占位 + `encryptedSummary` AES 密文且签名/hash 输入不变。
6. `app/build.gradle` 的 `git diff` 只有 `versionCode 110` 与 `versionName "1.1.0"` 两行变化；`.gitignore` 与 `README.md` 内容到位；只改了 12 个允许的文件；未执行 `git commit`/`git push`/切分支。

### 自测方法
1. 全量离线编译：
   `./gradlew.bat compileDebugKotlin --offline`
   必须 0 错误。若有编译错误必须在本卡文件内修（除非确认是 B0/B1 卡遗漏的契约方法，则联系主理人协调对应负责人修，B2 不越权改对方文件——但 B2 可在工作区自测临时验证后还原，最终以责任卡修完为准）。
2. 全量纯 JVM 单元测试回归（确认 B0 的 8 个新测试与旧 62 测试不被集成改动破坏）：
   `./gradlew.bat testDebugUnitTest --offline`
   再跑服务端测试确认仓库整体绿：
   `python -m unittest discover -s relay-server -v`
3. APK 打包验证（确认 Manifest 合并与资源无冲突）：
   `./gradlew.bat assembleDebug --offline`
   检查生成 APK 文件名带 `1.1.0`（`app/build/outputs/apk/debug/FamilyGuard-v1.1.0-debug.apk` 或 `build.gradle` 配置的输出目录）。
4. 静态/差异自审命令：
   - `git diff app/build.gradle` —— 仅 versionCode/versionName 两行；
   - `git status --short` —— 除 B0/B1A/B1B/B2 已分配文件外无额外改动文件（特别注意 `relay-server/` 下不要遗留测试数据库 `data/` 或 `relay_config.json` 被误跟踪，已 gitignore 即可，源码只 5 个文件）；
   - `grep -n "unlock" app/src/main/java/com/neubofy/veto/family/ui/FamilyActivity.kt | head -30` 人工复核本机解锁按钮不再直调 `runAction("unlock")`；
   - `grep -n "claimCmdOnce" app/src/main/java/com/neubofy/veto/family/core/FamilyEngine.kt` 检查 `/api/v1/command` 链路无重复认领。
5. 如环境有 Android 模拟器/真机：两台设备配同一 `relay-server`（局域网 `http://10.x.x.x` 开启 allowInsecure 或私网 HTTP）实测：A 跨网/断 Wi-Fi 直连失败时通过中继收到 B 的 `lock`（120s 内）；锁机页提交恢复密码 -> B 通知点击进入审批卡 -> B 批准 -> A 解锁；本机 A 点主界面自解锁无效。无设备则在交付说明中如实标注「已完成编译+单测+Python 测试验证，双机真机链路未实测」。
6. **不要执行 `git commit` / `git push`**，完成后向主理人提交完整自测结果与变更摘要，由主理人安排 Batch 3（code-reviewer、qa-verifier、release-integrator）。

---

## 5. 并行排期与交付建议（给主理人）

| 开发 | 负责单元 | 说明 |
|---|---|---|
| 开发 1（公共基础负责人） | **B0** | 先独立完成，跑通旧 62 + 新测试全绿后立即通知 B1A、B1B 开工；B0 文件后续冻结，B1/B2 有缺口一律报主理人协调，不私下改。 |
| 开发 2（服务端 + 网络客户端） | **B1A** | B0 完成后与 B1B 同时开工；Python 测试必须全绿，`RelayManager` 遇到 B1B 并行半成品编译报错只记录不修。 |
| 开发 3（Android 锁机/恢复/权限） | **B1B** | B0 完成后与 B1A 同时开工；严守 `FamilyA11yService` 单行分支范围与 6 文件清单，遇到 `RelayManager` 半成品编译报错只记录。 |
| 开发 4（集成开发，建议由最熟悉引擎/UI 者担任） | **B2** | 等 B1A 与 B1B 都交付后单人串行执行；全量 `compileDebugKotlin`、`testDebugUnitTest`、`assembleDebug` 通过后交主理人审查。 |
| 主理人统一调度 | **Batch 3** | 所有开发卡均不 `git commit`；主理人在工作区审查 diff、运行 QA/评审后统一提交并决定后续推送/合并，绝不让开发卡直接操作 `main`。 |
