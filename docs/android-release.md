# Android 发布手册

## 一次性设置

Release 包名为 `nova.lunavane`。Android 覆盖升级要求签名身份兼容，并拒绝普通安装降级。若曾在 GitHub 之外发布过同包名的正式 APK，请先用 `apksigner verify --print-certs` 核对证书，复用原密钥，不要新建。Debug 签名不能用于正式发布。

如果从未发布过此包名，只生成一次正式密钥。下面的命令可在 Git Bash 中执行；它会在用户目录下创建密钥库，并交互式提示输入口令。使用密码管理器生成并保管高强度口令；PKCS#12 的密钥口令与密钥库口令相同。

```sh
umask 077
mkdir -p "$HOME/.lunavane-signing"
keytool -genkeypair -storetype PKCS12 -keystore "$HOME/.lunavane-signing/lunavane-release.p12" \
  -alias lunavane-release -keyalg RSA -keysize 4096 -validity 36525 -dname 'CN=Lunavane Release'
```

不要对已有的正式 keystore 重跑生成命令。将密钥库保存在仅维护者可访问的位置（Windows 上需检查目录的 NTFS 权限，不能只依赖 `umask`），保留一份加密离线备份，并验证备份可以打开。GitHub Secrets 不能作为可取回的密钥备份。不要把密钥、Base64 或口令提交到 Git、输出到日志或粘贴到聊天。导出证书的 SHA-256 指纹不是秘密，可通过 `keytool -list -v -keystore "$HOME/.lunavane-signing/lunavane-release.p12" -alias lunavane-release` 查看。

在 GitHub **Settings → Environments** 创建 `android-release`，将部署来源限定为 `v*` 标签，并配置可信的 Required reviewers；多人维护时建议禁止自行审批。在仓库规则中保护 `main`，限制谁能创建 `v*` 标签，并禁止移动或删除已发布的版本标签。工作流会检查标签指向 `main` 历史中的提交；标签保护和审批也必须在 GitHub 配置，因为发布标签能决定执行哪个版本的工作流。

只在 `android-release` 环境配置下表，不要将签名密钥设为整个仓库都可用的 Secrets。

| 类型 | 名称 | 值 |
| --- | --- | --- |
| Secret | `LUNAVANE_RELEASE_KEYSTORE_BASE64` | 密钥库文件的 Base64（可从下方命令直接通过标准输入设置） |
| Secret | `LUNAVANE_RELEASE_STORE_PASSWORD` | 密钥库口令 |
| Secret | `LUNAVANE_RELEASE_KEY_PASSWORD` | 密钥口令；PKCS#12 与密钥库口令相同 |
| Variable | `LUNAVANE_RELEASE_KEY_ALIAS` | 密钥别名，本例为 `lunavane-release` |
| Variable | `LUNAVANE_RELEASE_CERT_SHA256` | 正式证书 SHA-256 指纹，可含冒号 |

如果使用上面的 PKCS#12 密钥库，可在仓库根目录、已登录 GitHub CLI 的交互式终端一次配置上面五项（Windows 推荐使用 PowerShell，其他平台按需用 `python3`）：

```sh
python -I scripts/configure-release-signing.py 100pangci/Lunavane
```

脚本会先检查环境保护，通过隐藏提示读取密钥库口令并核对证书指纹，再单独询问是否上传。口令和 Base64 不会进入命令行参数。不使用脚本时，也可以在 GitHub 环境页面手动添加上表条目。

## 本地构建与验收

在当前 shell 会话设置 `LUNAVANE_RELEASE_STORE_FILE`（密钥库绝对路径）、`LUNAVANE_RELEASE_STORE_PASSWORD`、`LUNAVANE_RELEASE_KEY_ALIAS`、`LUNAVANE_RELEASE_KEY_PASSWORD`。请从密码管理器交互式设置口令，避免将明文放入命令历史。不完整的签名配置会阻止打包，不影响 Debug 构建。

在要发布的 `main` 提交上创建本地标签（此时先不推送），然后在仓库根目录运行：

```sh
./gradlew --no-daemon --no-build-cache --no-configuration-cache :app:assembleRelease :app:bundleRelease
```

输出文件为 `app/build/outputs/apk/release/app-release.apk` 和 `app/build/outputs/bundle/release/app-release.aab`。设置 `LUNAVANE_RELEASE_CERT_SHA256` 后，可以用 CI 的校验脚本复查包名、版本、原生库、APK 对齐和证书。以下示例假定本地标签为 `v1.2.3`：

```sh
python3 -I scripts/verify-release.py app/build/outputs/apk/release/app-release.apk \
  app/build/outputs/bundle/release/app-release.aab 1.2.3 "$(git rev-list --count HEAD)"
```

在真实设备上验证首次安装、从上一正式版覆盖升级（如有）、启动、VPN 授权、连接和断开。通过后退出包含口令的会话。GitHub Release 的 APK 用于直接分发；AAB 只作为应用商店提交产物，不会自动上传到 Google Play。若将来启用 Play App Signing，需要先决定应用签名密钥和上传密钥的关系；Play 实际下发 APK 的签名必须与直装 APK 兼容，两个渠道才能互相升级。

## 发布到 GitHub Releases

1. 等待目标 `main` 提交的 Android CI 通过，每次发布使用新的 `vX.Y.Z` 标签（不允许前导零）；新版本的标签及 Git 提交数都必须比已有 Release（包括草稿）大。不要重打或移动已发布的标签。
2. 推送标签，例如 `git push origin v1.2.3`。审批 `Android Release` 运行中的 `android-release` 部署。
3. 工作流运行单元测试和 Release Lint，构建并验证签名 APK/AAB，再创建 Draft Release，附上两份二进制、`SHA256SUMS` 和第三方许可声明。发布任务与签名任务隔离，不接收密钥。
4. 维护者从 GitHub Release 草稿下载安装签名 APK，完成真机验收，并检查下载文件及版本说明。
5. 验收通过后，在 GitHub Releases 编辑该草稿，手动点击 **Publish release** 公开发布。无需重新构建或推送标签。

发布失败时先查看 Actions 日志。发布前失败可重新运行；若 GitHub 已留下未完成的草稿，请先确认它未公开且对应本次运行，再由维护者检查并处理草稿。工作流不会自动覆盖已有 Release。工作流产物保留 7 天，可用于核对发布失败时生成的文件。
