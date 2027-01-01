# FamilyGuard 测试报告

- 生成时间：2027-01-01
- 分支：`integration/open-source-fusion`（本地 `44b1ab93cf48`）
- 构建环境：JDK 17 / Gradle 8.14.3 / compileSdk 36 / minSdk 24 / `--offline`

## 1. 单元测试（JVM，`gradle testDebugUnitTest`）

| 指标 | 数值 |
|---|---|
| 测试套件 | 23 |
| 用例总数 | 117 |
| 失败 | 0 |
| 错误 | 0 |
| 跳过 | 0 |
| 结果 | **BUILD SUCCESSFUL** |

### 按测试类明细

| 测试类 | 用例 | 失败 | 错误 |
|---|---|---|---|
| A11yRulesTest | 9 | 0 | 0 |
| CoordConvertTest | 5 | 0 | 0 |
| CryptoBoxBase64Test | 3 | 0 | 0 |
| FuncKernelTest | 7 | 0 | 0 |
| InviteVerifyTest | 6 | 0 | 0 |
| LockPolicyRulesTest | 3 | 0 | 0 |
| LockTaskPolicyTest | 6 | 0 | 0 |
| ManualPermissionRulesTest | 4 | 0 | 0 |
| NetworkIntegrationTest | 1 | 0 | 0 |
| OutboxQueueTest | 4 | 0 | 0 |
| PairAndWizardTest | 3 | 0 | 0 |
| PermissionPolicyEngineTest | 6 | 0 | 0 |
| PermissionWizardRulesTest | 9 | 0 | 0 |
| PolicyRulesTest | 2 | 0 | 0 |
| PresencePolicyTest | 2 | 0 | 0 |
| ProtocolCryptoTest | 8 | 0 | 0 |
| RecoveryPasswordGateTest | 7 | 0 | 0 |
| RecoveryReducerTest | 8 | 0 | 0 |
| RelayModelsTest | 3 | 0 | 0 |
| ReplayBookTest | 3 | 0 | 0 |
| RiskEngineTest | 7 | 0 | 0 |
| StealthTrackRulesTest | 6 | 0 | 0 |
| TinkCryptoTest | 5 | 0 | 0 |

## 2. 中继服务端测试（Python 标准库 unittest）

```
Ran 15 tests in 9.482s
OK
```

覆盖：healthz 无鉴权与三种 401；send-poll 重投与跨目标 ACK 隔离；幂等重复 msgId 保留首次 expiresAtMs；
字段与 ttlSec 边界；enc 超长；413 body 超限（含仅声明超大 Content-Length 不读流直接拒绝）；415 Content-Type；
bad_json；ack 与 presence 超量；waitSec 钳制；allowed_family_ids 403；长轮询 <2s 唤醒；同 (fid,mid) superseded；
SQLite 重启持久性；presence 不刷新查询者；限流（假时钟单测 + burst=3 集成 429）；队列上限 queue_full；
过期 TTL 不投递与清扫；排序 LIMIT 20；prefix 路由；配置自动生成随机令牌；cert 与 key 必须成对否则 ValueError。

## 3. 编译与打包

| 产物 | 大小(字节) | SHA-256 |
|---|---|---|
| `FamilyGuard-v1.2.0-debug.apk` | 34761333 | `70b2cc3568a50fdb2c039833080a12d5cfb724b046c1a8d861fc633e15d7f4c1` |
| `FamilyGuard-v1.2.0-release.apk` | 31690288 | `7fb28af62ac60479005b33770ce24757313f8a0fa3dc6c1043f652bcbde0d7f0` |

`assembleDebug` 与 `assembleRelease` 均 **BUILD SUCCESSFUL**；SQLCipher 原生库 `libsqlcipher.so`（arm64-v8a / armeabi-v7a / x86 / x86_64）已随包打入。

## 4. APK 签名校验（apksigner，build-tools 36.0.0）

| 项 | 值 |
|---|---|
| Release | `Verifies`，APK Signature Scheme v2 = true |
| Debug | `Verifies`，APK Signature Scheme v2 = true |
| 签名者 DN | `CN=Family Guard, OU=Family, O=Private, L=Local, ST=Local, C=CN` |
| 证书 SHA-256 | `2fcb1e2289c94cf7e440a3a85c251cb73a60aa6c617400d179260f013506971a` |

与真机已安装版本为同一证书，可直接覆盖升级，不丢家庭密钥与白名单（DO 绑定也不受影响）。

## 5. 功能级验证（纯 JVM / 服务端层面）

| 验证项 | 方式 | 结果 |
|---|---|---|
| 指令签名与防重放 | `ProtocolCryptoTest`（含 Python 向量交叉验证）+ `ReplayBookTest`（含 10000 条上限淘汰） | 通过 |
| 恢复密码状态机 | `RecoveryReducerTest`（状态转移全覆盖）+ `RecoveryPasswordGateTest` | 通过 |
| 恢复密码并发防爆破 | `RecoveryPasswordGateTest`：冻结前在途请求补计、冻结后新请求不拉长冻结、16 线程计数不丢 | 通过 |
| 中继客户端编解码 | `RelayModelsTest`（往返、IV 随机、错误密钥失败、URL 规则） | 通过 |
| 发送队列与退避 | `OutboxQueueTest`（FIFO、配额淘汰、退避 2s→4s→…→60s） | 通过 |
| 在线状态 | `PresencePolicyTest`（60s 边界） | 通过 |
| 锁机能力分级 | `LockPolicyRulesTest` + `LockTaskPolicyTest`（API 28 门槛、特性位、白名单、Keyguard 决策） | 通过 |
| 多信号风险评估 | `RiskEngineTest`（断网单独不自动锁机、空卡槽不误锁） | 通过 |
| Tink 加密 | `TinkCryptoTest`（HKDF 用途隔离、错误密钥/错误标签必须失败） | 通过 |
| Base64 与加密原语 | `CryptoBoxBase64Test`（0~200 字节全长度对照 java.util.Base64 oracle） | 通过 |
| 九大类权限汇总 | `PermissionPolicyEngineTest` + `ManualPermissionRulesTest`（7/9 → 9/9 汇总口径） | 通过 |

## 6. 未执行的真机测试及原因

| 项 | 原因 |
|---|---|
| DO 模式 Lock Task 防退出实测 | 当前仅连到 1 台真我 RMX2200（Android 10，非 DO）；红米存在多用户/手机分身导致 `dpm set-device-owner` 不可用，需另找无账号无多用户设备 |
| 非 DO 的 `lockNow` + Keyguard 时序 | 需真机逐 ROM 观察；代码采用「先拉起锁机页 → 600ms 后 `lockNow` → 执行前二次查 `isLocked`」的保守顺序，解锁会取消待执行的 `lockNow` |
| SQLCipher 真机首次建库 | 依赖 Android Keystore 生成主密钥，只能在真机运行；本轮已验证编译、原生库打包与纯 JVM 加密逻辑 |
| 中继公网链路 | 公益云电脑公网入站端口未确认；服务端本机 15 项集成测试通过，客户端长轮询与证书 pin 逻辑已就绪 |
| CameraX 后台无预览拍照 | 受 Android 后台限制与厂商省电策略影响，需逐机型验证，本轮未做破坏性后台实测 |

> 以上未测项一律未声称通过，均在上表如实标注。