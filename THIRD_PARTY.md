# 许可与致谢

感谢 [LocalSend](https://github.com/localsend/localsend) 及各组件的维护者。Ferry 独立维护，由 Ferry Contributors 负责本发行版本。

## 项目来源

Ferry 的 Windows 端基于 LocalSend 1.18.2 修改，涉及界面、设备发现、传输核心、Flutter 与 Rust 桥接、网页分享、翻译、图标和构建配置。Android 端使用 Kotlin 和 Jetpack Compose，网页分享功能包含改写后的 LocalSend 网页模板。

- LocalSend、typed_isolates 由 Tien Do Nam 及贡献者开发，使用 [Apache License 2.0](Apache-2.0.txt)。
- Cargokit 由 Matej Knopp 及贡献者开发。原有 MIT 和 Apache-2.0 许可声明随相关材料保留。
- Ferry 原创代码使用 [Apache-2.0](LICENSE)。[Android 源码](android/) 和 [Windows 源码](desktop/) 均可按[编译教程](BUILD.md)构建。第三方材料遵循各自许可。

再分发前，请核对 [NOTICE](NOTICE) 和[第三方来源与许可](THIRD_PARTY_NOTICES.md)。保留适用的版权与署名声明，在修改的文件中注明改动。依赖的版本和许可记录在 [licenses/](licenses/)。

## 在哪里查阅完整声明

| 下载包 | 许可文件位置 |
| --- | --- |
| Windows | 解压根目录的 `LICENSE`、`NOTICE`、`THIRD_PARTY_NOTICES.md` 和 `BRANDING.md`。组件、字体和图标的声明索引位于 `licenses/COMPONENTS.tsv`，按编号可在 `licenses/LICENSE-TEXTS.txt` 查阅原文。Flutter 自带声明保存在 `data/flutter_assets/NOTICES.Z`。 |
| Android | APK 内的 `assets/ferry-licenses/` 包含许可原文、署名、品牌说明和安卓运行时依赖清单。可使用压缩文件查看工具打开 APK 查看。 |

Windows 包涉及的未修改 MPL-2.0 组件有单独的[对应版本源码下载清单](MPL-SOURCES.txt)，包括构建时用到的包。各组件的源码受 [Mozilla Public License 2.0](https://www.mozilla.org/MPL/2.0/) 约束。相同清单也随 Windows 版提供。

## Ferry 品牌

Ferry 纸船图标及其变体保留权利。介绍、评测和引用 Ferry 时可以使用原图标并注明来源。发行自己的应用或修改版时请更换品牌与图标。如需沿用 Ferry 品牌图标发行，请先取得许可。完整说明见 [BRANDING.md](BRANDING.md)。

[返回 Ferry 首页](README.md)
