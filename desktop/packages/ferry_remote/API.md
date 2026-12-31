# Ferry 0.6 远程引擎接口

Android 通过 com.lsdlite.remote.FerryNative.call(ByteArray) 传入和接收 UTF-8 JSON，Windows 由 rust_lib_localsend_app.dll 的 ferry_remote_call(const char*) 返回 UTF-8 字符串指针，ferry_remote_free(char*) 释放返回值。在后台线程调用，不记录请求、完整快照和返回值。每个应用进程一个实例。所有时间为 Unix 毫秒，容量为字节，ID 及原始密钥统一 base64url 无填充。以 op 指定命令。成功均返回 {"ok":true,"data":...}，无结果时 data 为 null。失败均返回 {"ok":false,"error":"可显示的中文消息"}。未知字段应忽略。

## 初始化、部署与配对

- init {root,name,fingerprint,master}。root 是独占、持久、禁止备份的绝对目录。name 为现有设备名，fingerprint 为现有 LAN 指纹字符串。master 是平台 DPAPI / Keystore 保护的 32 随机字节的 base64url 文本。返回 state。应用启动时初始化，未部署不会访问服务器。设备名改变使用 identity {name,fingerprint}。
- state {} 返回下节快照。可选传入 knownFiles，键为任务 id、值为本次进程内已经收到的 fileSet。只有同一任务清单完全匹配时才省略 files，此时客户端复用旧清单。首次、重启或清单改变时重新返回完整 files。前台约 500ms 轮询、后台适当放慢，完成的接收即使重启也要处理。network {online:bool,mobile:bool,changed:bool} 真实网络发生变化时通知，changed=true 会触发重连。设置已知网络后再发送。shutdown {} 退出。
- tokenUrl {} 返回字符串，可在 init 之前使用。zones {token} 返回 {zones:[{id,name,accountId,accountName}],expiresOn:字符串或null}。不持久化 Token。deploy {token,accountId,zoneId,domain,allowRelay:bool} 同步等待部署结果，domain 完整子域名，成功返回 null；界面在后台调用、用 state 观察进度，返回后清空输入并提供前往 Cloudflare 手动撤销入口。cancelDeploy {} 取消进行中的部署。退出前核对当前线路和设备标识，二次确认后调用 disconnect {line,id}。只清除对应线路的本机配置，不删除服务端资源。
- 构建 25 的 join {code,privateHost} 接入兼容的个人服务。要求邀请码中的域名与 privateHost 一致，后者可填写域名或带 https://、wss:// 前缀的同名主机，不含端口、路径和用户信息。服务沿用同一个安全连接入口及身份验证，personal 标识只影响接入方式和界面文案。已有绑定不会被替换。
- 在「设置 → 绑定设备」分组配对。使用 invite {line:"cloud"} 或 inviteEmqx {line:"emqx"} 生成一次性邀请码和过期时间，120 秒内可用。join {line,code} 校验邀请码类型。两端核对数字后，由邀请方调用 confirm {line}。deny {line} 只取消对应配对。
- 移除当前设备关系用 remove {line,peer,binding}。部署设备可用 remove {line:"cloud",peer,member:true} 撤销 otherMembers 里非直连成员的服务资格。移除仅对相应服务生效。未完成的传输、配对或有效分享会阻止退出该服务。
- settings 可选字段 {enabled:bool,allowRelay:bool,allowMobile:bool,limit:整数}。只有部署设备可修改上限，范围为 1 GB 到 10000 GB，以十进制字节传入。自动发送由原有待发送模块按唯一 id 管理，免确认接收由接收端应用单独决定，默认关闭。使用 LAN 时仍需校验原有身份，禁止仅凭名称识别设备。

## 发送、接收与链接

- Windows 在接收和清理时逐层检查工作目录。若系统把新任务放入应用缓存，只有当前锁文件和状态文件都指向同一缓存、任务相对路径完全一致时才允许使用。目录联接和符号链接仍会被拒绝。这项检查不改变用户选择的最终保存位置。

- send {line,peer,binding,kind,text,files,clientId?} 返回任务 id 字符串。kind 为 files、text、image、realtimeText、realtimeImage、clipboardText、clipboardImage。可选 text 是文字或配文，最多 64 KiB。files 是 [{path:本机可重开的绝对路径,name:相对路径含文件名,mime:可选 MIME}]，文件夹按现有逻辑展开，正斜杠，无 .. 和绝对地址。纯文字传 []。发送期间保证源文件可重开，临时内容在私有目录持久化。已绑定离线目标可等待恢复；原有待发送仍优先用现有模块。
- accept {id,existing?:[{index,path}]}、reject {id} 处理 incoming。无论是否自动接收均由应用调用。已有相同内容的候选文件可提供本机绝对路径，内核会完整核验后复用。已完成并登记的文件会自动比较。
- 构建 27 的 line 为 cloud 或 emqx。每个 peer 只属于一条线路，按 line、id、binding 共同识别。旧版已核验的双线关系可能保留相同的 id 和 binding。inherited 表示旧版附加的国内关系，不继承无线路标记的授权。任务和接收历史以原任务标识定位。
- settings {emqxRelay?,emqxLimit?,emqxPaused?,cloudPaused?}，EMQX 中转默认关闭，月预算以字节计，默认 250000000。双方均开启并且接收端支持时，直连失败的发送方还需 permitEmqx {id, relay:true}。授权限这个任务，不写盘，重启、关闭中转或更换服务后失效。旧版 permit、allowRelay 和免确认收发均不能代替此操作。EMQX 数据块最多 96 KiB，使用不同于控制消息的认证用途。用量按本机观察的密文与消息开销估算上下行，控制通信仍可继续。Cloudflare 新服务默认 5000000000 字节，已有服务沿用服务端限额。
- pause {id}、resume {id}、cancel {id}、permit {id,relay?:true,mobile?:true}、dismiss {id}。permit 仅本次放行，不越过上限。dismiss 仅清理终态记录。失败后可 resume 重试。运行时切换网络会优先恢复直连。
- 收到 phase=received 后应用负责转存。files[].path 是内核下已校验的私有文件，路径只读，duplicate=true 表示可以使用已校验的本机文件省去网络传输。若旧路径与本次保存位置不同，需本机转存并校验，避免把历史记录指向会被清理的临时副本。按 kind 转到原有实时、剪贴板、接收历史等路径。成功后 saved {id,paths:[最终路径字符串或 content URI...]}，顺序与 files 一致，纯文字传 []。成功返回后内核可清除自己的临时副本。失败时保持 received，提供手动重试，调用方注意以 id 防止重复处理。Android SAF 对于无法给 Rust 直接访问的 URI 可自行按 SHA-256 确认并通过 existing 提供可读取的候选路径。对于 incoming 的主动拒收或取消，与 app 原记录保持一致。
- share {path,name,ttl:秒,times:整数,pin:bool,clientId?} 返回链接 id 字符串，一条链接一个文件。ttl 900/3600/86400，times 1/3/10。见 links 获取真实 url 和单独的四位 pin，待 ready 后允许复制。revoke {id} 失效并停止进行中的下载。链接及文件仅在本机在线时可用。

发送和分享可带最长 100 字节的 clientId，重复提交同一操作会返回已有 id。任务和链接返回 clientId，发送任务及链接返回原文件 path。peer 带独立 binding，适合校验待发送的绑定代次。所有 SHA-256 均为小写十六进制。链接也可调用 permit 单次放行。首次 network 前不联网。

## 设备间直连

从构建 27 起，国内与国外各自维护设备身份、在线状态、配对及任务。接入同一 EMQX 部署不会自动把 Cloudflare 设备加入国内列表。首次打开时会在原加密存储内一次性保存两组配置。旧版无法读取新格式。局域网、蓝牙和用户文件不参与转换。

enabled 和 allowMobile 仍是全局偏好。cloudPaused 和 emqxPaused 分别控制对应的服务。connected 只表示至少一条已连接。展示设备状态请使用对应的 cloudConnected 或 emqxConnected 及该设备的在线字段。

从 0.6.0 构建 17 起，接收方在加密的 `accept` 消息中带上 `ice: 1`。发送方支持时，在首轮 `offer` 中回传同一标记。双方先等待最多 180 毫秒收集第一批地址，随后用加密的 `ice` 消息补充迟到的 UDP 候选地址。空字符串表示收集结束。每条消息都要匹配设备、任务、会话及轮次。旧设备和网页取件继续使用一次交换完整描述的方式。

接收方可在正向首个加密应答中声明 `refresh: true`。发送方从开始收集地址起约 6.5 秒后检查一次。如果双方都已收集完毕、至少 1.5 秒没有新地址、ICE 仍在检查且正向还剩至少 3 秒，发送方可用 `ice: 3` 重新发起一次正向连接。双方重新打开 UDP 端口并获取映射，忽略上一轮的迟到消息。此操作只在当前已接受的任务内生效，不延长正向时限。没有该声明时沿用原流程。

正向建连失败或约 10 秒仍未成功时，发送方可请求接收方反向发起一次新连接。反向用 `ice: 2`，重新收集地址，保留原文件方向、授权和进度。设备无须共用代理节点，但两端仍须有能互通的网络路径。EMQX 默认只用于配对、状态和协商。两轮失败后任务保留进度，可换网重试。Cloudflare 的加密中转仍受双方授权和用量限制。

## state 快照字段示例

```json
{
  "deployed":true,"enabled":true,"connected":true,"domain":"ferry.example.org","id":"本机id","owner":true,
  "allowRelay":false,"allowMobile":false,"mobile":false,"online":true,"usage":0,"limit":5000000000,"emqxLimit":250000000,"emqxUsage":0,"emqxRelay":false,
  "directBytes":0,"mobileBytes":0,"month":"2026-12","error":"","deployStep":"","tokenUrl":"https://dash.cloudflare.com/",
  "cloudId":"本机id","emqxId":"","cloudConnected":true,"emqxConnected":false,
  "peers":[{"id":"绑定id","line":"cloud","binding":"绑定代次","name":"对方","fingerprint":"局域网指纹","online":true,"cloudOnline":true,"emqxOnline":false,"owner":false}],
  "otherMembers":[{"id":"成员id","name":"设备名或短标识","online":false}],
  "cloudPair":{"role":"host","phase":"confirm","code":"","digits":"012345","name":"新设备","expires":0,"error":""},
  "emqxPair":null,
  "pair":{"role":"host","phase":"confirm","code":"","digits":"012345","name":"新设备","expires":0,"error":""},
  "tasks":[{"id":"任务id","peer":"对方id","line":"cloud","name":"对方","direction":"send","kind":"files","text":"",
    "phase":"transferring","route":"direct","reason":"","error":"","total":100,"done":30,"speed":100,"skipped":0,
    "created":0,"files":[{"name":"a/b.txt","size":100,"mime":"","sha256":"","path":"","duplicate":false}]}],
  "links":[{"id":"分享id","url":"","pin":"","name":"","size":0,"expires":0,"left":1,"times":1,"retainSource":true,"state":"ready","error":"","done":0,"route":""}]
}
```

- 读取 cloudPair 或 emqxPair，各自默认为 null。pair 仅供旧客户端兼容，role 是 host/join，phase 是 waiting/confirm/activating/error/expired，host 扫码前用 code 显示，confirm 阶段双方展示 digits，activating 阶段等待永久凭证登录后再显示绑定完成，成功后相应字段回 null，peers 增加。deployStep/顶层 error 中文可直接显示。
- tasks 的 direction 为 send/receive，phase 为 hashing、waiting、incoming、verifying、connecting、transferring、paused、blocked、received、done、rejected、cancelled、failed。route 为空、direct 或 relay。reason 为 offline、disabled、mobile、relay、limit、peer、network 或空，error 为中文。speed 是字节每秒，done 含已复用的 skipped 字节，duplicate 表示复用整个文件。内核负责跨重启恢复，手动暂停不自动解除。
- links.state 为 preparing/ready/downloading/expired/revoked/empty/failed。仅在 retainSource=false 后清理本次发送的暂存副本。最后一个字节前扣次，最后一次下载遇到断网时，empty 也可保留 120 秒，仅允许原页面补收最后一个字节。完成、撤销、耗尽后仍可见历史。没有秘密的常规状态可展示，邀请码、链接和取件码只在用户主动操作对应页面时揭示。
