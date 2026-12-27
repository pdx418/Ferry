<p align="center">
  <img src="ferry.png" width="80" height="80" alt="Ferry 纸船图标">
</p>

<h1 align="center">Ferry</h1>

<p align="center"><strong>电脑截张图，手机接着用。手机攒几份文件，一起发回电脑。</strong></p>

<p align="center">
  <a href="#下载安装">下载安装</a> ·
  <a href="#特色功能演示">特色功能演示</a> ·
  <a href="guide/README.md">图文教程</a> ·
  <a href="BUILD.md">编译教程</a> ·
  <a href="CHANGELOG.md">更新日志</a> ·
  <a href="#开源与许可">开源与许可</a>
</p>

<p align="center">
  <a href="guide/pc-realtime.png"><img src="guide/pc-realtime.png" width="71%" alt="Windows 实时页，收到手机的装备清单，发出骑行海报和集合地点"></a>
  <a href="guide/phone-realtime.png"><img src="guide/phone-realtime.png" width="24%" alt="Android 实时页，手机收到同一张海报和集合地点"></a>
</p>

Ferry 在 Windows 电脑和 Android 手机之间互传文件、文件夹、文字和图片。比如筹备一次周末骑行，手机发来装备清单，电脑回传海报。出门前搜「集合」，就能找回时间和地点。

## 下载安装

打开 [Releases](https://github.com/pdx418/Ferry/releases)，在版本下方展开 **Assets**，按设备选择安装包。

| 设备 | 选择文件 | 安装方法 |
| --- | --- | --- |
| Windows x64 | `Windows-x64.zip` 结尾的便携包 | 完整解压，双击 `Ferry.exe`。 |
| Android 8.0 及以上 | `Android.apk` 结尾的正式包 | 在手机上打开 APK，按提示安装。 |

Windows 版尚未进行代码签名。可用同一版本的 `SHA256SUMS.txt` 核对这两个安装包。想自己编译，请看[获取源码与构建步骤](BUILD.md)。

**第一次传文件**　两端连入同一个局域网，打开 Ferry，开启接收。选好文件，在附近设备中核对接收方后点「发送」。对方如收到确认提示，检查来源后点接收。

<details>
<summary>搜不到设备或连接失败时怎么办？</summary>

- **搜不到设备**　确认对方正在接收。点「+ IP」，输入对方 Ferry 当前显示的地址。图里的星号仅用于保护隐私。
- **能搜到却发不出去**　先核对地址。校园网或访客网络可能限制设备互访，手动输入地址也会失败。两台设备在身边时，可在系统里配对蓝牙，再从 Ferry 的蓝牙通道发送。

</details>

## 特色功能演示

### 在电脑上截完图，按一次快捷键

把截图复制到剪贴板，按 <kbd>Ctrl</kbd> + <kbd>Alt</kbd> + <kbd>F</kbd>。看预览、选手机，再点「确认发送」。想给图加一句说明，也可以在「实时」输入框右键粘贴，或按 <kbd>Ctrl</kbd> + <kbd>V</kbd>。

<p align="center">
  <a href="guide/pc-confirm.png"><img src="guide/quick-send.gif" width="780" alt="快捷发送演示。先预览剪贴板截图，选中手机后确认，图片出现在实时记录里"></a>
</p>

### 把分散在几个应用里的文件一起发走

把路线 PDF、海报和装备表分别分享到 Ferry。打开「中转站」，点「一键带入待发列表」。核对选中的文件，再选电脑发送。电脑还没开机，也可以先加入「待发送」。

<p align="center">
  <a href="guide/phone-staging.png"><img src="guide/phone-staging.png" width="31%" alt="第一步，在中转站汇集五项资料"></a>
  <a href="guide/phone-ready.png"><img src="guide/phone-ready.png" width="31%" alt="第二步，带入待发列表，选电脑发送"></a>
  <a href="guide/phone-send.png"><img src="guide/phone-send.png" width="31%" alt="附近电脑列表展示蓝牙、Wi-Fi 和离线常用设备"></a>
</p>

### 设备重新上线后，自己决定什么时候发

默认等原设备上线后提醒你确认。也能为指定设备单独开启自动发送。遇到传输中断，点「重试全部失败项」重新发送该任务里失败的文件。

<details>
<summary>查看待发送和批量重试界面</summary>

![电脑端的待发送和失败项重试](guide/pc-outbox.png)

</details>

### 用过的内容，过几天也能找回来

「实时」可以搜索文字、配文、文件名或设备名。给常用消息加星后，清空普通记录时仍会保留它们。[查看手机深色界面](guide/phone-night.png)

| 你还可以 | 怎么做 |
| --- | --- |
| 在校园网里换条通道 | 两端无法通过局域网互访时，系统蓝牙配对后，在 Ferry 中连接蓝牙通道。 |
| 给没装 Ferry 的人发文件 | 开启「网页链接分享」，让对方在能访问该地址的网络里用浏览器下载，用完关闭分享。 |
| 把收到的图片用在聊天里 | Android 13 及以上可选用微信「贴上」和 QQ 拖图。**QQ 松手时可能直接发送，请先核对会话。** |

<details>
<summary>微信「贴上」和 QQ 拖图怎么用？</summary>

在手机上按需开启「Ferry 微信贴上与 QQ 拖图」无障碍服务。普通传文件无需开启。手动复制「实时」里的图片后，两分钟内可以用一次。

- **微信**　打开目标会话，点输入框，再点「贴上」。
- **QQ**　先确认聊天对象，再把浮窗小图拖到消息区。松手时可能直接发送。

效果会随手机系统、微信和 QQ 版本变化。

</details>

## 从源码构建

| 客户端 | 代码入口 | 主要工具 |
| --- | --- | --- |
| Android | [手机应用](android/app/src/main/) · [单元测试](android/app/src/test/) | Kotlin、Jetpack Compose、JDK 17、Android SDK 36 |
| Windows x64 | [桌面界面](desktop/app/lib/) · [传输核心](desktop/packages/core/) · [Flutter 与 Rust 桥接](desktop/packages/localsend_isolates/) | Flutter 3.41.9、Rust 1.97.1、Visual Studio 2022 |

[编译教程](BUILD.md)包括环境准备、双端命令、输出位置和常见问题。只编译一端也请保留仓库根目录的许可文件和 `licenses/`。

**获取 v0.5.0 对应源码**　[下载双端源码 ZIP](https://github.com/pdx418/Ferry/releases/download/v0.5.0/Ferry-0.5.0-source.zip)。该版本先发布安装包，随后公开源码，因此 GitHub 在旧标签下自动生成的两个 **Source code** 归档只含当时的介绍和演示资料。最新代码可直接从本仓库的 `main` 分支获取。

## 开源与许可

Ferry 独立维护。Windows 端基于 [LocalSend 1.18.2](https://github.com/localsend/localsend/tree/v1.18.2) 修改，Android 端使用原生 Kotlin 和 Jetpack Compose，网页分享复用了改写后的 LocalSend 模板。

- **代码**　Ferry 原创代码使用 [Apache License 2.0](LICENSE)，允许按条款使用、修改、商用和再分发。分发时请附带许可证，保留适用的[署名与声明](NOTICE)，并标明修改过的文件。
- **第三方组件**　上游代码、依赖、字体和图标各自遵循对应许可。详见[许可与致谢](THIRD_PARTY.md)和[第三方来源清单](THIRD_PARTY_NOTICES.md)。
- **品牌**　纸船图标的使用范围见[品牌说明](BRANDING.md)。可以保留说明进行复刻和本地构建。对外发布自己的版本时，请更换图标与品牌，或先取得授权。

欢迎通过 [Issues](https://github.com/pdx418/Ferry/issues) 反馈问题。请写明平台、版本、连接方式、复现步骤和实际结果。贴图或日志前，请遮盖地址、设备名、文件路径和消息内容。提交代码时请附上验证步骤，不要提交签名密钥、设备身份或本地配置。

---

截图和动图用 Ferry v0.5.0 实际界面演示。设备名、文件和消息均为示例，IP 已遮挡。
