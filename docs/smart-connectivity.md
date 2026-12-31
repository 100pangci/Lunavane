# 智能连接（v0.13.0）设计契约

本文定义 Lunavane 的移动数据自动连接、可信 Wi-Fi 暂停/恢复、统一的连接自动化策略及其后台生命周期。它只决定“VPN 会话是否存在”，不实现数据面：单 Core、统一 TUN、多网络成员、全局最长前缀匹配、源地址隔离、Planet/Moon/身份、应用过滤、高级路由/DNS/MTU、配置导入导出、会话代际门控与既有底网恢复全部沿用前序阶段。

## 1. 模块

| 文件 | 职责 |
| --- | --- |
| `automation/ConnectionAutomationModels.kt` | 纯 Kotlin 模型：物理网络快照、Wi-Fi 身份、可信规则、暂停/挂起/覆盖、阶段、决策、事件 |
| `automation/ConnectionAutomationPolicy.kt` | 纯状态机：事件 → 决策，时间由调用方提供，可在 JVM 上完全测试 |
| `automation/ConnectionAutomationController.kt` | 唯一串行入口：主线程队列、稳定性计时、执行决策、进程级单例 `ConnectionAutomationRuntime` |
| `automation/ConnectionAutomationStore.kt` | 设置与规则的持久化；运行时状态（暂停/挂起/覆盖）单独存储，从不进入导出 |
| `automation/PhysicalNetworkMonitor.kt` | 唯一的 `ConnectivityManager` 物理网络监听器，仅 `NET_CAPABILITY_NOT_VPN`；活动传输优先取 VPN 服务实际绑定的物理底网（`UnderlayBinding`），并观察默认网络变化刷新快照 |
| `automation/UnderlayBinding.kt` | 进程级注册表：VPN 服务绑定的物理 `Network` 与其传输类型；真实终止时清空，内部重启期间保留 |
| `automation/AutomationActionReceiver.kt` | VPN 通知“断开”动作的接收器（不导出），统一路由到 `manualDisconnect()` |
| `automation/WifiIdentityReader.kt` | 权限矩阵下的 SSID/BSSID 读取，未知/掩码一律视为未知 |
| `automation/ConnectionAutomationService.kt` | 前台服务，保持监听器所在进程存活，不持有 Core/TUN/UDP；可信 Wi-Fi 开启时在 `specialUse` 之外声明 `location` 类型 |
| `automation/AutomationForegroundServiceType.kt` | 纯 Kotlin：按版本、功能开关、位置权限与前台可见性决定 `startForeground()` 的类型位掩码 |
| `automation/AutomationAppVisibility.kt` | 进程级可见性标记，由 Activity 维护；Android 14 据此判断能否在后台创建 `location` 服务 |
| `automation/ConnectionAutomationTileService.kt` | 快捷设置磁贴，复用同一控制器 |
| `ui/TrustedWifiScreen.kt` | 可信 Wi-Fi 管理页面 |

## 2. 状态机

输入是 `AutomationEvent`，输出是 `AutomationDecision`。控制器把网络回调、VPN 运行时变化、权限变化、设置修改、手动命令、稳定性计时、开机意图和命令失败全部投递到主线程，再交给单一 `ConnectionAutomationPolicy`。

```
                    ┌──────────────── BootConnectRequested
                    ▼
  IDLE ◄──────► WAITING_FOR_NETWORK ◄──────► CONNECTING ──► CONNECTED
   ▲                    ▲                       ▲              │
   │                    │                       │              │ 可信规则匹配
   │            WAITING_FOR_PERMISSION          │              ▼
   │                                        暂停/断开   SUSPENDED_BY_TRUSTED_WIFI
   └──────────────── PAUSED_BY_USER ◄─────────┘              │
                                                              │ 离开可信网络
                                                              ▼
                                                         RECOVERY_INTENT → CONNECTING
```

优先级（从高到低）：

1. 显式停止：手动断开、可信 Wi-Fi 暂停。
2. 已发出的命令不会被重复发送（`VpnTransition.STARTING/STOPPING` 期间新的自动决策为 `NONE`）；但更新的手动停止/取消意图仍会立即发出 `DISCONNECT`。
3. 可信 Wi-Fi 挂起及其记录的恢复意图。
4. 可信网络上手动连接产生的临时覆盖（`ManualOverride`）。
5. 移动数据自动连接与开机自动连接意图。

所有启动都要经过两道时间闸门：每个新物理环境的稳定性窗口（连接 800 ms，暂停 1500 ms），以及两次自动化启动之间的冷却（4000 ms）。两者都存储为 `AutomationState` 中的状态（`pendingStability`、`confirmedKey`、`connectNotBeforeMillis`），控制器只负责调度最新的 `PendingStability` token；过期 token 被策略丢弃。

可信暂停窗口以匹配到的规则 id 为键（`rule:<id>`），因此同一 SSID 在多个 BSSID 之间漫游不会重启窗口或抖动。

## 3. 移动数据自动连接

- 默认关闭。仅当蜂窝网络是**活动的物理传输**时触发（`PhysicalNetworkSnapshot.active == CELLULAR`）；蜂窝存在但不承载流量、Wi-Fi 与蜂窝同时存在、VPN 逻辑网络都不得触发。
- 只负责启动会话。由移动数据启动后切换到普通 Wi-Fi 不会断开，沿用既有底网恢复路径。
- 手动断开把 `AutomationPause.UNTIL_NEXT_BOOT` 写入策略与运行时存储：本次开机内移动数据与开机自动连接都被抑制，网络变化不会立即重连；下次开机自动解除。
- 开启移动数据自动连接不需要任何位置或 Wi-Fi 权限。

## 4. 可信 Wi-Fi

规则字段：唯一 id、显示名、SSID、可选 BSSID 集合、匹配模式（仅 SSID / SSID+BSSID）、启用开关。匹配是自动化条件而非安全边界：SSID 可以被无关网络共用，BSSID 也不是密码学身份。

状态机（对应规格 A–F）：

- **A** 位于可信网络、VPN 运行：稳定性窗口结束后发出 `DISCONNECT`，记录 `recoveryIntent = true`，完整停止 Core/TUN/UDP 而保留服务配置。
- **B** 系统隐藏 Wi-Fi 身份时，保留原来的开机或恢复请求，进入 `WAITING_FOR_WIFI_IDENTITY`。清除待执行的启动计时，避免之前的计时器误启动 Core。已经运行的 VPN 保持连接，手动连接和手动断开仍然有效。
- **C** 离开可信网络：恢复意图驱动重连，但只有 VPN 服务确认会话已真正运行（`VpnRuntimeChanged(true)`）才消费该意图；启动失败、超时或被系统拒绝时保留意图，按有限退避重试，受冷却与稳定性窗口约束，不形成“连接后立即断开”的循环。
- **D** 可信网络 A → 可信网络 B：保持停止并保留恢复意图。
- **E** 同一 SSID 多 BSSID 漫游：窗口不重启，不抖动。
- **F** 在未连接时启用可信 Wi-Fi：不伪造恢复意图，不会凭空连接（除非已有开机/移动数据/显式意图）。

未知身份（无权限、位置关闭、`<unknown ssid>`、`00:00:00:00:00:00`/`02:00:00:00:00:00` 掩码 BSSID、未初始化）一律视为 `UNKNOWN`，永不匹配；未知/空白身份不会导致自动断开。

仅在活动网络为 Wi-Fi 且有可能匹配的启用规则时等待。读不到 SSID 时无法排除任何启用规则。已知 SSID 时，只有同名的精确匹配规则需要等待可用的 BSSID，已命中的仅 SSID 规则正常生效。不同名的网络、已禁用或已删除的规则，以及蜂窝传输不会被这个条件阻塞。没有开机或恢复请求时，不会因身份重新可读而凭空发起连接。

在可信网络上手动连接会产生绑定该规则的临时覆盖：会话保持，直到用户断开或物理网络变化；同一可信网络的 AP 漫游不结束覆盖。

### 权限矩阵

| 条件 | 结果 |
| --- | --- |
| 任意支持的版本（API 26+），无 `ACCESS_FINE_LOCATION` | `WifiIdentityRead.Blocked(FINE_LOCATION)`；身份视为未知，永不匹配 |
| 有 `ACCESS_FINE_LOCATION`，系统定位关闭 | `Blocked(FINE_LOCATION)`；UI 提示打开定位设置 |
| 有 `ACCESS_FINE_LOCATION`，定位开启 | 读取 `WifiInfo#getSSID/getBSSID`；掩码/`UNKNOWN_SSID` 归一化为未知 |
| 有前台定位但无 `ACCESS_BACKGROUND_LOCATION`，应用不可见且无可用 `location` 前台服务 | SSID 被脱敏，结果为未知；UI 提示“允许后台定位” |
| 已授予“始终允许” | 锁屏与后台读取照常；`WifiPermissionRequirement.BACKGROUND_LOCATION` 解除 |

SSID/BSSID 在**所有**支持的版本上都是位置敏感字段：平台文档说明它们需要与 `WifiManager.getScanResults()` 相同的权限，而 `getScanResults()` 在 Android 13+ 仍要求 `ACCESS_FINE_LOCATION`。`NEARBY_WIFI_DEVICES`（无论是否带 `neverForLocation`）只覆盖扫描/连接与 Aware/P2P，不能解锁已连接身份，因此应用既不声明也不请求它；Manifest 中 `ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION` 不设 `maxSdkVersion`，两者共用同一系统位置对话框一起请求。

身份读取按版本选择来源：API 26–28 使用进程级 `WifiManager.connectionInfo`（该版本没有网络级传输信息）；API 29–30 使用回调中 `NetworkCapabilities.transportInfo` 提供的 `WifiInfo`。**API 31+** 默认会脱敏回调中的位置敏感字段，即使应用已获定位权限，因此监听器在可信 Wi-Fi 开启且可读取身份（前台定位已授予、系统定位开启）时，以 `NetworkCallback.FLAG_INCLUDE_LOCATION_INFO` 构造回调；其余情况不请求位置信息。权限或系统定位状态改变、以及授予“始终允许”后，监听器会重新注册回调以取得新的 `NetworkCapabilities`，而不是反复读取可能已经脱敏的旧缓存。身份始终限定在当前活动物理 `Network` 的能力对象上，Ethernet 或次要 Wi-Fi 不会借用另一接口的 SSID。

后台读取需要额外两件事，缺一都可能让身份在锁屏后退化为未知：

1. **`ACCESS_BACKGROUND_LOCATION`（“始终允许”）**：前台定位是“仅使用时”授权，应用不可见后位置的 app-op 会按进程能力重新判定。Manifest 声明该权限，在可信 Wi-Fi 开启且前台定位已授予后单独请求（Android 11+ 不再弹对话框，而是跳转到系统位置设置页由用户选择）。用户拒绝不影响功能开启，只是后台匹配不可用。
2. **`location` 前台服务类型**：`WifiInfo` 的 app-op 校验在 Android 11+ 按 `PROCESS_CAPABILITY_FOREGROUND_LOCATION` 判定，该能力只由可见 Activity 或获准的 `location` 前台服务授予。自动化服务在可信 Wi-Fi 开启、前台定位已授予时，于 `specialUse` 之外声明 `location`（`AutomationForegroundServiceType`）；功能关闭或权限缺失时退回 `specialUse`。Android 14+ 在后台创建 `location` 服务要求“始终允许”，因此未获授权且应用不可见时只声明基础类型；`startForeground()` 被拒绝时同样回退基础类型，监听器不会因类型失败而停止。

类型变更（开启/关闭可信 Wi-Fi、权限变化、应用可见性变化）通过重新调用 `startForeground()` 生效。厂商 ROM 若在锁屏后仍隐藏身份，结果为未知、永不匹配，不会误断。

可信 Wi-Fi 监听期间，`PhysicalNetworkMonitor` 动态监听 `LocationManager.MODE_CHANGED_ACTION`。系统定位开关变化时重新订阅网络回调，应用留在后台也能重新核对规则。关闭可信 Wi-Fi 或停止监听时注销接收器。

### 物理底网来源

自动化判断“活动传输”时**不**使用 `ConnectivityManager.activeNetwork` 作为首选：当 Lunavane 位于 VPN 应用允许列表、自身就是默认网络时，默认网络是 VPN 接口，`NOT_VPN` 观测里没有匹配项，可信 Wi-Fi 将永远无法触发暂停。VPN 服务在每个 UDP socket 绑定/安装成功后通过 `ConnectionAutomationRuntime.notifyUnderlayBinding()` 写入实际绑定的物理 `Network` 与传输（`UnderlayBinding`）；监听器优先使用该绑定，绑定不存在时回退到默认网络观测。监听器另注册 `registerDefaultNetworkCallback`，在默认网络变化时刷新快照。绑定只在**真实终止**（含失败的重启）时清空；内部重启（底网切换、更换 Planet）保留原绑定，避免监听器报告瞬时断档而清除手动覆盖或让可信规则短暂失配。

## 5. 手动优先级

- 手动断开最高：立即停止会话、记录本次开机的手动断开、清除/暂停自动恢复意图，并持久化；后续网络变化不会立即重连。
- 所有手动断开入口语义一致：首页按钮、VPN 通知的“断开”动作、快捷磁贴都进入 `ConnectionAutomationController.manualDisconnect()`。通知动作经不导出的 `AutomationActionReceiver` 广播到达控制器，绝不直接向 VPN 服务发送停止 Intent——否则会话虽已停止，移动数据自动连接仍处于就绪状态，可能立刻把 VPN 重新拉起。
- 提供暂停自动化/恢复自动化控件（`AutomationPause.EXPLICIT`，跨重启有效，直到用户恢复；首页文案与手动断开产生的“暂停到下次开机”区分）。
- 可信网络上的手动连接是临时覆盖。会话已运行但报告连接失败时，手动连接是重试：控制器发出重启，而不是无效的同步。
- 首页、快捷磁贴与通知显示状态都来自服务发布的连接状态（`deriveConnectionStatus`/状态字符串），不以 `tunnelActive` 单独判定“已连接”；磁贴区分连接中、失败、等待网络、授权与自动化暂停。
- 连接请求在等待网络、权限或服务时，首页提供显式“取消连接”；取消不产生跨开机暂停，控制器撤回尚未满足的启动意图。
- 回跨重启契约：`UNTIL_NEXT_BOOT` 与 `EXPLICIT` 的暂停都持久化；前者在下次开机被策略与存储双重解除（存储记录暂停所属 boot id，即使开机接收器未运行也不会永久残留），后者直到用户恢复。

## 6. 并发与去抖

- 单一串行入口：Activity、快捷磁贴、通知、开机接收器与 VPN 服务的回调都不持有独立连接状态；自动化命令只通过控制器发送带请求 id 的服务 Intent。
- 网络回调按 `Network` 去重（能力 + LinkProperties），相同快照不重复派发。
- 过期回调由 token 门控：`StabilityElapsed` 只有在 token 匹配当前窗口时才生效；`TransitionTimedOut`/`CommandFailed` 只清理对应过渡。
- 启动/停止不并发：命令在途时新的自动决策为 `NONE`；25 s 过渡超时或服务提前报告 `VpnRuntimeChanged(false)` 时按启动失败退避（`failedStartKey` 按物理环境键控）。
- 有限退避：失败后按 5 s / 20 s / 60 s 三次重试；每次重试仍经过稳定性窗口。列表耗尽后同一环境保持 `START_BACKOFF`，直到物理环境改变或用户操作（手动连接、设置变更、恢复自动化）重新武装；不存在无限重试。
- 手动断开/取消优先于在途启动：`STARTING` 阶段收到手动断开或取消时，策略仍发出一条 `DISCONNECT`，服务停止代际门控保证已提交的启动随后创建的 Core/TUN 被销毁，不会在 UI 表示已取消后出现会话。
- 控制器为每个调用方请求 id 记录在途连接；请求在得到运行确认前被手动停止/取消时，通过 `TunnelState.stoppedConnectRequestId` 结束该请求的等待，真实停止仍由服务通知。
- 内部重启（底网切换、更换 Planet）期间的完整停止**不**向自动化报告 `VpnRuntimeChanged(false)`：旧 Core 停止后同一服务立即启动后继会话并保持前台。只有真实终止（用户/自动化停止、系统撤销、启动失败）才报告运行时停止；`completeStop` 同时校验停止代际，过期清理任务不会覆盖新会话的状态，也不会向控制器发出停止通知。运行态 `VpnRuntimeChanged(true)` 在 Core 创建、成员协调完成且未发生异常后才发出，因此不会提前消费恢复意图。
- 已运行但报告失败的会话收到手动连接时产生 `AutomationDecision.RESTART`：控制器向服务发送 `ACTION_RESTART_SESSION`，由服务重建 Core/TUN/UDP，而不是发送一次无效的同步。

## 7. 后台生命周期

- 监听器只在 `AutomationState.requiresMonitor` 为真时注册：任一自动化功能开启、存在开机/恢复/手动覆盖意图、或命令在途。全部关闭且 VPN 停止时监听器与前台服务都会释放。
- 后台保活使用一个前台服务（`ConnectionAutomationService`），只持有 `ConnectivityManager` 回调与主线程计时器，**不**持有 Core、TUN 或 UDP socket；有可见通知（暂停/恢复/停止入口）。基础类型为 `specialUse`，可信 Wi-Fi 开启时按条件追加 `location` 类型（见 §4 权限矩阵），功能关闭后再次调用 `startForeground()` 退回基础类型。
- 不使用静态 `CONNECTIVITY_ACTION`、无空 Core/TUN、无永久 WakeLock、无轮询或高频 `AlarmManager`、不把 `WorkManager` 当网络监听器、不伪造前台服务类型：`location` 只在可信 Wi-Fi 实际需要读取身份时声明，并使用与基础类型一致的 `FOREGROUND_SERVICE_LOCATION` 权限与 Manifest 类型声明。
- Android 12+ 后台启动前台服务受限：监听器需要在进程存活期间接收回调；`BOOT_COMPLETED` 属于系统豁免，开机路径可启动。若平台拒绝启动，控制器把原因写入 `ConnectionAutomationController.listenerBlocked`（与命令投递失败 `blocked` 分开）并记录诊断；首页合并显示“后台监听受限”并提供打开诊断的入口，不会绕过强制停止。
- 监听器前台服务的 `foregroundStarted` 只在 `startForeground()` 真正成功后置位；启动被拒绝不会让控制器误以为监听已运行。服务销毁只分离监听器，不重置策略、暂停、在途命令或恢复意图。
- 进程被杀、任务移除、系统停止、强制停止、电池优化：不绕过；下次打开应用或用户恢复时重新评估。应用被强制停止后，直到用户再次启动应用前不会有网络回调，这是平台契约。

## 8. 开机

- 统一使用既有 `BootStartupStore`/`BootStartupPolicy`/`BootCompletedReceiver`：没有第二套开机状态机。`SUPPORTS_ALWAYS_ON` 保持 `false`，不要求 Lockdown。
- 接收器在声明处理后把开机意图交给控制器。由控制器决定立即连接、在可信网络上保持停止并记录恢复意图、或在无网络时等待；接收器不再保留另一条直接 `ACTION_CONNECT` 路径，避免绕过手动暂停、可信挂起和有限退避。开机意图本身也会让监听器保持注册，因此自动化功能全关但开机自动连接开启时仍由同一策略完成启动。
- 同时开启开机自动连接和可信 Wi-Fi 时，先核对当前 Wi-Fi。匹配时保持停止，离开后自动连接。身份不足时通知明确提示 VPN 尚未连接，可打开应用重新识别。关闭可信 Wi-Fi 或删除最后一条适用规则后，未取消的开机请求继续生效。

## 9. 诊断

诊断页“自动化决策”卡片显示：阶段、最后决策、触发、原因、活动/可用物理传输、Wi-Fi 匹配结果（仅规则显示名）、暂停模式、手动覆盖、恢复意图、稳定性窗口、监听器状态、VPN 授权与后台启动被拒原因。默认不复制完整 SSID/BSSID，不记录密码、私钥或报文内容。
