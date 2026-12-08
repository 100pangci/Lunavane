# 多网络架构与源码审计

## 单网络假设（v0.9.0）

| 位置 | 原有行为 | 多网络拆分 |
| --- | --- | --- |
| `MainActivity`、`NetworkProfileStore` | 持久化列表和一个选中 ID；切换先全局停止 | 选中项仅是展示偏好，目标连接集合独立持久化；全局按钮控制会话，卡片控制成员关系 |
| `ZeroTierVpnService.onStartCommand`、`startTunnel` | 一个 `networkId`，每次换网重新创建 Core | 一份期望集合；每个目标 ID 在同一个 Core 上独立 Join/Leave |
| `SessionCallbacks`、`applyNetworkConfig` | 丢弃非选中 ID 的配置；坏配置关闭整个 TUN | 按 ID 和配置世代关联上下文；统一规划配置，一个成员失败不关闭其他健康成员 |
| TUN 读、写和待发包 | 仅校验 Core 会话；TUN 替换可能仍在同一世代 | 每个安装视图拥有自己的生存期；包工作还绑定该视图和成员的配置世代 |
| ARP、NDP、组播、待发 | 由服务持有一份地址到 MAC 缓存和订阅表 | 按 ID 隔离，包队列同时计入全局与逐网络预算 |
| `TunnelState`、首页、网络页、诊断 | 单个授权状态、地址及受管路由 | 独立报告目标、授权、实际安装、错误，以及全局恢复和 Core Peer |
| 物理网络切换 | 候选选择、绑定和回退、有限退避、Core/TUN/UDP 重建 | 保持原流程；新会话在相同节点身份上重放当下目标集合和 Moon |

## Core API 核实

随仓库 vendored 的 `include/ZeroTierOne.h`、`node/Node.cpp` 和 `node/Network.cpp` 是接口依据。`ZT_Node_join` / `ZT_Node_leave` 按 `nwid` 操作同一 `ZT_Node`；Join 返回成功不是授权证明，配置回调可能在 Join 内同步出现，也可在之后到达。配置和虚拟帧回调带 `nwid`；出站虚拟帧及组播订阅也须传入明确 `nwid`。Core Peer 查询和 Orbit/Deorbit 都是 node 级别，不提供可验证的逐网 Peer 归属。

配置回调接受或拒绝的是本应用虚拟端口配置，不把 Android Binder 工作或其失败同步传给 Core。Android TUN 可能需要等待多个配置一起合并；端口、授权、TUN 实际生效三者分别报告。Core worker 上的回调不能回头等待 Kotlin core executor，否则会与正在等待 JNI 返回的操作死锁。

## Planet、Moon 与开机生命周期

- 身份目录始终是应用私有 `files/zerotier`。Planet 模式选择保存在现有私有偏好设置中；官方 Planet 使用 `planet`，自定义 Planet 使用 `custom.planet`。Native state callbacks 根据模式选择路径，其余 identity、network、peer 状态路径保持原样。切换或删除 Planet 时完整重建 Core、TUN 和 UDP socket，不创建新身份目录。
- 文件选择器返回的数据先在 Kotlin 校验字节数，再由 `World::deserialize()` 检查完整结构、World 类型与非零 ID；Moon/Planet 通过 `AtomicFile` 原子写入固定的私有路径。已有同 ID World 更新必须通过 vendored Core `World::shouldBeReplacedBy()` 的更新检查才可替换。首次本地 World 没有此前可信 World 的更新密钥，应用不会把结构校验表述为来源认证。
- Moon 文件保存在 `moons.d/<16位World ID>.moon`，Orbit seed 请求与导入文件分别持久化。Core 不自动扫描 Moon 目录，因此会话初始化时合并已导入 ID 与磁盘上结构有效的 Moon 文件，并对每个 ID 通过 Core `orbit(id, 0)` 请求加载，再恢复保存的非零 Seed 请求。Core 接受调用或写入状态文件不等同于 Moon 已加载的可验证确认；UI 始终保持定义状态待确认。
- 活动会话中的 Moon 导入和本地文件删除排入同一 Kotlin Core executor；任务在队列内检查当前会话与 Core handle，Core 启动期间不会并发改写其 Moon 状态文件，Core 已停止时才走离线文件存储路径。本地删除只移除该文件及本地导入标记，不发送 Deorbit、不删除 Orbit seeds。活动 Core 中的定义可继续保留至 Core 重建；保存的 Orbit seeds 也可能在之后重新获取该 Moon。Core Deorbit 则由 Core 移除内存定义和状态文件，应用仅在文件删除确认后清理本地 Orbit 记录。
- `BOOT_COMPLETED` 由只接收系统保护广播的导出 receiver 处理，默认设置关闭，组件不在启动时打开 Activity。`startOnBoot` 可发出状态通知；`autoConnectOnBoot` 还要求 VPN 授权和非空的完整启用网络集合，并复用现有 `ACTION_CONNECT` 与底层网络等待流程。Boot ID 去重同一次广播，手动断开记录当前 Boot ID 并阻止同次开机自动重连。Always-on 元数据显式设置为不支持，因为服务不具备系统无 Intent 自动恢复的入口。

这类状态在 Core 重建后从应用私有目录和偏好设置恢复；没有新增上行配置同步或独立常驻监听服务。

## 高级流量策略与配置文件

- `TrafficRoutingStore` 将版本化本地流量策略保存在现有 `nova` SharedPreferences 中；坏数据时应用过滤进入 ALLOWLIST fail-closed 回退。策略不修改控制器状态。
- Compose 设置页独立编辑应用分流、逐网络接受策略、默认出口、自定义路由、排除、DNS 和 MTU 上限。已安装应用目录由单线程执行器读取，不在主线程枚举包或加载图标。`QUERY_ALL_PACKAGES` 用于完整显示系统/无启动器应用及包名；查询结果不离开设备。
- `ZeroTierVpnService` 在 CONNECT 与 SYNC 使用同一份策略。在活动会话保存策略会复用 `ACTION_SYNC_NETWORKS`、配置修订和 TUN 重规划，不重建 Core。`sameAndroidTunSettings()` 必须包含所有影响应用过滤、安装/排除路由、DNS 传输和 MTU 的字段，避免错误复用旧接口视图。
- `MultiNetworkRouting` 先应用逐网络接受策略并验证自定义下一跳，再进行现有全局前缀冲突、LPM 与源地址归属计算。API 33+ 的系统排除路由与 API 26–32 CIDR 差集保持等效；超路由数上限时不得安装部分 VPN 路由。
- 路由规划失败分三层表达：新计划（期望配置）、Android 实际安装的旧 `TunLink`/路由，以及包转发层的有效策略。超限或 `VpnService.Builder` 拒绝新接口时保留旧接口，但把新计划作为 `AppliedTun.filter` 交给调度器：源地址、目标路由和排除前缀任一项与新计划不一致的包直接丢弃，绝不因旧路由仍在而静默放行新策略禁止的流量。包视图（`appliedTun`）必须同步切换到该受约束视图，而不只是更新 UI；应用分流集合变化无法在旧接口上执行时必须关闭旧接口（fail closed）。此时状态发布为 `Configuration error` 并设置 `lastError`，同时按 SYNC 失败结束调用方的等待。
- 物理 LAN 排除前缀只从同一套 `NetworkCallback` 的 `NetworkCapabilities` + `LinkProperties` 观测生成，并在 TUN 快照（`TunInputs.physicalLanPrefixes`）中与 `routingRevision` 一起校验；回调不再依赖可能过期的同步 `ConnectivityManager` 查询。次要 Wi‑Fi/Ethernet 接口出现或消失会单独触发 TUN 重算，不重建 Core。
- `ClientConfigurationCodec` 定义 UTF-8、2 MiB 上限和版本化 JSON。导入预览后，网络资料、流量策略、Moon 请求/导入元数据和外观用一个 SharedPreferences Editor 提交；节点身份、World 二进制和开机策略不进入文件。提交失败时回滚旧偏好并报告错误。配置导入后活动 VPN 通过异步 SYNC 更新。

### Lunavane 本地帧补丁

vendored `node/Switch.cpp` 原先把两类本地帧投递放到 detach 的 `std::thread`：IPv6 NDP 仿真回复，以及目标 MAC 为本机时的重注入。这些线程不受 `ZT_Node` 生命周期管理，可能在节点/桥接销毁后仍调用 `putFrame`，也会让 `onVirtualFrame` 离开 Core worker。

Lunavane 的 `CMakeLists.txt` 以 `LUNAVANE_SYNC_LOCAL_FRAME` 宏 opt-in，仅在本项目构建中把这两处改为同步 `putFrame`；未定义该宏时保留上游 detach 行为，vendored 许可证与其他分支不变。同步路径的安全前提是：Kotlin `onVirtualFrame` 只更新对应网络的端口状态并进行有界入队，绝不在回调内同步调用 `NativeCore`/Core JNI。违反该前提会在 Core 持锁期间重入，可能死锁。

`NativeBridge` 的配置 JSON 现在对网络名和 `dnsDomain` 做完整 JSON 字符串转义（引号、反斜杠、所有控制字符），避免名称中的换行/引号破坏单网络配置解析。

## 生存期

1. 保存的配置不等于目标连接集合；目标集合不等于 Core 成员集合，也不等于已安装到 Android 的地址/路由。
2. Kotlin core executor 串行化成员变更和 Core 操作。配置回调先验收成员与当前 Core，再合并短时间内的变更并在独立执行器应用 Android TUN。Android 安装视图和实际接口描述符分开比较：只改变调度、状态或下一跳时不必重建接口。
3. TUN 成功替换后切换包视图；失败不报告新配置已安装。网络移除首先停止该网络数据路径，Core Leave 后只清理该上下文；最后一个目标离开时停止会话。
4. Wi‑Fi/蜂窝/双卡切换仍通过原有恢复逻辑完整重建 Core、TUN、UDP。目标集合不随运行态清空，旧回调不能进入新会话。身份目录和 Core 的 World 签名更新机制保持不变；启动仅在用户启用开机选项后按上述策略执行。
