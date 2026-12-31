# 从源码编译 Ferry

[返回首页](README.md) · [Android](#android) · [Windows x64](#windows-x64) · [测试与排查](#测试与排查)

只想使用 Ferry，可以直接下载 [Windows 便携包或 Android APK](https://github.com/pdx418/Ferry/releases/latest)。以下步骤供希望阅读、修改或自行构建程序的人使用。命令以 Windows x64 和 PowerShell 为例。

## 先选一份源码

**重建 v0.6.0（构建 27）**　推荐在 [v0.6.0 版本页](https://github.com/pdx418/Ferry/releases/tag/v0.6.0) 下载 [Ferry-0.6.0-source.zip](https://github.com/pdx418/Ferry/releases/download/v0.6.0/Ferry-0.6.0-source.zip) 和 [SHA256SUMS.txt](https://github.com/pdx418/Ferry/releases/download/v0.6.0/SHA256SUMS.txt)。下面的命令只匹配这个专用源码包，在两份文件所在目录运行。请使用新的解压目录。

```powershell
$file = 'Ferry-0.6.0-source.zip'
$lines = @(Get-Content -LiteralPath .\SHA256SUMS.txt -ErrorAction Stop |
    Where-Object { $_ -cmatch '^[0-9a-fA-F]{64}  Ferry-0\.6\.0-source\.zip$' })
if ($lines.Count -ne 1) { throw '找不到唯一的 v0.6.0 源码包校验记录' }
$expected = $lines[0].Substring(0, 64)
if ((Get-FileHash -Algorithm SHA256 -LiteralPath $file -ErrorAction Stop).Hash -ne $expected) {
    throw '源码包校验失败，请重新下载并核对文件名。'
}
Expand-Archive -LiteralPath $file -DestinationPath .\ferry-src -ErrorAction Stop
Set-Location -LiteralPath .\ferry-src\Ferry-0.6.0
```

**查阅旧版**　重建 v0.5.0 请下载 [Ferry-0.5.0-source.zip](https://github.com/pdx418/Ferry/releases/download/v0.5.0/Ferry-0.5.0-source.zip)。旧标签创建时间早于源码公开时间，GitHub 自动生成的两个 v0.5.0 源码归档只含当时的发布资料。

**跟进最新代码**　也可以在准备放项目的目录执行以下命令。

```powershell
git clone https://github.com/pdx418/Ferry.git
Set-Location Ferry
```

下文每组命令都从源码根目录开始。首次构建需联网获取依赖。请保留根目录的 `LICENSE`、`NOTICE`、`BRANDING.md`、`THIRD_PARTY_NOTICES.md` 和 `licenses/`。Android 构建会检查并打包这些文件。请完整保留 `android/` 和 `desktop/` 两个同级目录。Android 构建会直接使用 `desktop/packages/ferry_remote/` 的 Rust 代码，无需安装 Flutter。

## Android

| 准备项 | 本版使用的版本 |
| --- | --- |
| Java 和安卓工具 | JDK 17、Android SDK Platform 36、Build Tools 36.0.0、NDK 29.0.14206865 |
| 构建插件 | Gradle Wrapper 8.14.3、Android Gradle Plugin 8.13.2、Kotlin 2.2.21 |
| 共享传输库 | Rust 1.97.1、Cargo、三个 Android 目标。Windows 主机需有 MSVC 链接器和 Windows SDK |

设置当前终端的 `JAVA_HOME` 和 `ANDROID_HOME`，确认能运行 `rustup`、`cargo` 和 `git`。在 Android SDK Manager 的 NDK（Side by side）中安装指定版本。初次编译先为 Rust 1.97.1 添加三个目标，默认构建 `arm64-v8a`、`armeabi-v7a` 和 `x86_64`。

```powershell
rustup target add --toolchain 1.97.1 aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
Push-Location android
.\gradlew.bat :app:assembleDebug
Pop-Location
```

编译结果在 `android/app/build/outputs/apk/debug/app-debug.apk`。调试版包名为 `com.lsdlite`。如果手机已有其他签名的同名应用，请先保留数据，避免卸载引起记录丢失。

核对单元测试、静态检查和未签名正式构建时运行下面一组命令。单元测试无需连接手机。

```powershell
Push-Location android
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleRelease
Pop-Location
```

正式版包名为 `com.lsdlite.ferry`，产物在 `android/app/build/outputs/apk/release/app-release-unsigned.apk`。安装前需要自行签名。仓库不提供官方签名私钥，自签名包无法覆盖同包名的官方版本。参见[签名、备份和旧版迁移](android/docs/release.md)。

## Windows x64

| 准备项 | 本版构建环境 |
| --- | --- |
| 桌面界面 | Flutter 3.41.9，包含 Dart 3.11.5 |
| 传输核心 | Rust 1.97.1，MSVC 工具链，包含 Cargo |
| Windows 编译工具 | Visual Studio 2022 的「使用 C++ 的桌面开发」工作负载，含 Windows SDK 和 CMake |
| 构建脚本 | Git、Python 3.12 和 PowerShell 7.2 以上。脚本只使用 Python 标准库 |

用 `flutter doctor -v` 检查 Windows 桌面开发环境。确保终端能找到 `flutter`、`git`、`rustc`、`cargo` 和 `python`，并且 Windows 允许 Flutter 为插件建立符号链接。

```powershell
python -B tools/test_release.py
python -B tools/build_windows.py
```

脚本自动解析 Flutter 依赖，校验版本和摘要，并构建应用及 Rust 动态库。看到 `Windows release build passed local path checks.` 后，可从 `desktop/app/build/windows/x64/runner/Release/` 启动 `Ferry.exe`。要移动程序，请一起复制 DLL、`data` 和同目录其他文件。

## 测试与排查

完成 Windows 构建后，先构建调试用的 Rust 动态库，再运行两组 Flutter 测试。请逐条确认命令成功。

```powershell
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

| 遇到的情况 | 怎么处理 |
| --- | --- |
| 解压后找不到工程 | 检查根目录是否同时有 `android/`、`desktop/` 和 `tools/`。旧版 v0.5.0 请使用本页上方的专用源码包。 |
| Android 找不到 SDK | 核对 `ANDROID_HOME`、已安装的平台和 Build Tools。机器专用的 `local.properties` 不随源码分发。 |
| Android 找不到 NDK 或 Rust 目标 | 核对 `ndk/29.0.14206865` 是否存在。在 `desktop/` 中运行 `rustup target list --installed`，核对上文三个目标是否装在 1.97.1 工具链中。 |
| Flutter 测试找不到动态库 | 先在 `desktop/` 运行上面的 Cargo 命令。测试默认从 `desktop/target/debug/` 加载库。 |
| 已缓存依赖，希望离线构建 | Android 的 Gradle 命令可加 `--offline`，同时要求 Cargo 本地缓存齐全。Windows 运行 `python -B tools/build_windows.py --offline`。缺少缓存时需要先联网构建一次。 |
| 本机不支持 IPv6 回环 | `python -B tools/check_desktop.py --probe-only` 可以单独检查系统。加 `--allow-blocked-ipv6` 继续运行其他测试时，IPv6 注册仍需另行验证。 |

## 准备分发

双端远程互传还包含共享库、临时链接、私人服务和浏览器取件测试。请核对[发行检查](RELEASE.md)、[第三方依赖与许可](THIRD_PARTY_NOTICES.md)及[品牌使用范围](BRANDING.md)。自行构建的包可能因签名、时间戳和本机构建环境而与官方下载包的摘要不同。
