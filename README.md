<p align="center">
  <img src="ferry.png" width="80" height="80" alt="Ferry 纸船图标">
</p>

<h1 align="center">Ferry</h1>

<p align="center"><strong>在 Windows 和 Android 之间，传文件、文件夹、文字和图片。</strong></p>
<p align="center">
  <a href="#下载安装">下载安装</a> ·
  <a href="guide/README.md">图文上手</a> ·
  <a href="desktop/packages/ferry_remote/REMOTE.md">远程互传指南</a> ·
  <a href="CHANGELOG.md">更新日志</a> ·
  <a href="BUILD.md">编译教程</a> ·
  <a href="#开源与许可">开源与许可</a>
</p>

<p align="center">
  <a href="guide/pc-send.png"><img src="guide/pc-send.png" width="72%" alt="电脑选中路线和海报，右侧可选 EMQX、Cloudflare 或附近的局域网手机"></a>
  <a href="guide/phone-send.png"><img src="guide/phone-send.png" width="23.5%" alt="手机上的同一台电脑，分别显示局域网、EMQX 直连和 Cloudflare 直连"></a>
</p>

在家用局域网，身边没 Wi-Fi 时可以用蓝牙。这两种方式都不用注册账号，也不用买域名。电脑和手机相隔两地时，v0.6.0 新增的**远程互传**可以通过你自己的服务尝试直连。

**同一台电脑为什么出现三次？** 每一行都对应一条可以选择的连接。图中手机既能在局域网发现电脑，也分别绑定了 EMQX 和 Cloudflare。只用一条远程线路就只配对一次，两条都想用就分别配对。点图可看大图。

## 下载安装

在 [Releases](https://github.com/pdx418/Ferry/releases) 打开 **v0.6.0**，展开 **Assets**。建议电脑和手机一起升级。

| 设备 | 下载 | 第一次安装 | 已有正式版 |
| --- | --- | --- | --- |
| Windows x64 | [Windows 便携包](https://github.com/pdx418/Ferry/releases/download/v0.6.0/Ferry-0.6.0-Windows-x64.zip) | 解压整个文件夹，双击 `Ferry.exe` | 等收发结束，从托盘退出。把解压后的程序文件放回原目录，保留原配置、数据和接收目录 |
| Android 8.0 及以上 | [Android 安装包](https://github.com/pdx418/Ferry/releases/download/v0.6.0/Ferry-0.6.0-Android.apk) | 在手机上打开 APK，按提示安装 | 用同签名的正式包覆盖安装，无需卸载或清除数据 |

Windows 版尚未进行代码签名。可下载 [SHA256SUMS.txt](https://github.com/pdx418/Ferry/releases/download/v0.6.0/SHA256SUMS.txt) [核对安装包和源码](guide/README.md#核对安装包)。从旧 Android 调试版升级，请先看[加密迁移步骤](android/docs/release.md#旧版迁移到正式版)，确认导入成功前保留旧版。

## 第一次传文件

1. 两端接入可以互访的同一网络，打开 Ferry，确认接收端正在接收。
2. 电脑点「发送」，手机点「传文件」。选好文件后，点对方名称旁标有「局域网」的那一行。
3. 核对文件和接收方。如果对方看到接收弹窗，确认来源后点接收。传完可在「接收历史」查看。

搜不到设备时，可点「+ IP」填对方现在显示的地址。如果校园网或访客网络限制设备互访，手动输入也可能失败。两台设备在身边时可试[蓝牙传输](guide/README.md#用蓝牙传文件)。

## 两台设备不在同一个网络

> **远程互传仍在实验中。** 两端在线只表示能交换连接信息。校园网、移动网络、多层路由或部分代理环境可能让直连多次失败。可以保留任务，换网重试，或按所选线路的规则允许加密中转。

| 选择 | 需要准备什么 | 直连失败时 |
| --- | --- | --- |
| [国内线路 · EMQX](desktop/packages/ferry_remote/REMOTE.md#国内线路) | 两端接入同一个 EMQX 中国站部署 | 文件中转默认关闭。双方开启后，发送方仍须单独同意这一笔 |
| [国外线路 · Cloudflare](desktop/packages/ferry_remote/REMOTE.md#国外线路) | 首台设备部署，其他设备接受邀请。支持 `workers.dev` 和自有域名 | 按双方中转设置和本次授权处理。还支持远程网页取件 |
| [个人自建](desktop/packages/ferry_remote/REMOTE.md#个人自建) | 已运行的兼容 Ferry 服务，可通过个人服务器或域名与 Tunnel 接入 | 取决于服务能力、授权和额度。与 Cloudflare 共用一个服务位置 |

**设置里有三个分工不同的入口。** 「远程互传」配置服务，「绑定设备」负责配对、备注和移除，「线路用量与限制」管理中转和额度。已经绑定国内线路，可以直接在「绑定设备 → 国外线路设备」加入另一条线路。两组可同时保留。

<p align="center">
  <a href="guide/pc-bindings.png"><img src="guide/pc-bindings.png" width="860" alt="电脑绑定设备页，国内线路设备和国外线路设备并列，分别有一条已绑定记录"></a>
</p>

**费用怎么估算？** EMQX 默认每月 **250 MB**，本机估算消息上下行。经它中转 100 MB 的文件，约需 200 MB，另有协议等开销。Cloudflare 新服务默认每月 **5 GB**，由整套服务共享，已有服务保留原上限。直连文件不占中转额度。服务商还可能统计连接、请求和其他用量，费用以自己的控制台为准。

[跟图完成两条线路的配对](desktop/packages/ferry_remote/REMOTE.md) · [查看用量示例](desktop/packages/ferry_remote/REMOTE.md#月度用量) · [排查远程连接](desktop/packages/ferry_remote/REMOTE.md#连接排查)

## 特色功能演示

### 在电脑上截完图，按一次快捷键

复制截图，按 <kbd>Ctrl</kbd> + <kbd>Alt</kbd> + <kbd>F</kbd>，预览后选择手机，再点「确认发送」。动图停在确认前，点图可查看静态大图。

<p align="center">
  <a href="guide/pc-confirm.png"><img src="guide/quick-send.gif" width="780" alt="快捷发送从打开预览到选中手机，确认发送按钮亮起"></a>
</p>

### 把分散在几个应用里的文件一起发走

在手机上把路线 PDF、海报和装备表分别分享到 Ferry。打开「中转站」，点「一键带入待发列表」，核对后再选电脑发送。这里暂存的是本机文件，和远程加密中转分开。

<p align="center">
  <a href="guide/phone-staging.png"><img src="guide/phone-staging.png" width="35%" alt="中转站里汇集了五项骑行资料"></a>
  <a href="guide/phone-ready.png"><img src="guide/phone-ready.png" width="35%" alt="五项资料已选中，等待选电脑发送"></a>
</p>

### 在「实时」里找回图片和集合时间

手机发装备清单，电脑回传海报和集合地点。文字、配文、文件名和设备名都能搜索。给重要消息加星，清空普通记录时仍会保留。

<p align="center">
  <a href="guide/pc-realtime.png"><img src="guide/pc-realtime.png" width="72%" alt="电脑上的骑行清单、路线海报和加星的集合时间"></a>
  <a href="guide/phone-realtime.png"><img src="guide/phone-realtime.png" width="23.5%" alt="手机收到同一张路线海报和集合时间"></a>
</p>

| 还想做什么 | 从哪里开始 |
| --- | --- |
| 对方暂时离线 | [先放进待发送](guide/README.md#电脑还没开机)，默认等设备上线后提醒 |
| 给没装 Ferry 的人发文件 | [网页链接分享](guide/README.md#让对方用浏览器取件)，在附近用局域网，异地可设链接有效期和取件码 |
| 只对信任的设备省去确认 | [分开设置直接发送和自动接收](guide/README.md#设置确认和接收历史)，可按四种通道独立控制 |
| 把图片用在微信或 QQ | [Android 图片辅助](guide/README.md#在手机上继续用图片)，按需开启。QQ 拖图松手时可能直接发送 |

## 从源码构建

[下载 v0.6.0 双端源码](https://github.com/pdx418/Ferry/releases/download/v0.6.0/Ferry-0.6.0-source.zip) · [编译教程](BUILD.md) · [本地发行检查](RELEASE.md)

| 入口 | 技术 |
| --- | --- |
| [Android 客户端](android/app/src/main/) | Kotlin、Jetpack Compose |
| [Windows 客户端](desktop/app/lib/) | Flutter、Dart、Rust |
| [共享远程传输库](desktop/packages/ferry_remote/) | Rust、WebRTC、消息协商与断点恢复 |
| [私人服务和浏览器取件页](desktop/packages/ferry_remote/cloud/) | Cloudflare Workers、Durable Objects、WebSocket |

## 开源与许可

Ferry 独立维护。Windows 端基于 [LocalSend 1.18.2](https://github.com/localsend/localsend/tree/v1.18.2) 修改，Android 端使用原生 Kotlin 和 Jetpack Compose，网页分享复用了改写后的 LocalSend 模板。

- **代码**　Ferry 原创代码使用 [Apache License 2.0](LICENSE)，允许按条款使用、修改、商用和再分发。分发时请附带许可证，保留适用的[署名与声明](NOTICE)，并标明修改过的文件。
- **第三方组件**　上游代码、依赖、字体和图标各自遵循对应许可。详见[许可与致谢](THIRD_PARTY.md)和[第三方来源清单](THIRD_PARTY_NOTICES.md)。
- **品牌**　纸船图标的使用范围见[品牌说明](BRANDING.md)。可以保留说明进行复刻和本地构建。对外发布自己的版本时，请更换图标与品牌，或先取得授权。

欢迎在 [Issues](https://github.com/pdx418/Ferry/issues) 反馈问题。请写明两端版本、选了哪条线路、复现步骤和任务显示的实际通道。发图前请遮住设备名、地址、路径、消息、二维码、邀请码、完整取件链接与凭据。请勿提交设备身份或本地配置。

---

截图和动图来自 Ferry v0.6.0（构建 27）的实际界面。设备、用量、消息和文件均为演示数据，地址已用示例域名或星号代替。
