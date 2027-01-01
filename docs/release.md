# 正式版构建与更新

## 安装与存档

在 [GitHub Releases](https://github.com/zvensmoluya/tavern-player/releases) 选择对应版本的 APK。正式版使用固定的包名和签名，以后打开新版 APK 即可覆盖更新，保留本机数据。

| 安装来源 | Android 应用 ID | 签名 |
| --- | --- | --- |
| 正式版 | `io.github.zvensmoluya.tavernplayer.app` | 专用发布密钥 |
| 开发版 | `io.github.zvensmoluya.tavernplayer` | 本机调试密钥 |
| 早期试验版 | `io.github.zvensmoluya.tavernplayer.experimental` | 当时的调试密钥 |

三者可以并存，角色、模型连接和对话各自保存。首次安装正式版需重新导入角色、配置模型。要回看旧对话，请保留原应用。遇到安装冲突，先核对包名和签名，卸载会删除本地数据。

## 构建

在 `app/build.gradle.kts` 更新 `versionName` 并递增 `versionCode`。使用仓库的 Gradle Wrapper、Android SDK、Node.js 和 npm。日常开发运行 `:app:assembleDebug` 即可。

```powershell
.\gradlew.bat :app:assembleRelease :app:lintRelease
```

未签名包位于 `app/build/outputs/apk/release/`。构建不读取发布密钥。发布者在签名机上确认源码和构建结果，确保 Android SDK Build Tools 的 `aapt`、`zipalign` 和 `apksigner` 在 PATH 中，再运行签名脚本。

```powershell
.\tools\sign-release.ps1
```

脚本在本机读取专用 PKCS#12 密钥库和 Windows 账户加密的密码，核对包名、版本、调试标志、对齐和证书，生成 `build/release/v<版本>/` 下的 APK 与 `SHA256SUMS.txt`。只分发这两个文件。

正式版签名证书的 SHA-256 指纹

```text
3b9ace25a412d68ee09bcd076e94ad9748ceec962e2977ad2d9fb9fad2664c4c
```

发布者应离线备份密钥库，并用密码管理器单独保存解锁密码。Windows 账户加密的密码文件仅供本机使用。换机前用备份核对证书指纹，沿用原密钥。详见 [Android 应用签名](https://developer.android.com/studio/publish/app-signing)。

## 发布前后

1. 用待发的签名 APK 验证安装、启动、导入、模型回复、互动卡与重开续聊。后续版本再用上一个正式版的测试存档核对覆盖更新。
2. 从构建对应的提交创建版本标签，在 GitHub Releases 写清主要玩法、兼容改进和影响用户的变化。附上验证过的 APK 和校验文件。
3. 发布后核对附件、版本和校验值，同步中英文 README 的下载入口与版本说明。主分支提前介绍新能力时标明适用版本。
