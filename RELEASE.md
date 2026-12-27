# Ferry 本地发行检查

这里的命令只准备本机文件。发布到远端、安装应用和操作设备都不在这些命令内。

## 使用安装包

- Windows 便携包面向 x64。解压整个目录，保留 DLL、`data`、`web` 和许可文件。第一次运行时如果缺少 MSVC 运行库，可核对微软的 [Visual C++ 运行库说明](https://learn.microsoft.com/zh-cn/cpp/windows/latest-supported-vc-redist)。
- Android 正式版最低支持 Android 8.0。旧调试版用户先阅读[迁移说明](android/docs/release.md#旧版迁移到正式版)。不同签名不能直接覆盖同一个包，切勿先卸载有数据的旧版。
- 用 `Get-FileHash -Algorithm SHA256 -LiteralPath <文件路径>` 核对下载文件与可信渠道提供的摘要。摘要能发现文件变化，发布者身份还需单独核对。Android 可以用 Android SDK 的 [apksigner](https://developer.android.com/tools/apksigner) 运行 `apksigner verify --print-certs` 查看安装包签名。

Ferry 0.5.0 正式 APK 的公开签名证书 SHA-256 为

```text
5E54484A33A8D68FAEA170E38CD1C2B484171587F8E6480B609E10204B2B2205
```

这个摘要只用于核对正式 APK。自行构建的版本请使用自己的签名，并遵守[品牌许可](BRANDING.md)。

## 从独立源码目录开始

使用只含本次提交文件的全新目录。保留顶层许可文件和 `licenses/`。请不要将签名目录、旧 APK、调试数据或日常运行目录放进源码树。构建环境见 [README](README.md#从源码构建)。以下命令从仓库根目录执行，还需要 Windows 上的 PowerShell 7.2+ 和 Python 3.12，无需第三方 Python 包。

### 1. 检查依赖和桌面程序

```powershell
python -B tools/test_release.py
python -B tools/build_windows.py
python -B tools/check_desktop.py
Push-Location desktop
cargo build --locked -p rust_lib_localsend_app
Push-Location packages/localsend_isolates
flutter test --no-pub --concurrency=1
Pop-Location
Push-Location app
flutter analyze --no-pub
flutter test --no-pub --concurrency=1
Pop-Location
Pop-Location
```

请逐条检查退出状态。依赖已缓存时，可给两个 Python 构建和检查脚本添加 `--offline`，给 Cargo 命令也加 `--offline`。发布构建会检查 Dart 的版本、摘要、Git 提交和生成的 Windows 二进制文件。它为生成的插件注册文件临时使用包内路径，结束后恢复这个构建目录中的包配置。

`check_desktop.py` 先通过系统套接字做 IPv4 和 IPv6 回环收发，再运行 Rust 单元测试和选定的本机集成测试。只检查系统时用 `--probe-only`。不枚举已配对设备，不扫描子网，不启用需要真机的测试。

当系统拒绝 IPv6 回环时，默认以状态码 2 报告未完整验证。若只想继续本机其他检查，可显式使用 `--allow-blocked-ipv6`。此时只跳过依赖 IPv6 连接的注册用例，结果仍标为未验证。请在支持 IPv6 回环的环境中再跑一次默认检查。任何应用测试失败都不会被这个选项放行。

### 2. 安卓构建与签名

```powershell
Push-Location android
.\gradlew.bat :app:assembleDebug :app:assembleRelease :app:testDebugUnitTest :app:lintDebug :app:lintRelease
$keys = Read-Host '输入工程外的正式签名目录'
.\tools\release.ps1 -Action Check -KeyDirectory $keys
.\tools\release.ps1 -Action Build -KeyDirectory $keys
Pop-Location
```

正式发行使用[签名与备份说明](android/docs/release.md)中已建立的外部签名。发布者需先离线保存签名备份，避免后续无法覆盖更新。Gradle 校对发布依赖与 `licenses/android.tsv`，两个变体都会包含许可。调试 APK 只用于本机开发或由旧版签名持有人私下迁移，不随正式版公开分发。

### 3. 核对并生成文件

```powershell
$certificate = Read-Host '输入事先确认的签名证书 SHA-256，64 位十六进制'
python -B tools/package_release.py --certificate-sha256 $certificate
```

脚本检查正式包名、签名、备份策略、旧系统权限上限、资源和依赖版本，把 Windows 运行文件与原始声明、补充许可和源码索引一起打包。在 `dist/` 生成正式 APK、Windows x64 便携 ZIP 和 `SHA256SUMS.txt`。不会覆盖同名旧文件。源码包从同一提交单独归档。第三方文件及补充说明见[第三方清单](THIRD_PARTY_NOTICES.md)。

### 4. 手动验收

- 在干净的 Windows x64 环境解压并启动，确认托盘、设置和接收服务。核对升级前后的本地记录。
- 在 Android 上先验证旧版升级、导出、正式版并存和导入，再验证正式版覆盖升级。确认已有消息、收藏、图片和中转站文件可用，设备需重新核对，待发送任务未自动执行。
- 分别用 Android 12 和 13 以上系统检查主动开启热点时的授权、拒绝后的局域网回退、后台接收与通知。
- 用测试设备做两端文件和实时收发、蓝牙重连、网页分享与设备离线再上线。需要无障碍的图片辅助功能仅在用户主动启用后验收。
