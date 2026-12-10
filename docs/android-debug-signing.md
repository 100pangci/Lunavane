# CI Debug 固定签名

通过 GitHub Actions 提供的 Debug APK 使用专用私钥，证书 SHA-256 固定不变，后续同包名、同签名且版本号不下降的 APK 可覆盖升级。Debug 包名为 `nova.lunavane.debug`，正式版仍是 `nova.lunavane`，两者密钥、配置和数据相互独立。本地 Gradle Debug 构建仍使用本机默认 Debug 密钥，不强制访问 CI 私钥。

## 一次性配置

在维护者自己的可信电脑上安装 JDK 17、Python 3 和 GitHub CLI，执行 `gh auth login`，确保登录账号拥有仓库 Actions Secrets 和 Variables 管理权限。切勿在公共电脑上生成密钥。

在仓库根目录运行（首次配置才带 `--generate`）：

```sh
python3 -I scripts/configure-debug-signing.py 100pangci/Lunavane --generate
```

按提示输入强口令并确认上传。脚本将密钥保存到 `~/.lunavane-signing/lunavane-ci-debug.p12`，使用别名 `lunavane-ci-debug`，同时把下面三项配置到仓库级 GitHub Actions Secrets/Variables：

| 类型 | 名称 | 用途 |
| --- | --- | --- |
| Secret | `LUNAVANE_DEBUG_KEYSTORE_BASE64` | 独立 PKCS#12 密钥库 |
| Secret | `LUNAVANE_DEBUG_STORE_PASSWORD` | 密钥库和密钥口令（相同） |
| Variable | `LUNAVANE_DEBUG_CERT_SHA256` | 固定 Debug 证书的 SHA-256 |

脚本通过隐藏提示读入口令，通过标准输入向 GitHub CLI 传输密钥材料，不在命令参数、日志或 Git 中输出秘密。请检查本地文件权限（Windows 请确认 NTFS 权限），保留一份加密的离线备份与口令。GitHub Secrets 无法作为可取回的密钥备份。密钥不可提交到源码、缓存或公开产物。

已经配置好的密钥不要重新生成。如需恢复缺失的 Secret，使用原有密钥库并省略 `--generate`；脚本核对已固定的证书，拒绝无意更换签名。不要使用正式发布私钥。

## 工作流与升级

- 所有 PR 及 main 推送继续运行单元测试、Lint 和 Debug 编译，以及独立的临时签名冒烟测试。临时密钥及测试 APK 只在 runner 临时目录内使用，运行结束即删除，不上传。
- 同仓库 PR、main 推送和维护者手动触发可以进行固定签名。外部 Fork PR 不接触私钥；没有专用配置时不上传 APK，部分配置、错误私钥、证书指纹不匹配或非 Debug 包均阻止产物上传。仓库写权限应仅授予可信维护者。
- 固定签名在 Gradle 构建及测试结束后完成，私钥仅传入签名步骤，不进入 Gradle 或缓存。签名后验证包名、Debug 属性、APK 对齐及唯一证书指纹，再上传 `Lunavane-debug`。
- 配置完毕后，在 GitHub Actions 重新运行 Android CI，并核对运行日志中 `Verified Debug APK with certificate SHA-256` 的指纹。后续所有固定签名产物必须使用这个指纹。
- 已安装旧临时签名的 Debug 包时，第一次切换需要卸载旧包并重新安装。卸载会清除本机 Debug 数据，先通过应用设置导出可导出的配置，并注意节点身份可能需要重新授权。固定签名之后即不再因 CI runner 更换而需要卸载。正式版无需卸载。
