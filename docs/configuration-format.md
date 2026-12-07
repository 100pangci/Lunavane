# 客户端配置 JSON 格式

本文件定义 **设置 → 配置** 导入/导出的版本化 JSON。它用于迁移 Lunavane 客户端偏好，不是 ZeroTier 网络配置、World 文件、节点备份或可直接导入控制器的文件。

## 文件封装与兼容性

- 编码为 UTF-8 JSON；最大文件大小为 2 MiB。
- 根对象必须包含 `format: "nova.lunavane.configuration"` 与当前支持的 `version: 1`。
- 无法解析、格式标识不符、版本不支持、必需结构缺失、关键标识/枚举/CIDR 字段错误或超出数量限制时，整份配置拒绝导入，不应用部分设置。应用包名、DNS 地址和运行时可达性会在策略应用时再次检查；无效条目可能保留为不可用/诊断项并按流量策略 fail closed，而不是因此拒绝整份文件。
- 新版本如改变字段语义，应递增版本并定义显式迁移；旧版本不能被猜测性地套用新语义。
- JSON 中不存放身份密钥，也不包含 Planet/Moon World 二进制。

## 顶层结构

```json
{
  "format": "nova.lunavane.configuration",
  "version": 1,
  "networks": {
    "profiles": [],
    "selectedNetworkId": "",
    "enabledNetworkIds": [],
    "routeRules": {}
  },
  "trafficRouting": {},
  "appearance": {
    "themeMode": "SYSTEM",
    "dynamicColor": true
  },
  "moons": {
    "orbitRequests": [],
    "importedWorlds": []
  }
}
```

### `networks`

- `profiles`：按当前顺序排列的数组。每项含 16 位十六进制 `networkId`、最多 120 字符的 `name`、非负 `createdAtMillis` 和 `lastUsedAtMillis`。ID 不可重复。
- `selectedNetworkId`：空字符串或 `profiles` 中存在的 ID。
- `enabledNetworkIds`：网络 ID 数组，所有 ID 必须在 `profiles` 中。
- `routeRules`：将现有多网络路由规则键映射到网络 ID 或空字符串（显式禁用）。非空目标必须指向本文件中的已保存网络。规则键按当前路由规则解析器校验。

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

### `moons`

- `orbitRequests`：`worldId` 与非零 10 位十六进制 `seed` 的列表。
- `importedWorlds`：`worldId` 与可选 `source` 元数据。此处只记录本机导入标记与显示来源，不携带对应 Moon 文件内容。

## 导入预览和应用规则

导入文件验证成功后先显示预览与冲突摘要，用户选择 **合并** 或 **覆盖**。合并默认保留本机冲突项，也可选择优先导入值；流量策略和外观由独立选项控制。覆盖默认选择导入流量策略和外观，但用户可以取消各自选项。

### 合并

- 保留本机网络顺序和同 ID 的本机资料；把文件中的新网络按文件顺序追加。
- 冲突处理选择“优先导入”时，同 ID 网络资料改用文件值；否则保留本机值。
- 启用网络集合取本机和文件集合并集，并限制在合并后的资料列表中。
- 选择网络尽量保留本机当前项；只有当前选择不再有效时才选用文件选择或首个网络。
- 文件中新出现的路由规则被加入；冲突键默认保留本机值，选择“优先导入”时使用文件值。
- Moon Orbit 请求与导入 World ID 集合合并去重。重复来源默认保留本机值，选择“优先导入”时使用文件来源。
- 流量策略和外观只在相应导入选项打开时替换本机值。

### 覆盖

网络资料、选择、启用集合、路由规则和 Moon 请求/元数据以文件内容替换本机对应配置。流量策略与外观仍由各自选项控制；取消选项时保留本机值。

### 保存失败

网络、流量策略、Moon 请求/元数据和外观偏好会先写入同一个 SharedPreferences 编辑事务，再提交。暂存失败时不提交；提交失败时应用尝试用原值恢复。只有偏好提交成功后才更新界面，并在活动会话发送异步网络同步。存储提交成功不代表 Android 已完成 TUN 重配；实际安装结果以诊断状态和设备验收为准。

## 不包含的状态

导出文件不会保存或恢复：

- ZeroTier Node ID 对应的身份、私钥或 Core 状态目录。
- 官方/自定义 Planet 或任何 Moon World 的二进制内容。
- VPN 系统授权、运行中的 Core/TUN、底层网络、Peer 状态和诊断日志。
- 开机处理、开机自动连接及同次开机手动断开抑制状态。

导出文件可能包含网络 ID、应用包名、路由/DNS 策略和 Moon 请求/来源名称。系统文件选择器由用户指定导入和导出位置；分享前请检查文件内容并按敏感配置保管。
