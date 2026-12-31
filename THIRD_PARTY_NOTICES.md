# 第三方来源与许可

本清单对应 Ferry 0.6.0 的 Android 和 Windows 源码。Ferry 的原创代码按 [Apache-2.0](LICENSE) 提供，[品牌图标](BRANDING.md) 单独授权。原作者声明见 [NOTICE](NOTICE)。清单记录核对依据，完整条款以对应版本的许可原文为准。

## 仓库中直接包含的内容

| 材料 | 来源和许可 | Ferry 做过的修改 |
| --- | --- | --- |
| Windows 应用、Rust 核心、Flutter 桥接、测试和翻译 | [LocalSend v1.18.2](https://github.com/localsend/localsend/tree/v1.18.2)，上游提交 `af0416be50770a97760f7070684bc667b759a15c`，保留 [上游 Apache-2.0](desktop/LICENSE) | 选取 Windows 所需的工作区，调整界面、设备发现、传输、蓝牙、实时消息、资源和构建。变更处有文件级说明，替换的图标在 NOTICE 逐项列出。 |
| 两端的分享网页 | [LocalSend 网页模板](https://github.com/localsend/localsend/tree/v1.18.2/packages/core/assets/web)，Apache-2.0 | 适配 Ferry 的页面、交互和品牌标识。Android 复用下载和错误页，桌面端还包含上传页。 |
| typed_isolates | Tien Do Nam，[Apache-2.0](desktop/packages/typed_isolates/LICENSE) | 随上游工作区保留。 |
| Cargokit 构建工具 | Matej Knopp，[原文保留 MIT 和 Apache-2.0](desktop/packages/localsend_isolates/rust_builder/cargokit/LICENSE) | 为 Windows 构建脚本增加离线选项。 |
| Gradle Wrapper 8.14.3 | [Gradle 许可](https://github.com/gradle/gradle/blob/v8.14.3/LICENSE)，JAR 内含 `META-INF/LICENSE` | 保留启动脚本及 JAR，指定官方分发地址和校验值。 |

Gradle Wrapper JAR 的 SHA-256 为 `7d3a4ac4de1c32b59bc6a4eb8ecb8e612ccd0cf1ae1e99f66902da64df296172`。分发包的校验值写在 [gradle-wrapper.properties](android/gradle/wrapper/gradle-wrapper.properties)，两项均可对照 [Gradle 发布校验表](https://gradle.org/release-checksums/)。

## 构建时解析的依赖

下表按各自构建范围计数。同一组件可能出现在多个范围，锁文件也会包含测试、生成器或其他平台所用的包。表中数字不能直接相加当作安装包里的组件数。

| 核对范围 | 条目 | 依据 |
| --- | ---: | --- |
| [Android 发布运行时](licenses/android.tsv) | 78 | Gradle `releaseRuntimeClasspath` 的实际 AAR/JAR。48 项查包内许可，28 项查 POM，2 项查父 POM。均查到 Apache-2.0。 |
| [Android 原生库的 Rust 依赖](licenses/rust-android.tsv) | 221 | 对 [ferry_remote](desktop/packages/ferry_remote) 分别解析 arm64-v8a、armeabi-v7a 和 x86_64 的普通依赖，分别为 221、219、221 项。合并同名同版本的包，排除构建工具、过程宏和测试依赖。 |
| [Flutter 工作区的外部包](licenses/dart.tsv) | 256 | [pubspec.lock](desktop/pubspec.lock) 中 253 个托管包和 3 个固定提交的 Git 包，逐项看包内许可。另有 5 项 SDK 和 1 项本地路径引用。 |
| [Windows 构建使用的 Rust 外部包](licenses/rust-windows.tsv) | 306 | 从 [Cargo.lock](desktop/Cargo.lock) 和 `cargo metadata --filter-platform x86_64-pc-windows-msvc` 取版本及许可。保留声明中的组合关系。`allo-isolate` 依据包内 LICENSE。 |
| [Cargokit 本次构建用的 Dart 包](licenses/cargokit-build.tsv) | 24 | Windows 构建生成的 `build_tool_runner` 实际解析结果。与 Cargokit 自身开发、测试用的锁文件范围不同。 |

二维码功能使用以下版本，链接指向对应的源码包。

- Android 使用 [ZXing Core 3.5.3](https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3-sources.jar) 和 [JourneyApps ZXing Android Embedded 4.3.0](https://repo.maven.apache.org/maven2/com/journeyapps/zxing-android-embedded/4.3.0/zxing-android-embedded-4.3.0-sources.jar)。两者均采用 Apache-2.0，许可依据见 [Android 清单](licenses/android.tsv)。
- Windows 使用 [zxing2 0.2.4](https://pub.dev/api/archives/zxing2-0.2.4.tar.gz) 和 [charcode 1.4.0](https://pub.dev/api/archives/charcode-1.4.0.tar.gz)。两者均采用 BSD-3-Clause，保留各自许可和署名。

Android 的直接测试依赖包括 [JUnit 4.13.2](https://github.com/junit-team/junit4/blob/r4.13.2/LICENSE-junit.txt)（EPL-1.0）、[Robolectric 4.16](https://repo.maven.apache.org/maven2/org/robolectric/robolectric/4.16/robolectric-4.16.pom)（MIT）和 [AndroidX Test Core 1.6.1](https://dl.google.com/dl/android/maven2/androidx/test/core/1.6.1/core-1.6.1.pom)（Apache-2.0）。它们未计入发布运行时。Flutter 框架的原许可见 [Flutter 3.41.9](https://github.com/flutter/flutter/blob/3.41.9/LICENSE)，引擎还包含各自授权的组件。

## 在安装包中查找许可

Android 构建将根目录的 `LICENSE`、`NOTICE`、`BRANDING.md`、本说明、`android.tsv`、`rust-android.tsv`、[组件索引](licenses/android/COMPONENTS.tsv)和[许可正文](licenses/android/LICENSE-TEXTS.txt)放在 APK 的 `assets/ferry-licenses/`。同一目录还保留 Android 源码自带的 [SCANNER-LICENSE.txt](android/app/src/main/assets/ferry-licenses/SCANNER-LICENSE.txt) 和 [SCANNER-NOTICE.txt](android/app/src/main/assets/ferry-licenses/SCANNER-NOTICE.txt)。索引中每项的末列对应正文中的 SHA-256 标记。Rust 组件的来源列可直接获取对应版本的源码包，校验值见 [Cargo.lock](desktop/Cargo.lock)。

Gradle 核对发布运行时的 AAR/JAR。发行脚本按三个目标分别运行 `cargo tree --locked --offline -p ferry_remote --edges normal,no-proc-macro`，结合 `cargo metadata` 复核许可，逐字节比对 APK 内的十份许可文件，并检查三个架构的原生库。依赖已缓存时，从仓库根目录运行 `python -B tools/release_notices.py --android` 可单独检查。升级依赖后先核对清单和许可，再用 `--write-android` 更新索引和正文，检查差异后重建 APK。

Windows 便携包保留 Flutter 的 `data/flutter_assets/NOTICES.Z`。在 `licenses/COMPONENTS.tsv` 里按组件名查找文本编号，再到 `licenses/LICENSE-TEXTS.txt` 查对应原文。相同条款只存一份，各组件、署名和出处分别列出。`licenses/MPL-SOURCES.txt` 提供未修改的 MPL 包的对应版本源码链接。清单也包含构建工具和其他平台的锁定依赖。

部分 Rust 包内没有独立存放项目许可。两个 Flutter Rust Bridge 组件采用同一项目同一版本随 Dart 包提供的 MIT 原文。[mqttbytes 0.6.0](https://crates.io/crates/mqttbytes/0.6.0) 用于 EMQX 线路的 MQTT 报文编解码，按包内 Cargo.toml 的声明随附 Apache-2.0 正文。对于清单里可选用 Apache-2.0、且没有附带项目许可原文的 `asn1-rs-impl`、`dart-sys`、`jni`、`rustls-platform-verifier-android`、`webrtc` 和 `yasna`，打包时选用 Apache-2.0，另保留包中附带的第三方声明。

## 对外分发二进制文件前

本仓库提供源码。制作安装包、便携包或镜像时，请使用要发行的那次构建复核随包文件，并准备完整的第三方声明。

1. 保留适用的版权、许可、NOTICE 和修改说明。重新分发时请核对 [Apache-2.0 第 4 节](https://www.apache.org/licenses/LICENSE-2.0#redistribution)。保留 Flutter 的 `NOTICES.Z` 并核对 Android、Rust 和原生插件的声明。只读 Flutter 的许可页会漏掉部分随包素材。
2. Dart 依赖里有 11 个包声明 MPL-2.0，其中包括 Yaru 系列。若分发含受其约束代码的可执行文件，请提供对应版本及修改部分的源码获取方式，保留许可与声明。适用范围见 [MPL-2.0 第 3 节](https://www.mozilla.org/en-US/MPL/2.0/#responsibilities)。`archive` 和 `image` 还带有 `LICENSE-other.md`，其中不同代码片段各有条款。
3. Windows 构建中实际出现了下表的资源。下面单列出包级声明没有完整说明的部分。制作发行包时需随附相应的原文、来源、署名及适用的变更说明。

| 随包资源 | 核对依据 |
| --- | --- |
| `yaru_icons.otf` | [Yaru 10.2.0](https://pub.dev/packages/yaru/versions/10.2.0) 的图标许可见 `assets/LICENSE.CCBYSA`，按 [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/) 处理并留意单项例外。主题代码另用 MPL-2.0。 |
| Ubuntu 字体和 Ubuntu Mono 字体 | Canonical Ltd.，Yaru 包内 `assets/fonts/copyright.txt`、`LICENCE.txt`、`UFL.txt` 和 `TRADEMARKS.txt`。参见 [Ubuntu Font Licence 1.0](https://canonical.com/legal/font-licence)。 |
| `MaterialIcons-Regular.otf` | 这次使用的 Flutter SDK 内 `bin/cache/artifacts/material_fonts/materialicons_license.txt` 为 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。核对与该字体配套的原文。 |
| `wakelock_plus` 的 `no_sleep.js` | 文件头注明基于 Rich Tibbett 的 NoSleep.js 0.12.0，使用 [MIT](https://github.com/richtr/NoSleep.js/blob/master/LICENSE)。保留脚本声明及 MIT 原文。 |

升级依赖或换构建平台后，上述版本、数量和随包资源都可能变化。构建工具的独立开发环境、系统组件和未选平台的完整依赖树不在本表范围内。
