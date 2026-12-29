# 客户端配置 JSON 格式

本文件定义 **设置 → 配置备份** 导入/导出的版本化 JSON。它用于迁移 Lunavane 客户端偏好，不是 ZeroTier 网络配置、World 文件、节点备份或可直接导入控制器的文件。

## 文件封装与兼容性

- 编码为 UTF-8 JSON；最大文件大小为 2 MiB。
- 根对象的 `format` 必须为 `nova.lunavane.configuration`。当前导出使用 `version: 2`，导入接受版本 `1` 和 `2`。
- 无法解析、格式标识不符、版本不支持、必需结构缺失、关键标识/枚举/CIDR 字段错误或超出数量限制时，整份配置拒绝导入，不应用部分设置。应用包名、DNS 地址和运行时可达性会在策略应用时再次检查；无效条目可能保留为不可用/诊断项并按流量策略 fail closed，而不是因此拒绝整份文件。
- 新版本如改变字段语义，应递增版本并定义显式迁移；旧版本不能被猜测性地套用新语义。
- JSON 中不存放身份密钥，也不包含 Planet/Moon World 二进制。

## 顶层结构

下面的版本 2 示例使用空网络列表。`trafficRouting` 有独立的版本号和必填字段，不能简写成 `{}`。客户端格式见 [ClientConfiguration.kt](../app/src/main/java/nova/lunavane/ClientConfiguration.kt)，流量子格式见 [TrafficRoutingStore.kt](../app/src/main/java/nova/lunavane/TrafficRoutingStore.kt)。示例只用于对照字段，在已有网络的设备上应用「替换已保存配置」会清空保存的网络。

```json
{
  "format": "nova.lunavane.configuration",
  "version": 2,
  "networks": {
    "profiles": [],
    "selectedNetworkId": "",
    "enabledNetworkIds": [],
    "routeRules": {}
  },
  "trafficRouting": {
    "version": 1,
    "application": { "mode": "ALL", "packages": [] },
    "networkPolicies": [],
    "defaultRoutes": {
      "ipv4DecisionMade": false,
      "ipv6DecisionMade": false
    },
    "customRoutes": [],
    "exclusions": { "cidrs": [], "excludePhysicalLan": false },
    "dns": {
      "mode": "AUTOMATIC",
      "customServers": [],
      "customDomain": "",
      "customTransport": "VPN"
    },
    "mtuUpperBound": null
  },
  "appearance": {
    "themeMode": "SYSTEM",
    "dynamicColor": true
  },
  "trustedWifi": {
    "enabled": false,
    "profiles": []
  },
  "moons": {
    "orbitRequests": [],
    "importedWorlds": []
  }
}
```

### `networks`

- `profiles`：按当前顺序排列的数组，最多 512 项。每项含 16 位十六进制 `networkId`、最多 120 字符的 `name`、非负 `createdAtMillis` 和 `lastUsedAtMillis`。ID 不可重复。
- `selectedNetworkId`：空字符串或 `profiles` 中存在的 ID。
- `enabledNetworkIds`：网络 ID 数组，所有 ID 必须在 `profiles` 中。
- `routeRules`：最多 4096 条，将现有多网络路由规则键映射到网络 ID 或空字符串（显式禁用）。非空目标必须指向本文件中的已保存网络。规则键按当前路由规则解析器校验。

### `trafficRouting`

其完整对象由版本 1 的流量策略编解码器管理，主要字段如下：

- `version`：流量策略子格式版本，当前为 `1`。
- `application`：`mode` 为 `ALL`、`ALLOWLIST` 或 `DENYLIST`，`packages` 为包名数组。
- `networkPolicies`：逐网络接受地址、受管路由、IPv4/IPv6 默认路由、DNS 的开关及逐 CIDR 路由决定。
- `defaultRoutes`：分别保存 IPv4/IPv6 默认出口及是否已作决定。
- `customRoutes`：目的 CIDR、目标网络 ID、可选下一跳、启用状态和备注。
- `exclusions`：手工排除 CIDR 和排除当前物理 LAN 的选项。
- `dns`：`AUTOMATIC`、`NETWORK`、`DISABLED` 或 `CUSTOM` 模式；自定义 DNS 还包括服务器、搜索域和 `VPN` / `SYSTEM_NETWORK` 传输方式。
- `mtuUpperBound`：空值或 576–9000 的整数上限；最终 TUN MTU 仍不能高于网络配置最小值。

网络 ID、路由目标、路由 CIDR、枚举值、部分文本长度和数组大小按各字段规则校验。包名是否有效/已安装、DNS 地址是否可用以及路由是否当前可达，会在运行时策略解析中处理。流量策略子对象最大 1 MiB；完整文档另受 2 MiB 上限约束。具体路由生效条件见[高级流量分流契约](advanced-traffic-routing.md)。

### `appearance`

- `themeMode`：`SYSTEM`、`LIGHT` 或 `DARK`。
- `dynamicColor`：布尔值。

### `trustedWifi`（版本 2 新增，版本 1 中可缺省）

- `enabled`：文件中记录的可信 Wi-Fi 开关。**导入永远不会因此开启本机的可信 Wi-Fi**；本机开关始终保持导入前的值，用户须自行启用。
- `profiles`：可信规则数组，最多 64 项。每项含：
  - `id`：1–64 位字母、数字、`-` 或 `_`，在文件内唯一。
  - `name`：显示名，最多 60 字符；为空时回退为 SSID 的清理值。
  - `ssid`：必填，按与系统读取相同的规则去除引号并拒绝 `<unknown ssid>` 等占位值。
  - `matchMode`：`SSID`（匹配该 SSID 的所有 AP，含 Mesh/双频漫游）或 `SSID_AND_BSSID`（还需 BSSID 命中）。
  - `enabled`：布尔值。
  - `bssids`：最多 32 个 BSSID，接受冒号/短横线/点分隔的六组十六进制；`00:00:00:00:00:00` 与 `02:00:00:00:00:00` 是平台掩码占位值，会被丢弃。`SSID_AND_BSSID` 规则若没有有效 BSSID，会降级为 `SSID` 规则而不是保存一条永远无法匹配的规则。
- 导入包含可信规则的文件时，预览会显示与本机 ID 冲突的规则；首次进入预览时默认合并，“导入可信 Wi-Fi 网络”未勾选。合并模式按 ID 保留本机冲突值（除非选择优先导入）；覆盖模式在勾选时替换规则列表。
- 导出时默认不包含可信规则，`trustedWifi` 写为 `enabled: false` 和空的 `profiles`。勾选“包含可信 Wi-Fi 信息”时写入本机开关值与规则，文件中可能出现 SSID/BSSID。
- 该节不包含任何运行时状态：暂停模式、可信暂停、手动覆盖、VPN 授权或权限状态都不导出，也不会被导入。

### `moons`

两组数组分别最多 4096 项。

- `orbitRequests`：`worldId` 与非零 10 位十六进制 `seed` 的列表。
- `importedWorlds`：`worldId` 与可选 `source` 元数据。此处只记录本机导入标记与显示来源，不携带对应 Moon 文件内容。

## 导入预览和应用规则

导入文件验证成功后先显示预览与冲突摘要，用户选择 **合并** 或 **覆盖**。合并默认保留本机冲突项，也可选择优先导入值；流量策略和外观由独立选项控制。点“替换已保存配置”会勾选流量策略和外观。文件带有可信规则时还会勾选“导入可信 Wi-Fi 网络”。这些选项均可取消。切回“与本机配置合并”只改变模式，已有勾选会保留。见[预览界面](../app/src/main/java/nova/lunavane/ui/ConfigurationSettingsScreen.kt)。

### 合并

- 保留本机网络顺序和同 ID 的本机资料；把文件中的新网络按文件顺序追加。
- 冲突处理选择“优先导入”时，同 ID 网络资料改用文件值；否则保留本机值。
- 启用网络集合取本机和文件集合并集，并限制在合并后的资料列表中。
- 勾选“发生冲突时使用导入值”且文件选择有效时，采用文件中的网络选择。其他情况按本机当前项、文件选择、首个网络的顺序选取有效项。
- 文件中新出现的路由规则被加入；冲突键默认保留本机值，选择“优先导入”时使用文件值。
- Moon Orbit 请求与导入 World ID 集合合并去重。重复来源默认保留本机值，选择“优先导入”时使用文件来源。
- 流量策略和外观只在相应导入选项打开时替换本机值。

### 覆盖

网络资料、选择、启用集合、路由规则和 Moon 请求/元数据以文件内容替换本机对应配置。流量策略、外观与可信规则仍由各自选项控制；取消选项时保留本机值。覆盖模式勾选“导入可信 Wi-Fi 网络”时替换规则列表，但可信 Wi-Fi 开关仍保留本机值。

### 保存失败

网络、流量策略、Moon 请求/元数据和外观偏好会先写入同一个 SharedPreferences 编辑事务，再提交。暂存失败时不提交；提交失败时应用尝试用原值恢复。只有偏好提交成功后才更新界面，并在活动会话发送异步网络同步。存储提交成功不代表 Android 已完成 TUN 重配；实际安装结果以诊断状态和设备验收为准。

## 不包含的状态

导出文件不会保存或恢复：

- ZeroTier Node ID 对应的身份、私钥或 Core 状态目录。
- 官方/自定义 Planet 或任何 Moon World 的二进制内容。
- VPN 系统授权、运行中的 Core/TUN、底层网络、Peer 状态和诊断日志。
- 开机处理、开机自动连接及同次开机手动断开抑制状态。
- 移动数据自动连接开关。可信 Wi-Fi 开关值可以随规则导出，但导入不会修改本机开关。
- 自动化运行时状态：暂停模式、可信暂停及其恢复意图、手动覆盖、稳定性窗口、等待中的命令。

导出文件可能包含网络 ID、应用包名、路由/DNS 策略和 Moon 请求/来源名称；选择包含可信 Wi-Fi 时还会包含 SSID 与 BSSID。系统文件选择器由用户指定导入和导出位置；分享前请检查文件内容并按敏感配置保管。导出从不包含 Wi-Fi 密码；应用本身不读取也不存储 Wi-Fi 密码。

选择导出位置前，应用在私有缓存中暂存一份导出快照。页面保存恢复令牌、导出类型、是否包含可信 Wi-Fi、建议文件名、创建时间和选择器阶段，不把文件内容放入 Activity 状态。重建时只为尚未启动的选择器发起请求，已经启动的选择器等待原结果。保存结束或取消后删除快照；清理超过 24 小时的遗留文件时跳过有效会话，导出会话最长保留 48 小时。若系统回收缓存导致恢复失败，请重新导出。
