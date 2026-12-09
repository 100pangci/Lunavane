# 发布前加固审查记录（v0.13.0）

本文记录 Phase 5 发布前加固中确认、修复的问题，新增的回归测试，尚存风险与下一阶段真机验收清单。

**结论边界**：本地已通过 JVM 单元测试、Android Lint 与 Debug 构建；`adb devices -l` 未列出设备，所有 Android TUN、VPN 授权、前台服务类型、锁屏定位、厂商 ROM 与物理网络行为**均未在真机上验证**。静态审查和 JVM 测试不能替代设备验收。

## 1. 修复的问题

严重程度按“用户可见错误或数据面错误”的后果划分：高=可能长期卡死、错误放行流量或状态不一致；中=特定交互或环境下的错误显示/误判。

| 编号 | 严重程度 | 位置 | 问题 | 修复 |
| --- | --- | --- | --- | --- |
| P1-1 | 高 | `MainActivity`、`TunnelState`、控制器 | 首页连接/断开/同步操作只有部分终态路径；等待网络时的连接可无限等待，电源按钮永久禁用；旧请求的迟到结果可能结束新请求 | 引入 `operationFailureRequestId/Kind/Message` 与 `stoppedConnectRequestId`；按请求 id 单调门控；服务/授权拒绝、Core 初始化失败、真实停止、取消与按操作类型区分的超时（等待网络 20 s、已建隧道 25 s、其他 10 s）都产生终态；新增首页“取消连接” |
| P1-2 | 高 | `ZeroTierVpnService`、`ConnectionAutomationPolicy` | 服务在尚未真正创建 Core/成员前就报告运行，可信 Wi-Fi 恢复意图被提前消费；启动失败后意图丢失，不再重连 | `notifyVpnRunning(true)` 移到 Core 创建、成员协调成功且未发生异常之后；失败/超时保留 `recoveryIntent`；5 s / 20 s / 60 s 三次有限退避，耗尽后按环境等待，换网或用户操作重新武装；手动断开/取消清除意图 |
| P1-3 | 高 | 策略、控制器、`ZeroTierVpnService` | 启动已提交后手动断开，UI 已显示断开而随后仍可能安装 Core/TUN | 策略在 `STARTING` 收到手动断开/取消仍发出 `DISCONNECT`；服务会话代际与停止标记门控已提交的启动；控制器用 `inFlightManualConnectId` 与 `stoppedConnectRequestId` 结束无会话的等待 |
| P2-1 | 高 | `ZeroTierVpnService`（`AppliedTun`/TUN 调度） | 路由超限或 Android 拒绝新 TUN 时保留旧接口，但包调度器仍按旧接口的无约束视图转发，新策略排除的流量被静默放行 | 旧接口保留时把新计划作为 `AppliedTun.filter`，并同步切换包视图（`appliedTun`）；源地址、目标路由、排除前缀不一致的包直接丢弃；应用集合变化无法在旧接口执行时关闭接口（fail closed）；发布 `Configuration error` + `lastError`，SYNC 以失败结束 |
| P2-2 | 中 | `ZeroTierVpnService`、`PhysicalNetworkMonitor` | 物理 LAN 排除前缀来自可能过期的同步查询，次要 Wi-Fi/Ethernet 出现/消失时旧前缀残留，或旧回调覆盖新状态 | LAN 前缀只由同一套 `NetworkCallback` 的 `NetworkCapabilities`/`LinkProperties` 观测生成；纳入 `TunInputs.physicalLanPrefixes` 与 `routingRevision` 快照校验；变化时只重算 TUN，不重建 Core |
| P2-3 | 中 | `WifiIdentityReader`、`PhysicalNetworkMonitor` | API 29+ 未使用 `NetworkCapabilities.transportInfo`，读取的 WifiInfo 可能与实际物理网络不对应；无能力信息时仍尝试读取 | API 29+ 必须由 `NetworkCapabilities.transportInfo` 提供 `WifiInfo`，缺失即视为未知；旧版本回退 `WifiManager.connectionInfo`；权限/位置关闭/掩码一律未知、不误断 |
| P2-4 | 中 | `ConnectionAutomationService`、`ConnectionAutomationController` | 监听器注册失败、前台服务启动被拒与命令投递失败共用一个“blocked”，且 `foregroundStarted` 可能被错误置位；重复启动服务 | 统一由控制器 `listenerBlocked` 暴露；`startForeground()` 成功后才置 `foregroundStarted`/类型；`ensureRunning` 幂等并只报告一次；服务销毁只分离监听器，不终止仍需要的 VPN 操作 |
| P2-5 | 高 | `BootCompletedReceiver`、控制器、磁贴、通知 | 自动化全关时开机接收器保留一条直接 `ACTION_CONNECT` 路径，可绕过手动暂停与可信挂起；磁贴按 `tunnelActive` 判断成功 | 删除直接路径，开机意图统一交给控制器；所有入口（首页、磁贴、通知、开机、服务回调）经同一控制器；已运行但失败的会话手动连接产生 `RESTART`，发送 `ACTION_RESTART_SESSION` |
| U1 | 中 | `HomeScreen` | 错误卡“重试”按钮无效 | 重试接入真实连接动作，并受操作在途状态约束 |
| U2 | 中 | `HomeScreen` | 无恢复意图时仍提示“离开可信网络后自动重连” | 按 `recoveryPending` 区分挂起文案 |
| U3 | 中 | `ConnectionAutomationTileService` | 磁贴仅按 `tunnelActive` 显示成功 | 区分连接中/失败/等待网络/已连接/暂停 |
| U4 | 中 | `HomeScreen` | 显式暂停与手动断开暂停使用同一文案 | 按 `AutomationPause.EXPLICIT` 区分“直到恢复”与“暂停到下次开机” |
| U5 | 中 | 各页面 | 状态语义不一致 | 统一使用 `deriveConnectionStatus` 与控制器状态 |
| U6 | 中 | `MainActivity`、流量路由设置 | 配置/策略保存成功与实际应用成功混淆 | 增加 `trafficRoutingApplying`/`applyFailed` 与类型化消息结果；活动会话显示“已保存，正在应用/已应用/已保存但未应用” |
| U7 | 中 | 高级路由、应用分流、可信 Wi-Fi 编辑页 | Activity 重建丢失编辑草稿 | 使用 `rememberSaveable` + 自定义 `Saver`（JSON / 字符串列表）保存草稿 |

## 1A. 二次复核补充修复（PR #9）

在 fbd73f2 的二次 Review 中又确认了 5 项遗留问题。这一轮只做定向修复，不改变既有架构与功能范围。

| 编号 | 严重程度 | 位置 | 问题 | 修复 |
| --- | --- | --- | --- | --- |
| R1 | 高 | `PhysicalNetworkMonitor`、`WifiIdentityReader` | Android 12+ 默认脱敏回调中的 `NetworkCapabilities.transportInfo`；仅靠已授予的定位权限无法让已缓存回调恢复真实 SSID/BSSID，可信 Wi-Fi 在 API 31+ 可能永远匹配不到 | API 31+ 在可信 Wi-Fi 需要身份且前台定位已授予、系统定位开启时，用 `NetworkCallback.FLAG_INCLUDE_LOCATION_INFO` 构造回调；API 29–30 使用 `transportInfo`，API 26–28 回退 `WifiManager.connectionInfo`。权限/系统定位状态变化后重新注册回调以取得新快照；可信 Wi-Fi 关闭时不读取也不请求位置信息；身份始终限定在活动物理 `Network` 的能力对象上 |
| R2 | 高 | `ConnectionAutomationPolicy`、`ConnectionAutomationController` | `STARTING` 期间取消/手动断开后，`evaluateStopped()` 返回 `DISCONNECT` 却不消费 `forceStop`、也不进入 `STOPPING`；VPN 未报告过 running 时后续 `VpnRuntimeChanged(false)` 无法清理，导致重复发送停止并长期不收敛 | 发出停止时原子消费 `forceStop` 并进入 `STOPPING`；`VpnRuntimeChanged(false)` 无论是否曾 running 都能完成 `STOPPING`；迟到启动成功不覆盖停止意图；停止失败/超时清除过渡并保留最后运行状态，可再次手动操作；取消清除恢复意图；控制器只在能确认过渡的运行状态上报时取消超时 |
| R3 | 中 | `ZeroTierVpnService` | 物理 LAN 前缀在获取 `lifecycleLock` 之前读取，可能与新的 `routingRevision` 组合成被误判有效的 `TunInputs`；`rebuildTun()` 还会反向写入前缀状态 | 新增 `PhysicalLanExclusionLedger` 作为前缀与 revision 的单一所有者；观察回调路径独占发布，`rebuildTun()` 在同一 `lifecycleLock` 内原子捕获前缀、revision、目标与成员，只消费不写回；每次新会话 `reset()`，旧会话/回调不能污染 |
| R4 | 中 | `ZeroTierVpnService` | 路由数量超限分支只检查旧接口存活，未检查应用分流策略是否变化；保留旧 TUN 会把新策略已移除的应用继续放行 | 与接口建立失败分支共用 `canReuseTunAfterPolicyFailure()`：仅当新旧 `applicationRouting` 完全一致时才保留旧接口并施加 `AppliedTun.filter`；否则关闭接口并报告策略应用失败 |
| R5 | 中 | `ZeroTierVpnService`、控制器、`MainActivity` | 延迟完成的路由规划用实时 `targets.syncRequestId` 报告失败；同时 `maxOf()` 只抬升 ID 却无条件覆盖 kind/message，错误消息可能与请求 ID 不匹配 | 失败使用 `TunInputs.desired.syncRequestId`；新增 `TunnelUiState.withOperationFailure()` 将 ID/kind/message 原子写入，旧请求结果整体忽略；UI 以请求 ID 与 kind 精确匹配；同步确认也使用捕获的目标快照 |

## 2. 新增回归测试

JVM 用例位于 `app/src/test/java/nova/lunavane/`：

- `automation/ConnectionAutomationPolicyTest.kt`
  - `manualDisconnectDuringStartingCancelsTheDeliveredStart`
  - `cancelConnectWithdrawsTheStartWithoutPausingAutomation`
  - `cancelConnectWhileWaitingForNetworkDoesNotStartLater`
  - `aStartThatNeverRunsIsRecordedAsAFailure`
  - `failedStartsKeepTheRecoveryIntentUntilTheSessionRuns`（覆盖 5 s / 20 s / 60 s 退避、耗尽、环境变化重新武装、仅真正运行才消费意图）
  - `manualConnectOnARunningSessionRequestsARestart`
  - `cancelledStartingSessionConvergesWithoutRepeatedStopCommands`（STARTING → CancelConnect → 单次 DISCONNECT → 重复网络事件 → `VpnRuntimeChanged(false)` → IDLE）
  - `lateStartSuccessDoesNotOverrideACancel`
  - `stopFailureAndTimeoutLeaveARecoverableState`（停止投递失败、重复手动停止去重、超时后再次手动停止）
  - `cancelClearsTheRecoveryIntent`
- `automation/TrustedWifiProfilesTest.kt`
  - `identitySourceMatchesEachSupportedAndroidRelease`
  - `locationInfoIsRequestedOnlyWhenTrustedWifiCanReadIt`
- `vpn/PhysicalLanExclusionTest.kt`
  - `normalizationKeepsOnlyPrivatePhysicalLinkAddresses`
  - `publishingBumpsThePlanRevisionOnlyWhenTheExclusionApplies`
  - `resetDropsEveryPrefixAndAdvancesTheRevision`
  - `concurrentPublishAndCaptureNeverTearTheSnapshot`（并发发布与捕获不得产生前缀/revision 错配）
  - `aFailedPlanMayReuseTheOldTunOnlyWithTheSameApplicationSelection`（含路由超限 + 应用列表变化）
- `OperationFailureTest.kt`
  - `idKindAndMessageAdvanceTogether`
  - `aLateFailureFromAnOlderRequestIsIgnoredEntirely`
  - `theSameRequestMayUpdateItsMessage`
  - `resultsWithoutACallerVisibleRequestAreNotRecorded`
  - `onlyTheExactRequestAndKindMatches`
  - `aNewerRequestIsNeverFinishedByAnOlderFailure`
- `ui/ConnectionStatusTest.kt`
  - `a failed configuration keeps the session an error even while a target is installed`
  - `a failed configuration on the legacy path is an error`

FAIL-CLOSED 的 TUN/包调度逻辑、真实 `NetworkCallback` 快照以及 API 31+ 位置信息标志的设备行为仍无法用当前 JVM 测试覆盖，已列入设备清单。

## 3. 本地验证结果

| 项目 | 结果 |
| --- | --- |
| `./gradlew --no-daemon :app:testDebugUnitTest` | 通过：29 个测试类、268 个用例，0 失败、0 错误、0 跳过 |
| `./gradlew --no-daemon :app:lintDebug` | 通过：0 错误，71 条警告（均为既有类别） |
| `./gradlew --no-daemon :app:assembleDebug` | 通过：`app/build/outputs/apk/debug/app-debug.apk` |
| 真机 / 模拟器 | 未执行（无连接设备） |
| 正式签名 APK/AAB | 未执行（不属本次范围） |

## 4. 尚存风险

1. **无真机验证**：`VpnService.Builder.excludeRoute`、API 26–32 CIDR 差集、应用允许/拒绝列表、TUN 包过滤的实际路径、前台服务 `location` 类型与锁屏定位、厂商 ROM 后台限制，均只有代码与 JVM 层依据。
2. **超时阈值**：等待网络 20 s、已建隧道 25 s 基于常见设备；极慢设备或 Core 初始化异常可能触发误判为失败，需真机记录后调整。
3. **fail-closed 的彻底性**：路由失败后旧接口上的约束由包转发层 filter 保证；若存在未覆盖的转发路径（如某些组播/本地回复），需抓包确认。策略失败期间用户会暂时断网，直到重试成功或恢复可安装计划。
4. **应用集合变化失败**：旧接口无法修改 Android 侧应用集合，因此直接关闭接口；这会造成会话中断，属有意的 fail-closed 取舍。
5. **恢复意图持久化范围**：策略与运行时状态可跨进程重建，但若服务/监听从未再次被拉起，恢复只能等待用户打开应用或系统重启；平台契约不变。
6. **RESTART 语义**：已运行失败会话的重启会重建 Core/TUN/UDP，自动化不会把它当作新的用户连接；仍需真机确认内部重启不触发暂停/覆盖清除。
7. **无 instrumented 测试**：`connectedDebugAndroidTest` 仍无测试源，服务生命周期与 NetworkCallback 行为无自动化覆盖。
8. **API 31+ 位置信息标志**：`FLAG_INCLUDE_LOCATION_INFO` 的实际脱敏行为、权限撤销/恢复及厂商 ROM 差异只能真机确认；JVM 测试只固定版本分支与请求条件。
9. **状态机收敛**：取消/停止的 JVM 用例覆盖完整事件序列，但停投递失败、服务进程被杀与授权撤销的组合仍需真机确认；策略在 20 s 自行清理 `STOPPING`，控制器超时为 25 s，二者都只产生一次停止命令。
10. **LAN 快照并发测试**：JVM 用例验证 ledger 的原子捕获契约；真实 `NetworkCallback` 的线程投递与 TUN 建立耗时仍需设备日志确认，尤其在快速切换多个物理接口时。

## 5. 下一阶段真机验收清单

执行顺序建议：先基础回归，再加固项。

1. `docs/smart-connectivity-device-testing.md`
   - 第 2–8 节全部基线（移动数据、可信 Wi-Fi、手动/暂停、开机、后台权限、配置与诊断、前序回归）。
   - 第 9 节 H1–H16：连接失败/取消/超时终态、STARTING 手动断开、迟到启动、恢复意图保留与有界退避、显式暂停跨重启、磁贴状态、挂起文案、活动会话策略应用状态、草稿保留、类型化配置消息、取消后停止收敛、迟到启动成功、停止失败/超时、取消清除恢复意图。
   - 第 3 节 T14–T16：Android 12+ 位置信息标志与权限/定位变化后的身份恢复；可信 Wi-Fi 关闭时不请求位置信息。
2. `docs/multi-network-device-testing.md`
   - 第 15–17 节：应用分流、逐网络接受、自定义路由、排除、DNS/MTU、配置导入。
   - 第 19 节：路由超限/Android 拒绝新 TUN 的 fail-closed、应用集合失败关闭、物理 LAN 前缀变化只重算 TUN、过期快照、失败后重试触发完整重启；第 7–9 项覆盖路由超限与应用列表同时变化、延迟规划失败归属旧请求、快速接口切换下的 LAN 快照一致性。
   - 第 14 节：双栈、休眠、资源释放与线程/文件描述符稳定性。
3. 在至少一台 Android 8–12 与一台 Android 13+ 设备上分别执行排除路由与前台服务类型相关用例；记录厂商 ROM 差异。
4. 记录所有失败项的诊断事件时间点与脱敏日志；未执行项标记“未执行”，不得写成通过。

设备验收全部通过前，不应发布 v0.13.0。