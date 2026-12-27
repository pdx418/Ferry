<p align="center">
  <img src="ferry.png" width="80" height="80" alt="Ferry 纸船图标">
</p>

<h1 align="center">Ferry</h1>

<p align="center"><strong>电脑截张图，手机接着用。手机攒几份文件，一起发回电脑。</strong></p>

<p align="center">
  <a href="#下载安装">下载安装</a> ·
  <a href="#特色功能演示">特色功能演示</a> ·
  <a href="guide/README.md">图文教程</a> ·
  <a href="CHANGELOG.md">更新日志</a> ·
  <a href="THIRD_PARTY.md">许可与致谢</a>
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

Windows 版尚未进行代码签名。可用同一版本的 `SHA256SUMS.txt` 核对下载文件。GitHub 自动生成的 **Source code** 归档只含介绍和图文资料。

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

---

截图和动图用 Ferry v0.5.0 实际界面演示。设备名、文件和消息均为示例，IP 已遮挡。

Ferry 独立维护，Windows 端基于 [LocalSend](https://github.com/localsend/localsend) 修改。本仓库提供应用介绍、使用教程与版本下载，应用源码暂未公开。
