# Lunavane

<a name="project-top"></a>

<p align="center"><img src=".github/readme-banner.svg" width="100%" alt="Android / ZeroTier — Your networks, wherever you go"></p>

<p align="center"><a href="#guide-3">构建和安装</a> &nbsp; · &nbsp; <a href="#guide-2">运行要求</a> &nbsp; · &nbsp; <a href="#guide-6">故障排查</a></p>

Lunavane 是一个面向 Android 的 ZeroTier 客户端，使用官方 ZeroTier One Core 1.16.2、Android `VpnService`、Kotlin、Jetpack Compose 和 JNI/C++。它可以保存多个网络，在同一个 ZeroTier Core 和一个统一系统 TUN 中同时加入多个已启用网络，并把统一计算后的地址、路由、DNS profile 和 MTU 应用到该 TUN。

项目仍在开发中。维护者已在一台 Android 真机上验证加入 ZeroTier 网络，并通过受管 LAN 路由访问局域网 NAS。设备、Android 版本、ZeroTier 网络配置和底层 UDP 连通性会影响实际结果；这项验证不代表所有环境均受支持。

> Lunavane 是独立项目，与 ZeroTier, Inc. 无隶属、赞助或官方支持关系。ZeroTier 名称及相关商标归其各自所有者所有。

## 功能

- 使用官方 ZeroTier Core 加入网络并接收控制器下发的网络配置；可保存多个网络，并分别启用或禁用。同一会话内，多个已启用网络共享一个 Core 和一个统一 TUN，每个网络独立 Join/Leave。
- 通过 Android `VpnService` 建立一个统一 TUN，将已启用且已授权网络的虚拟地址、受管路由、DNS 和 MTU 纳入统一计划；单个网络失败或离开不会关闭其他健康网络。
- 在 TUN 与 ZeroTier Core 之间转发 IPv4/IPv6 包；应用侧按网络隔离 ARP、IPv6 NDP、组播订阅和邻居解析期间的待发包，并按网络配置世代校验数据路径。
- 对合并后的地址和路由执行全局最长前缀匹配（LPM）。相同前缀必须由用户选择网络或禁用；未解决或禁用的路由不安装，且不以更宽的 VPN 路由替代。路由获胜网络必须拥有数据包的精确源地址，不自动改写源地址、不做 NAT、不跨网络转发；不同长度的前缀重叠只作为提示，重复地址只应用被选择/获胜网络的一项。
- 在 **设置 → 流量与路由** 配置客户端侧 ALL、ALLOWLIST、DENYLIST 应用分流，以及逐网络接受地址、受管路由、默认路由和 DNS 的策略。空白或全部失效的白名单、应用目录查询失败时仅允许 Lunavane 通过 VPN，避免无意扩大接管范围。应用目录异步加载，支持搜索、系统/用户筛选、批量选择、图标、包名和已卸载条目。
- 支持按 IPv4/IPv6 分别选择默认出口、添加带可选下一跳的自定义 CIDR 路由、排除指定前缀或当前物理 Wi-Fi/以太网 LAN、选择自动/指定网络/禁用/自定义 DNS，并设置只会降低合并 MTU 的用户上限。Android 13 及以上使用系统路由排除；较早版本通过 CIDR 差集安装精确路由，超出系统路由数量限制时不会安装部分结果。
- 在 **设置 → 配置备份** 通过系统文件选择器导入/导出版本化 JSON。导入前可预览并选择合并或覆盖、处理网络与路由冲突，以及是否导入流量和外观设置；本地偏好写入失败时尝试恢复旧值。配置文件不含 ZeroTier 节点身份、Planet/Moon World 二进制或开机自动连接设置。
- 统一 TUN 只使用一个 DNS profile；DNS 服务器必须由同一网络实际安装的受管路由覆盖，不能依赖默认路由。多个可用 DNS profile 时选择一个或禁用。TUN MTU 取已加入且已授权网络的最小值；若计划包含 IPv6 而最小 MTU 低于 1280，应用不会静默提升 MTU，而是抑制 IPv6 地址、路由和 DNS。该限制记录在 [多网络路由契约](docs/multi-network-routing.md) 和设备验收清单中。
- 通过 Android `ConnectivityManager` 观察所有非 VPN 的 Wi-Fi、蜂窝和以太网候选，先比较 validated 和 Internet 状态，再按链路类型选择；跨类型的同等候选保留当前网络，同类型的同等候选优先较新出现的网络，以支持双卡运营商切换。检测到所选底层网络变化或当前承载网络丢失时，会重建 ZeroTier Core 与 VPN TUN 会话，并按当前启用集合恢复 Join 和 Moon；UDP socket 绑定失败时依次尝试其他候选，并按 1/2/4/8/16/30 秒有限退避恢复。
- 每个隧道会话使用 session generation 和 Core handle 校验回调与异步任务；旧会话的数据包、配置和回调不会写入新会话。
- 对每个网络以及全局的发往 Core、写往 TUN 的数据包执行数量与字节数上限，过载时丢弃新数据包而不是无限排队。
- 支持多个 Moon Orbit 请求与 Moon World 文件管理：可通过系统文件选择器导入/导出 Moon，查看 World ID、Root、稳定端点和来源；本地删除 Moon 文件不会发送 Deorbit，也不会删除保存的 Orbit 请求。Moon 定义是否已加载始终显示为待确认，不根据 Peer 可见性推测。
- 在设置中管理官方或自定义 Planet，并导入、导出、切换、删除自定义文件。切换 Planet 会在会话运行时完整重建 Core、TUN 和 UDP socket；节点身份目录保持不变。导入会检查文件结构、类型和大小，并在已有同 ID World 时要求 Core 的签名更新校验通过；首次导入没有既有签名密钥可供本应用认证。
- 开机启动和开机自动连接默认关闭。启用自动连接后，系统广播只复用现有 VPN 服务入口、完整恢复已启用网络；需要 VPN 授权时会通过通知引导打开应用，不会从后台自动打开 Activity。手动断开后，本次开机期间不再自动重连。Android Always-on VPN 未宣告为受支持。
- **设置 → 自动连接** 提供移动数据自动连接和可信 Wi-Fi 两项默认关闭的规则，以及暂停/恢复和快捷设置磁贴。两项规则只决定 VPN 会话是否存在，单 Core、统一 TUN、多网络路由、应用过滤和底网完整恢复全部沿用既有实现。移动数据仅在蜂窝是当前活动的物理传输时启动会话，切回普通 Wi-Fi 不会断开。
- 可信 Wi-Fi 支持多条规则（唯一 ID、显示名、SSID、可选 BSSID 集合、仅 SSID 或 SSID+BSSID 匹配、逐条启用）。位于匹配的可信网络时，稳定性窗口后完整停止 Core/TUN/UDP 并保留恢复意图，离开后自动重连；同一 SSID 多 BSSID 漫游不会抖动；未知、空白或被系统掩码的 SSID/BSSID 永不视为可信。可信网络上的手动连接是临时覆盖，直到用户断开或网络变化。手动断开优先级最高，并抑制本次开机的自动连接。
- 定时通过 Native worker 只读查询 Core Peer 列表，显示 Peer 地址、角色、版本、延迟和路径；查询在 Native worker 上串行执行，并释放 Core 返回的查询结果。Peer 信息是节点级的，不证明某个 Peer 属于某一网络。
- 提供 Material 3 / Material You 风格的四页界面：**首页**、**网络**、**基础设施**和**诊断**。首页以大号电源按钮控制整个多网络会话，并显示目标网络、已连接网络、虚拟地址、Peer 数量、底层网络和恢复阶段等摘要；网络页集中管理已保存网络，通过浮动按钮添加网络，按需展开网络详情、会话和 Peer；基础设施页统一管理 Moon Orbit/Deorbit 与 Planet/Moon World 文件；诊断页显示完整状态、路由冲突和事件日志。设置入口位于首页右上角；首页还会显示可信 Wi-Fi 暂停、自动化暂停、等待网络、等待 VPN 授权和后台监听受限等真实自动化状态，可信暂停使用与普通断开不同的卡片样式。
- 连接状态由节点、各虚拟网络、恢复阶段和错误状态共同推导，区分未连接、连接中、等待授权、已连接、切换网络、恢复中、恢复失败和连接错误；仅在至少一个网络已授权、实际安装且恢复阶段就绪时把该网络计为已连接，不会只凭 VPN 隧道存在就宣称连接成功。
- 支持跟随系统、浅色和深色外观，以及 Android 12 及以上的动态取色；可关闭动态取色回退到内置品牌配色。界面提供英文和简体中文，界面文案均由 Android 字符串资源提供（LEAF/MOON/PLANET 等协议角色名和原始诊断数据除外）。
- 诊断页保留进程内事件日志，支持文本选择与复制、滚动查看和清空；缓冲区最多保留 100 条。设置页按外观、自动连接、高级设置和关于分组，流量与路由页面包括路由冲突规则；关于页面集中展示版本、项目说明、GitHub 仓库和第三方开源许可。流量诊断显示实际应用分流、安装路由、排除前缀、DNS 模式/传输和策略错误。
- 提供自适应 Android 启动器图标。

<a name="guide-2"></a>

## 运行要求

- Android 8.0（API 26）或更新版本。
- 有效的 16 位十六进制 ZeroTier 网络 ID，以及加入该网络的授权。
- 若要访问远端 LAN，网络还需要配置相应的受管路由和网关转发。

应用显示名称为 **Lunavane**。安装包名：Debug 为 `nova.lunavane.debug`，Release 为 `nova.lunavane`，源码命名空间与安装包名一致，为 `nova.lunavane`。`versionName` 取最近的 `vX.Y.Z` 格式 Git 标签（去掉前缀 `v`，例如 `v1.2.3` → `1.2.3`）；没有可用标签时为 `0.0.0`。`versionCode` 取当前 Git 提交数：第一条提交为 `1`，之后每提交一次递增 `1`。发布版本请先打 `vX.Y.Z` 标签再构建。

> 从旧包 `dev.nova.zerotier` 更换到新包名时，Android 会将新包视为独立应用，旧包的节点身份、网络 ID、Moon 记录和外观偏好不会自动迁移。新包首次启动会生成新的节点身份，需要在 ZeroTier 控制台重新授权；同包名且签名证书一致的 `nova.lunavane.debug` 可覆盖升级并保留数据；此前使用临时 CI 或不同本机 Debug 签名的安装包不兼容新的固定 CI 签名。Debug 包 `nova.lunavane.debug` 与 Release 包 `nova.lunavane` 也各自拥有独立的节点身份，请授权当前运行的那个节点。

<a name="guide-3"></a>

## 构建和安装

### 工具链

- JDK 17。
- Android SDK Platform 36、Build Tools `36.0.0`；最低支持 Android 8.0 / API 26，目标 SDK 为 API 35。
- Android Gradle Plugin `8.13.2` 和 Kotlin 插件 `2.2.20`。
- Android NDK `28.0.13004108`。
- CMake `3.22.1`。
- 仓库附带 Gradle Wrapper `8.13`。

首次构建需要联网下载 Gradle，以及 Google Maven、Maven Central 和 Gradle Plugin Portal 上的插件与依赖，并在 Android SDK 中接受所需许可。请在 Android Studio 中安装上述 SDK/NDK/CMake 组件，或通过本机 SDK Manager 安装。`local.properties` 是本机配置文件，不应提交到仓库。

### 获取源码

```sh
git clone https://github.com/100pangci/Lunavane.git
cd Lunavane
```

### 构建 Debug APK

在仓库根目录运行：

```sh
./gradlew --no-daemon :app:assembleDebug
```

生成文件：

```text
app/build/outputs/apk/debug/app-debug.apk
```

安装到已连接并开启 USB 调试的设备：

```sh
./gradlew --no-daemon :app:installDebug
```

Debug APK 包含 `arm64-v8a`、`armeabi-v7a` 和 `x86_64` ABI。面向 `main` 的 Pull Request 和 `main` 的推送会触发 [Android CI](.github/workflows/android-ci.yml)，运行 JVM 单元测试、Android Lint 和 Debug 构建。配置独立 CI Debug 私钥后，可信分支会在构建完成后签名并验证证书，运行页面的 Artifacts 中提供固定签名的 `Lunavane-debug`；未配置私钥或外部 Fork PR 仍执行测试与构建，但不上传临时签名 APK。一次性配置见 [CI Debug 签名手册](docs/android-debug-signing.md)，不使用正式签名密钥。

### 获取正式版

正式版发布到 [GitHub Releases](https://github.com/100pangci/Lunavane/releases)。在手机上直接安装请下载 `Lunavane-vX.Y.Z.apk`；同名 AAB 是供应用商店提交的包，不可直接安装。在下载目录用 `sha256sum Lunavane-vX.Y.Z.apk` 计算校验值，与 `SHA256SUMS` 中对应的一行比较。维护者的首次签名配置、发版步骤和证书验证方法见 [Android 发布手册](docs/android-release.md)。

### 运行与连接

1. 安装并打开 Lunavane。首次使用时，首页会显示添加网络入口。
2. 在 **网络** 页输入 16 位十六进制 Network ID，可填写自定义名称，然后点 **添加网络** 保存。保存不会自动建立 VPN；Network ID 会统一转为小写，重复 ID 会被拒绝。可以继续添加多个网络。
3. 网络卡片会分别标出“选中”“已启用”“已加入/已授权”和实际活动连接。选中项只是首页展示和快捷操作偏好；启用集合决定会话要加入哪些网络。升级时旧版选中的网络会一次性迁入启用集合，之后禁用不会在重启时被自动重新启用。可从卡片菜单编辑名称、调整顺序或删除。
4. 对需要参与会话的网络启用后，点击首页电源按钮连接整个会话。首次连接时，Android 13 及以上会请求通知权限，随后显示 Android 系统 VPN 授权界面。拒绝通知权限不会阻止连接；拒绝 VPN 授权时首页会提示重试。
5. 若需要控制器审批，请在 ZeroTier 网络控制器中授权节点。未收到配置的网络显示“等待授权”；其他已授权网络仍可继续工作。收到有效配置后，首页显示目标/已连接网络摘要，**网络** 页分别显示每个网络的 IPv4/IPv6、实际安装路由、DNS、错误和 Peer 列表。
6. 相同前缀被多个网络提供时需要路由规则：选择其中一个网络，或显式禁用。未解决或禁用的路由不会安装，也不会用更宽的 VPN 路由替代。规则按网络 ID 保存；删除网络会清除该网络的启用项和关联路由选择。
7. 禁用某个网络只会让该网络 Leave，其他网络继续运行；重新启用只 Join 该网络。删除已加入网络时，应用会先等待该网络的 Core/TUN 上下文清理，再删除本地记录；删除最后一个目标网络时才会停止整个会话。
8. 点击首页电源按钮可断开整个会话；网络卡片用于逐网络启用/禁用和离开。
9. 物理 Wi-Fi/蜂窝网络变化会完整重建 Core、统一 TUN 和 UDP socket，并按当前启用集合恢复 Join 和 Moon，期间所有网络会短暂中断。

应用可以同时维护多个已启用网络，但只有一个 ZeroTier Core 和一个统一 TUN。ZeroTier 节点身份保存在 Core 状态目录中，多网络和物理网络重建不会更换 Node ID。默认情况下，应用重新打开或设备重启后不会自动启动 VPN 或自动 Join 网络；用户可在设置中分别启用开机处理和开机自动连接。自动连接会复用当前全部已启用网络，需要已获 VPN 授权，并等待现有服务的底层网络恢复流程。手动断开会抑制本次开机剩余时间内的开机自动连接。升级时，旧版偏好设置中的单个 Network ID 会以幂等方式迁移为已保存配置，并一次性加入启用集合；旧偏好设置项和 Identity、Moon、主题等数据不会被迁移过程删除。

VPN 授权通过 Android 系统界面完成。隧道由 Android 前台服务运行；应用会等待 Core 返回真实网络配置和授权状态后再应用该网络的配置。首页不会仅凭服务运行状态显示“已连接”。统一 TUN 下的源地址选择和 DNS 隔离不由 Android 保证，详见 [多网络路由契约](docs/multi-network-routing.md)。

开机设置位于 **设置 → 开机启动**。两个选项均默认关闭；自动连接选项会同时启用开机处理。Android 不允许此接收器直接打开 Activity：VPN 授权缺失、没有启用网络或启动失败时会保存提示并尝试发布通知，通知权限关闭时提示会在下次打开应用后显示。服务复用现有连接入口并按现有物理网络等待与恢复流程启动。Manifest 显式声明当前不支持 Android Always-on VPN。

### 配置 Moon

Moon Orbit 请求可以离线预先保存。在 **Moon** 页输入 16 位十六进制 Moon world ID 和 10 位十六进制 seed 节点地址：节点未就绪时选择 **稍后提交**，配置会保存在本机并显示等待提交；节点就绪时选择 **保存并 Orbit**，应用会向 Core 提交请求并记录 Core 返回结果。同一个 Moon 可保存多个不同 Seed，重复条目会去重；节点启动和底层网络重建时会重放已保存的 Orbit 请求及本机 Moon 文件。

在 **基础设施 → Planet 与 Moon** 中可通过系统文件选择器导入/导出 Moon World。详情显示文件来源、World ID、timestamp、Root 和稳定端点。离线导入先原子写入应用私有状态目录；Core 运行时导入会交由 Core 校验并写入状态。Core 接受调用或文件写入不代表 Moon 定义已加载，界面不会根据 Peer 可见性推测加载结果。

管理 Moon 时可分别选择 **删除本地 Moon 文件** 或 **向 Core Deorbit**。本地删除只移除磁盘文件与导入标记，不发送 Deorbit、不删除保存的 Orbit 请求，也不立即移除运行中 Core 的内存定义；它可能在 Core 重建后再次通过保留的 Orbit 请求获取。Deorbit 会请求 Core 删除内存定义及状态文件，只有确认文件已移除后才清除本地 Orbit 记录；失败或状态未知时保留本地记录。

### 管理 Planet

在 **基础设施 → Planet 与 Moon** 中可查看当前官方/自定义 Planet、World ID、timestamp、Root、稳定端点和导入来源。可导入/导出文件、切换回官方 Planet，或确认后删除已保存的自定义 Planet。切换期间若 VPN 正在运行，会完整重建 Core、TUN 和 UDP socket；节点身份目录不会改变。无效自定义文件无法加载时，会回退官方 Planet 并显示提示。

导入文件会先检查大小、World 序列化结构与类型。更新同 ID 且已有 World 时，必须通过 Core 的签名更新验证；首次导入没有本地先前签名密钥，应用不会声称完成来源认证。Core 原有的 World 更新签名检查保持启用。

页面把以下事实分开显示，避免把“请求已提交”误认为“Moon 已验证”：

- **Orbit 请求**：Core 是否接受 `orbit` 调用，以及本机保存是否成功。
- **Seed Peer 可见性**：定时 Peer 查询中能否看到该 seed 地址，以及其角色、延迟和路径。
- **Moon 定义状态**：当前始终显示为“状态待确认”。Core 的 Peer 列表不包含所配置 Moon 的 world ID 或定义加载确认，因此即使 seed 可见或角色显示为 `MOON`，也不能确认指定 Moon 定义已经加载。

Deorbit 后应用会检查 Core 状态目录中的 Moon 文件是否已移除；对于未能加载的损坏文件，Core 桥接也会在 Deorbit 请求成功后尝试清理该文件。若文件仍存在或文件状态无法确认，应用会保留本地记录并提示重试；只有确认文件不存在后才删除本地保存。

### 高级流量分流

**设置 → 流量与路由** 管理仅保存在本机的客户端策略，不会更改 ZeroTier 控制器配置。应用模式含义如下：

- **全部应用**：不按应用包名限制其他应用的 TUN 流量；VPN 宿主 Lunavane 自身会被排除，避免客户端流量递归进入隧道。
- **允许列表**：只让选中的已安装应用使用 VPN。名单为空、条目全部失效或系统应用目录查询失败时会 fail closed，仅 Lunavane 自身进入 VPN；安装应用列表在后台读取，卸载或无效条目会显示为不可用。
- **拒绝列表**：排除选中的已安装应用；已卸载的包不会作为活动排除规则。Android 的应用过滤作用于 VPN 流量范围，不是逐网络的应用规则，也不是设备级防火墙。

逐网络策略可以拒绝该网络下发的地址、普通受管路由、默认路由或 DNS。普通受管路由支持逐 CIDR 覆盖网络默认选择；IPv4 与 IPv6 默认出口必须分别指定，未明确选择的默认路由保持未安装。自定义路由只能绑定到已保存网络；启用时还要求该网络已授权并有同地址族地址。填写下一跳时，下一跳必须落在该网络当前接受的 on-link 前缀内；不填下一跳时，目标须能由已接受的 on-link 前缀直接到达。无效或不可达规则会显示在诊断中且不会安装。

指定排除 CIDR 会从 VPN 路由覆盖范围中移除相应地址。**排除物理 LAN** 根据当前非 VPN Wi-Fi/以太网接口计算私有、链路本地和 IPv6 ULA 前缀；蜂窝网络不提供此类 LAN 前缀。Android 13 及以上通过系统排除路由实现，较早系统展开 CIDR 差集；差集超过 Android 路由数量上限时，该路由计划会 fail closed，不会安装不完整的 VPN 路由。排除只影响被 TUN 捕获的路由，不构成物理网络的防火墙规则。

DNS 可设为自动选择、指定已保存网络、禁用或自定义。走 VPN 的自定义 DNS 必须属于选定的已授权网络，并能由该网络已安装的受管路由覆盖；走系统网络的自定义 DNS 不写入 VPN DNS 列表，DNS 服务器地址会从 VPN 路由覆盖中排除。Android 不保证 DNS 按应用或 ZeroTier 网络隔离。MTU 上限为空表示自动；设置后最终 MTU 仍取控制器网络最小 MTU 与该上限的较小值，过低时按现有 IPv6 约束抑制 IPv6，不会为达到下限而调高 MTU。

保存策略会让正在运行的服务重新规划并更新 TUN，不重建 ZeroTier Core。Android 可能因 VPN Builder 规格变化而替换 TUN 接口；物理底层网络变化仍走既有完整恢复流程。策略细节和边界见[高级流量分流契约](docs/advanced-traffic-routing.md)。

### 导入和导出客户端配置

**设置 → 配置备份** 使用 Android 系统文件选择器读写 UTF-8 JSON，单文件上限为 2 MiB。导入器先验证格式标识、版本、字段和数量上限，再显示网络、启用项、自定义路由、Moon Orbit 请求及冲突摘要。合并模式保留本机已有网络顺序，追加新网络，并合并启用集合、Moon 请求和元数据；覆盖模式以导入网络状态替换本机网络。网络名称、冲突路由规则及 Moon 来源可按界面选项采用导入值。初次打开预览时默认合并，流量策略、外观和可信 Wi-Fi 均未勾选。点「替换已保存配置」会勾选流量策略、外观和文件中存在的可信 Wi-Fi 规则。切回合并时请重新检查勾选项。导入规则不改变本机的可信 Wi-Fi 总开关。

导出时默认不带可信 Wi-Fi 规则。勾选「包含可信 Wi-Fi 信息」后，文件会含有 SSID 和已保存的 BSSID，分享前请检查。导出文件包括已保存网络和路由规则、客户端流量策略、外观、Moon Orbit 请求及已导入 Moon 的 ID/来源元数据。它不包含节点身份或私钥、Planet/Moon 文件内容、开机设置、VPN 授权或运行态。导入 Moon 元数据不会自动导入 Moon World 二进制。完整字段、冲突规则和格式升级约定见[配置文件格式](docs/configuration-format.md)。

## 路由和数据路径

```text
Android 应用流量
        │
        ▼
统一 Android VPN TUN
        │  全局 LPM + 源地址归属检查
        ▼
ZeroTier Core（多网络 Join/Leave，按网络端口）
        │
        ▼
受保护的 UDP socket
        │
        ▼
Android 底层网络
```

- Core 为每个网络提供虚拟地址、路由、DNS、MTU 和组播配置；应用只把已启用且已授权网络的配置纳入统一 TUN。网络成员关系、Core 加入状态和 Android 实际安装状态分别维护。
- 路由按目标地址做全局最长前缀匹配。相同前缀必须由路由规则选择网络或禁用；未解决或禁用的前缀不安装，也不用更宽的 VPN 路由替代。不同长度的前缀重叠只作为提示（advisory）。
- 路由获胜网络必须拥有数据包的精确源地址；源地址不属于该网络时丢弃，不改写源地址、不做 NAT、不跨网络转发。这是统一 TUN 下防止跨网泄漏的应用侧约束。
- 相同地址被多个网络分配时，只应用被选择/获胜网络的地址；未选中的重复地址不应用。
- 统一 TUN 只使用一个 DNS profile。DNS 服务器必须由同一网络实际安装的受管路由覆盖，不能依赖默认路由；多个可用 profile 时选择一个或禁用。TUN MTU 取所有已加入且已授权网络的最小值；若计划包含 IPv6 而最小 MTU 低于 1280，则抑制 IPv6 地址、路由和 DNS，不静默提升 MTU。完整规则见 [多网络路由契约](docs/multi-network-routing.md)。
- TUN 出站包先经过路由和各网络配置世代校验，再交给对应网络的端口层处理 ARP/NDP 和虚拟帧；入站虚拟帧按 network ID 和配置世代交给对应网络上下文。邻居解析期间的 IPv4/IPv6 包进入有界队列。
- Core 回调负责 UDP 数据报、虚拟帧和网络配置。Native worker 按 Core 返回的 deadline 运行后台任务；UDP 收发使用非阻塞 `DatagramChannel`，发送结果会返回给 Core，不会在 Native worker 上执行阻塞式 socket 发送。
- 网络配置回调携带 Network ID 和配置世代，只同步返回配置是否被应用接收，不等待 Android TUN 安装。独立串行执行器合并短时间内的连续更新；只有 Android 地址、路由、DNS 或 MTU 实际变化时才替换健康的统一 TUN。应用分别记录 Core 配置和 Android 实际应用结果。
- 物理网络切换或当前承载网络丢失时，服务会按会话顺序停止并重新创建 Core、统一 TUN 和受保护 UDP socket；节点身份保存在 Core 状态目录中，当前启用集合、路由规则和 Moon 请求从本地偏好设置恢复并重新 Join。
- 停机流程按会话串行化：旧会话的 stop 不会销毁新会话刚建立的 Core handle，TUN、socket、逐网络上下文和邻居队列也按会话清理。单个网络 Leave 只清理该网络上下文，最后一个目标网络离开后才停止会话。
- UDP socket 先由 `VpnService.protect()` 排除在 VPN 路由之外，再尝试显式绑定到选中的物理 `Network`；若 Android 以 `IOException` 拒绝网络绑定，服务保留已保护的 socket 并回退到系统默认物理路由，同时在 **诊断** 页记录。若绑定成功后的发送仍返回 “Network is unreachable”（该网络路由尚未可用），服务也会切换到一个未绑定网络、但仍受 `protect()` 保护的 socket，通过默认物理路由继续发送，并在冷却时间后才重新尝试绑定首选网络。Socket 创建、`protect()` 或本地端口绑定失败仍进入有限退避。服务通过 `VpnService.setUnderlyingNetworks()` 同步当前选定的底层网络。
- 每个虚拟帧和 TUN 写入任务都携带会话 generation、Core handle、network ID、配置世代和安装视图；任务在入队前和执行时都会校验，避免旧会话或旧配置写穿新 TUN、新 Core 或另一网络。
- 访问远端 LAN 时，ZeroTier 网络需要包含目标 LAN 前缀的受管路由；网关节点还必须能转发流量，并有可用的返回路径。**网络** 页显示每个网络实际安装的地址/路由和未解决的路由冲突，可用于确认 Android 收到了哪些目标前缀。

## 权限与隐私

Manifest 声明的权限：

- `INTERNET`：与 ZeroTier 网络通信。
- `ACCESS_NETWORK_STATE`：观察底层网络变化。
- `RECEIVE_BOOT_COMPLETED`：接收系统开机完成广播；自动连接默认关闭，不会自动打开 Activity。
- `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE` 和 `FOREGROUND_SERVICE_LOCATION`：维持用户主动建立的 VPN 前台服务，以及可信 Wi-Fi 开启时声明 `location` 类型的后台监听服务（仅为了在应用不可见时继续读取已连接的 Wi-Fi 身份）。
- `POST_NOTIFICATIONS`：声明并在连接时请求通知权限（Android 13 及以上）；拒绝不会阻止 VPN 连接，但通知可能不可见。
- `QUERY_ALL_PACKAGES`：为应用分流设置读取完整已安装应用目录，支持系统应用、无启动器应用、包名搜索和失效条目显示；查询在后台执行，目录只用于本机策略与界面，不上传。
- `ACCESS_FINE_LOCATION` 与 `ACCESS_COARSE_LOCATION`（所有支持的版本，不设 `maxSdkVersion`）、`ACCESS_WIFI_STATE`：仅在可信 Wi-Fi 开启时读取当前连接 Wi-Fi 的 SSID/BSSID 用于本机匹配。这些字段在 Android 13+ 仍是位置敏感字段，需要位置权限并开启系统定位；`NEARBY_WIFI_DEVICES` 不能解锁它们，因此应用既不声明也不请求。移动数据自动连接不依赖位置权限。
- `ACCESS_BACKGROUND_LOCATION` 在授予前台定位后单独请求。需要开机或后台识别可信 Wi-Fi 时，请打开系统定位，在 **设置 → 自动连接 → 可信 Wi-Fi** 中将位置权限设为“始终允许”。只有“使用期间允许”时，Android 可能在后台隐藏 SSID 或 BSSID。
- 应用不扫描 Wi-Fi、不请求自身位置、不读取或保存 Wi-Fi 密码；后台监听服务声明的 `location` 类型只用于保持上述身份读取权限，且仅在可信 Wi-Fi 开启时声明。
- Android 系统的 `BIND_VPN_SERVICE` 保护服务，并由用户通过系统 VPN 授权界面启用。

应用不申请存储权限。系统文件选择器仅授予用户选定文件的临时读写入口；导入的 Planet/Moon 文件、文件来源名称、节点身份和 Core 状态保存在应用私有目录 `files/zerotier` 或应用私有偏好设置中。已保存网络、当前选择、启用集合、路由规则、客户端流量策略、Moon Orbit 请求与开机设置也保存在应用私有偏好设置中。`QUERY_ALL_PACKAGES` 仅用于本机应用选择和分流策略；应用目录、包名和流量策略不会上传。配置 JSON 是用户主动选择导出的文件，可能包含网络 ID、应用包名、路由、DNS、Moon 请求及来源名称；应按敏感配置妥善保管。导出文件不含身份私钥或 World 二进制。身份私钥不会写入诊断日志。诊断事件仅保留在进程内存中，最多 100 条；清除或进程退出后不再保留。应用不会静默上传配置或基础设施信息，也没有内置遥测上传流程。

首页、网络页、诊断页和截图可能显示 ZeroTier 节点地址、虚拟地址及受管路由等信息；诊断日志会记录运行状态、网络状态和部分下一跳 IP。若在 Issue 或公开讨论中分享日志或截图，请遮盖网络 ID、节点地址、局域网/虚拟地址及其他可识别信息。不要分享身份目录或任何私钥。

<a name="guide-6"></a>

## 故障排查

- **一直等待网络配置**：确认网络 ID 正确且该网络已启用、节点已在控制器中授权，并检查设备是否能访问互联网及 ZeroTier 上游节点。某个网络等待授权时，其他已授权网络仍可继续工作。
- **多网络中只有一个网络不可用**：在 **网络** 页查看该网络的启用状态、加入/授权状态和错误；禁用并重新启用该网络只会影响它自己的 Join/Leave，不会停止其他网络。
- **VPN 已启动但没有虚拟地址或路由**：VPN 系统授权本身不会分配网络配置；检查控制器是否已授权节点并为该网络配置地址和路由。
- **路由冲突、未解决或已禁用**：**网络** 页会显示路由规则和冲突。相同前缀必须选择网络或显式禁用；未解决或禁用的前缀不会安装，也不会回退到更宽的 VPN 路由。
- **跨网络访问目标被丢弃**：统一 TUN 下，数据包的源地址必须属于路由获胜网络；源地址不匹配会被丢弃并记录诊断，应用不会改写源地址或改走其他网络。请使用正确网络的源地址。
- **能访问虚拟网段但不能访问远端 LAN**：检查 **网络** 页的路由列表是否有目标 LAN 前缀及下一跳，并确认远端网关转发和返回路由有效。
- **多网络 DNS 不解析**：统一 TUN 只使用一个可路由的 DNS profile；DNS 服务器必须由同一网络实际安装的受管路由覆盖，不能依赖默认路由。多个可用 profile 时选择一个或禁用 DNS。使用自定义 DNS 时确认选定的 VPN/系统网络传输方式，并核对诊断中的 DNS 模式和传输。
- **允许列表应用无法联网或所有应用都进入 VPN**：检查 **设置 → 流量与路由** 的有效应用模式和诊断中的失效包。空白/全部失效的白名单或应用目录查询失败会仅允许 Lunavane 进入 VPN；系统 VPN 路由及其他 VPN 应用也可能影响最终结果。
- **局域网绕行或自定义路由无效**：确认物理 LAN 前缀来自当前 Wi-Fi/以太网接口，并检查排除项是否与安装路由重叠。自定义下一跳必须位于目标网络已接受的同地址族 on-link 前缀内；诊断会给出拒绝原因。旧 Android 展开排除路由时可能触发路由数量上限，此时相关 VPN 路由计划不会部分安装。
- **导入配置失败或结果不同**：检查 JSON 格式版本、文件大小和预览冲突选择。导入只写客户端偏好，不会携带节点身份或 World 文件，也不会更改开机连接设置；导入 Moon 元数据不等于导入 Moon 二进制文件。
- **IPv6 或大包异常**：统一 TUN 的 MTU 取已加入且已授权网络的最小值；若计划包含 IPv6 而最小 MTU 低于 1280，应用不会静默提升，而是抑制 IPv6 地址、路由和 DNS，此时 IPv6 不可用，IPv4（如有）仍可工作。限制说明见 [多网络路由契约](docs/multi-network-routing.md)。
- **网络切换后暂时离线**：首页的“恢复阶段”和 **诊断** 页会显示当前恢复状态。短暂等待退避重试；若显示恢复失败（Recovery exhausted），切换一次物理网络或重新连接后会重新开始候选选择。打开 **诊断** 页查看 UDP socket、Peer 刷新和邻居解析事件。
- **有物理网络但 UDP socket 创建失败**：查看 **诊断** 页中的 socket 错误。如果系统拒绝 `Network.bindSocket()`，或绑定后仍报 “Network is unreachable”，应用会记录原因并使用已由 `VpnService.protect()` 排除在 VPN 路由之外的默认物理路由继续发送；若 socket 创建、VPN protect 或本地端口绑定失败，则继续有限退避重试。
- **自定义 Planet 无法加载**：检查文件 World 类型和结构；服务会回退到官方 Planet 并在设置页显示提示。若当前 World 的更新签名无效，现有文件会保留。
- **设备重启后未自动连接**：检查 **设置 → 开机启动** 两项开关、VPN 系统授权、至少一个启用网络及 Android 通知权限。若本次开机手动断开过连接，自动连接会保持抑制直至下次启动设备。
- **等待识别 Wi-Fi** 表示当前 Wi-Fi 信息不足以核对已启用的可信规则。开机自动连接或自动恢复会等待，期间 VPN 尚未建立。可点通知打开应用、从首页检查可信 Wi-Fi 设置，或手动连接。确认匹配后保持暂停，确认不匹配或切到移动数据后继续原来的自动连接请求。已运行的 VPN 不会因身份暂时不可读而断开。
- **Moon 文件与 Orbit 状态不同**：设置页的本地文件删除不会 Deorbit，也不会删除保存的 Seed 请求；需要停止 Core 中已加载的定义时，请在连接后单独执行 Core Deorbit。
- **需要提交诊断**：在 **诊断** 页选择并复制必要信息，或截取相关区域，并先遮盖前述地址和 ID。应用不会自动导出或上传诊断内容。

## 多网络真机验收建议

2026-12-31 本地验证通过 295 项 JVM 单元测试，无失败、错误或跳过。Android Lint 报告 0 错误、85 条警告和 2 条提示，Debug APK 和 Android 测试 APK 均构建成功。MuMu Android 12 的开机、可信 Wi-Fi 和模拟蜂窝回调结果见[智能连接设备验收清单](docs/smart-connectivity-device-testing.md)。真实 SIM 切换与[多网络设备验收](docs/multi-network-device-testing.md)仍需另行验证。

快速验收：

1. 连接设备并安装 Debug APK：

   ```sh
   adb devices -l
   ./gradlew --no-daemon :app:installDebug
   ```

2. 用同包名的上一版本覆盖升级，确认保存网络、节点 ID、Moon、基础设施文件和外观保留，旧选中网络只迁入启用集合一次；默认开机选项关闭时重启不自动连接。
3. 启用两个已授权网络，确认只创建一个 Core/统一 TUN，两个网络独立 Join/Leave；禁用其中一个不影响另一个。
4. 用不同长度前缀验证全局 LPM；用相同前缀验证“选择网络/禁用”，确认未解决或禁用路由不安装且不向更宽 VPN 路由回退。
5. 用非获胜网络的源地址访问目标，确认被丢弃且不改写源地址、不跨网转发。
6. 验证单 DNS profile 必须可路由，多个 eligible 时选择或禁用；验证 MTU 取最小值及 IPv6 低于 1280 的限制。
7. Wi-Fi/蜂窝/双卡切换 10 次，确认 Core、TUN、UDP 完整重建后恢复当前启用集合和 Moon，节点地址不变。
8. 在 **Moon** 页验证 Orbit/Deorbit、seed 可见性和“Moon 定义状态待确认”三者独立。
9. 检查简中/英文、浅色/深色、动态取色、大字体、横屏、小屏和无障碍描述。
10. 让设备休眠数分钟后唤醒，确认服务恢复且 TUN/UDP 不重复建立。
11. 导入/导出自定义 Planet 和多个 Moon 文件，验证 World ID、Root、稳定端点、来源、文件原子替换、签名更新拒绝与旧文件保留。
12. 在设备上验证开机设置默认关闭、自动连接需要 VPN 授权与全部已启用网络、无 Activity 自动打开、无网络/无授权通知、手动断开同次开机抑制，以及 Always-on 不受支持。

详细 Planet/Moon 与开机测试步骤见[设备验收清单](docs/multi-network-device-testing.md)。

调试 Native 侧事件时可观察：

```sh
adb logcat -s ZeroTierNova
```

诊断事件只保存在进程内的 **诊断** 页缓冲区，不上传；如遇异常，请结合诊断页和系统 logcat 手动记录。

## 开发结构

- `app/src/main/java/nova/lunavane/MainActivity.kt`：Compose 入口、VPN 授权与连接/断开动作串行化、SAF World 和版本化客户端 JSON 配置导入导出、后台应用目录加载、流量策略同步、开机设置与提示状态。
- `app/src/main/java/nova/lunavane/NetworkProfiles.kt` 与 `NetworkProfileStore.kt`：已保存网络的校验、排序、迁移、启用集合和路由规则及本地持久化；旧版选中网络只迁入启用集合一次，写入失败时保留旧数据。
- `app/src/main/java/nova/lunavane/TunnelState.kt`：可观察的 UI 状态，以及节点、多网络摘要、恢复阶段、Peer、DNS、MTU、Moon 操作结果等只读字段。
- `app/src/main/java/nova/lunavane/vpn/ZeroTierVpnService.kt`：VPN 生命周期、单一 Core/统一 TUN、逐网络 Join/Leave、UDP socket、TUN 转发、邻居解析、物理网络切换、World Core 操作与 Peer 刷新。
- `BootCompletedReceiver.kt`、`BootStartup.kt`：默认关闭的开机决策、Boot ID 去重、手动断开抑制及授权/启动提示。
- `app/src/main/java/nova/lunavane/automation/`：纯 Kotlin 连接自动化状态机（`ConnectionAutomationPolicy`）、串行控制器（`ConnectionAutomationController`）、物理网络监听器、Wi-Fi 身份/权限读取、设置与运行时持久化、后台监听前台服务和快捷设置磁贴。
- `app/src/main/java/nova/lunavane/ui/TrustedWifiScreen.kt`、`AutomationText.kt`：可信 Wi-Fi 管理页面与自动化状态文案映射。
- `WorldInfrastructure.kt`、`MoonStore.kt`：World 结构解析、本地文件原子存储、来源元数据、Planet 模式选择和 Moon 文件/Orbit 请求分离。
- `app/src/main/java/nova/lunavane/vpn/NetworkContext.kt`、`NetworkMembership.kt`、`NetworkPort.kt`：网络会话上下文、配置世代、成员关系差异和逐网络端口。
- `app/src/main/java/nova/lunavane/vpn/MultiNetworkRouting.kt`：地址族、全局 LPM、相同前缀冲突、源地址归属、逐网络策略、自定义路由、DNS profile、排除路由和统一 TUN MTU 的纯逻辑决策。
- `app/src/main/java/nova/lunavane/TrafficRoutingStore.kt`、`vpn/TrafficRoutingConfig.kt`、`vpn/ApplicationRouting.kt` 与 `vpn/RouteExclusion.kt`：客户端流量策略、应用包过滤解析、CIDR 差集和偏好 JSON 持久化。
- `app/src/main/java/nova/lunavane/ClientConfiguration.kt`、`ui/ConfigurationSettingsScreen.kt`：版本化配置文件校验、导入预览/合并和 SAF 配置迁移界面。
- `app/src/main/java/nova/lunavane/vpn/`：会话校验、UDP 发送结果、有界包预算、网络候选与切换策略、恢复策略/调度和 Peer 行解析等可测试逻辑。
- `app/src/main/java/nova/lunavane/core/`：JNI 声明和 Native 回调接口。
- `app/src/main/cpp/NativeBridge.cpp`：官方 ZeroTier C API 桥接、原子状态文件持久化、World 类型/签名更新校验、Moon 导入和 Peer 查询；所有 JNI 方法需与 Kotlin 声明保持同步。
- `app/src/main/cpp/zerotier/`：固定版本 ZeroTier Core 源码及其依赖。
- `app/src/main/java/nova/lunavane/ui/`：四页 Compose 界面、Material 3 主题、连接状态映射、输入校验和通用组件；`ui/components/` 放置电源按钮、品牌标记、路径卡片等复用组件。
- `app/src/main/res/values/`、`app/src/main/res/values-night/` 与 `app/src/main/res/values-zh-rCN/`：英文和简体中文文案，以及日间/夜间启动主题与颜色。
- `app/src/test/java/nova/lunavane/vpn/`：本地 JVM 单元测试，覆盖会话校验、发送结果、恢复策略和调度、候选选择、包预算、Peer 解析、多网络路由决策、网络成员关系和网络端口。
- `app/src/test/java/nova/lunavane/ui/`：连接状态推导、输入校验和 Moon 分组的本地单元测试。
- `app/src/test/java/nova/lunavane/NetworkProfilesTest.kt`：网络列表迁移、去重、重命名、选择、删除、排序、最近使用、启用集合和路由规则状态。
- `docs/multi-network-architecture.md`、`docs/multi-network-routing.md`、`docs/advanced-traffic-routing.md`、`docs/configuration-format.md`、`docs/smart-connectivity.md`、`docs/multi-network-device-testing.md` 与 `docs/smart-connectivity-device-testing.md`：多网络架构、客户端路由与流量策略、配置文件契约、连接自动化契约和设备验收清单。
- `docs/v0.10.0-release-notes.md`、`docs/v0.11.0-release-notes.md`、`docs/v0.12.0-release-notes.md` 与 `docs/v0.13.0-release-notes.md`：各阶段发布说明草稿。

## 已知限制

- 多网络尚未执行设备验收，不能据 JVM、Lint 和构建结果确认 Wi-Fi/蜂窝与双 SIM 切换、覆盖升级或长时间高负载下的稳定性。
- 已在 MuMu Android 12 验证开机与可信 Wi-Fi 策略。可信 Wi-Fi 匹配依赖系统提供的 SSID/BSSID，启用精确匹配时需要至少一个可用的 BSSID。系统掩码不能作为接入点保存。
- 应用被强制停止或进程被系统终止后，ConnectivityManager 回调停止送达，直到用户重新打开应用或系统重新启动前台服务。应用不绕过强制停止，也不要求禁用电池优化。
- 移动数据自动连接依赖 Android 报告蜂窝为活动物理网络；部分厂商系统在 Wi-Fi 与蜂窝并存时行为不同，需按设备验收清单确认。
- CI 运行 JVM 单元测试、Android Lint 并构建应用及设备测试 APK，但不执行设备测试。连接测试设备后可用 `./gradlew --no-daemon :app:connectedDebugAndroidTest` 验证文件传输与页面重建；每次正式发布仍需按发布手册做真机验收。
- 已验证环境不代表 IPv6、所有 Android 厂商系统、所有网络或所有 ZeroTier 拓扑均已验证。
- 多个网络共享一个 Core 和一个统一 TUN。单个物理底层网络异常会触发整个会话重建，期间所有网络短暂中断；网络之间不是故障隔离的独立隧道。
- Android 应用过滤和路由排除由 `VpnService.Builder` 提供，实际行为受 Android 版本与厂商系统影响。`QUERY_ALL_PACKAGES` 受应用商店政策约束；分发渠道可能要求提交包可见性用途说明或调整审核申报，部署前应核对目标渠道的当前政策。
- 相同前缀冲突必须由用户选择网络或显式禁用；未解决或禁用的路由不会安装，也不会回退到更宽的 VPN 路由。不同长度的前缀重叠只提供 advisory，最终可达性仍取决于 LPM、源地址归属、对端授权和远端网关。
- 数据包的源地址必须属于路由获胜网络；不匹配的包会被丢弃并记录诊断，应用不会改写源地址、不做 NAT、不跨网络转发。
- 统一 TUN 只使用一个 DNS profile，且 DNS 服务器必须由同一网络实际安装的受管路由覆盖，不能依赖默认路由。多个 eligible profile 时只能选择一个或禁用；Android 不保证 DNS 按网络隔离，也不保证统一 TUN 下的源地址选择，因此 DNS 选择不是安全边界。
- 统一 TUN 的 MTU 取所有已加入且已授权网络的最小值；若计划包含 IPv6 而最小 MTU 低于 1280，则抑制 IPv6 地址、路由和 DNS，不静默提升到 1280。
- 界面不显示连接时长、传输速率或流量统计。应用目前没有可靠的本地统计数据源，因此不会用估算值或伪造值填充这些指标；Peer 延迟仅显示 Core 实际返回的字段。
- 网络连通性依赖 Android 底层网络、ZeroTier 上游可达性、对端授权、受管路由和远端网关配置。网络策略阻止 UDP 时，应用不能保证连接可用。
- Moon Orbit 请求被 Core 接受不代表 seed 已成功获取 Moon 定义；获取过程是异步的。Peer 列表也不提供指定 Moon world ID 的定义加载确认，因此界面不会把 seed 可见或 `MOON` 角色当作已验证。
- 首次导入的 Planet/Moon 文件只检查结构、类型与大小；在没有既有同 ID World 时，Core API 没有可用于认证来源的本地更新密钥。应用会对已有 World 的更新使用 Core 签名链校验，但不声称初始文件已被认证。
- 开机自动连接默认关闭。Android 厂商后台限制、用户撤销 VPN 授权或启动时没有可用底层网络，可能阻止或延迟服务启动；Always-on VPN 明确不受支持。
- UDP 恢复采用有限退避；退避耗尽后应用停止自动重试，等待新的物理网络事件或用户重新连接。这不是无限重连保证。
- 底层网络候选目前只包含 Wi-Fi、蜂窝和以太网；蓝牙共享、USB 网卡等类型的网络会被忽略，不会被选作 ZeroTier 的底层传输。
- Peer 查询每 5 秒通过 Native worker 执行一次，其字段只包含 Core 明确初始化的数据；未被 Core 填充的 bonding 字段不会显示。

## 许可证

Lunavane 自行编写的实现代码、Android 资源和项目构建配置采用 Mozilla Public License 2.0（MPL-2.0），完整文本见 [`LICENSE`](LICENSE)。该许可证不适用于 vendored `app/src/main/cpp/zerotier/` 源码或 Gradle Wrapper 文件，也不会更改任何第三方文件原有的许可条件。

ZeroTier Core、其依赖和 Gradle Wrapper 须遵守各自随附的许可证。归属与许可摘要见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 及各组件的许可证文件；分发或修改第三方代码时请保留其版权和许可声明。

---

<p align="center"><a href="https://github.com/100pangci">100pangci</a> &nbsp; · &nbsp; <a href="#project-top">↑ Lunavane</a></p>
