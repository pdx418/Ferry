# Ferry 名称和品牌图标

Ferry 的原创代码使用 [Apache-2.0](LICENSE)。Ferry 的纸船图标及其图形变体保留权利，适用本页的有限许可。第三方标识和素材仍归各自权利人所有。

## 可以怎样使用

- 可以在介绍、评测和引用本项目时使用 Ferry 名称和原图标，准确说明来源。
- 可以在保留本说明的前提下，随本项目源码一起复制和托管原图标，包括创建分支、复刻仓库、在本机编译、运行、测试和调试。
- 对外分发自己的应用或修改版安装包时，请换用自己的应用图标和品牌。需要继续使用 Ferry 品牌图标发行时，请先取得权利人许可。
- 不得把图标单独作为素材包再发布，也不得暗示自己的版本获得 Ferry 或上游项目的官方授权、背书。

以上限制仅涉及品牌使用。可以按适用的开源许可证修改、商用和再分发代码。

## 更换图标时检查这些位置

| 位置 | 图形 |
| --- | --- |
| `android/app/src/main/res/drawable/ic_launcher_{fg,mono,background}.xml` | 安卓自适应图标 |
| `android/app/src/main/res/mipmap-*/ic_launcher.png` | 安卓各密度的启动图标 |
| `desktop/app/assets/icon/ferry_icon.svg` | 桌面图标矢量源文件 |
| `desktop/app/assets/img/logo-*.png` 和 `logo.ico` | 桌面窗口、应用和托盘图标 |
| `desktop/app/windows/runner/resources/app_icon.ico` | Windows 可执行文件图标 |
| `android/app/src/main/assets/web/download.html` | 网页内嵌的纸船图案和网站图标 |
| `desktop/packages/core/assets/web/{download,upload}.html` | 网页内嵌的纸船图案和网站图标 |

网页的 HTML、样式、交互代码和用于引用图标的配置仍按各自代码许可提供。这里的图标许可仅覆盖 Ferry 品牌图形。
