# Ferry 0.6 私人服务

[返回远程互传指南](../REMOTE.md) · [加入已部署的服务](../REMOTE.md#加入国外线路配对) · [查看月度用量](../REMOTE.md#月度用量)

Ferry 在你自己的 Cloudflare 账号里创建一套独立服务和接收网页。默认使用免费的 `workers.dev` 地址，无需先购买域名。已有域名也可以单独绑定。两种方式都需要发送设备保持在线，文件不会上传到云盘。

## 首次部署

1. 在一台设备打开「设置 → 远程互传 → 国外线路 · Cloudflare」，保留「免费地址」或切换到「自有域名」，再点创建 Token。两种方式预填的权限不同。只创建个人 API Token，勿粘贴 Global API Key，也不要把 Token 发给别人。
2. 在 Cloudflare 核对下表中的权限。模板可能默认选中所有账号和域名，建议缩小到一个账号、需要时再指定一个域名，并设置较短的有效期。选择自有域名时，先确保该域名已在 Cloudflare 激活。
3. **免费地址**　粘贴 Token，点「一键部署」。Ferry 核对账号时会单独访问 `https://workers.dev/`，不带 Token 或账号信息，不跟随跳转。预检通过且只有一个可用账号时自动继续，有多个账号时先选定一个。预检失败会在创建资源前提醒你，可以换网络或选择「继续部署」。Ferry 复用账号的 workers.dev 后缀，首次使用时自动申请随机后缀，然后创建独立的 Worker。
4. **自有域名**　粘贴对应的 Token，选择已激活的域名，输入一个空闲前缀或完整的一级子域名。例如在 `example.org` 下可填 `ferry` 或 `ferry.example.org`。前缀使用英文字母、数字和中间连字符。确认后开始部署。主机名可能出现在公开的证书透明度日志中。
5. 预检结果仅供参考，生成的地址可能走不同的网络线路。等待 Ferry 验证实际地址的 HTTPS 和服务身份。在「检测连接」中确认「配对与消息通道」已连接后，在「设置 → 绑定设备 → 国外线路设备」选择「出示配对码」。另一台设备选择「加入国外线路配对」，无需再次部署。已有 EMQX 绑定可以保留。无论成功、失败或取消，都请到 [Cloudflare 个人 API Token 管理页](https://dash.cloudflare.com/profile/api-tokens) 删除不再需要的临时 Token。若使用了剪贴板历史或同步，也请清除相关记录。

| Cloudflare 权限 | 免费地址 | 自有域名 | 用途 |
| --- | --- | --- | --- |
| Workers Scripts · Edit | 需要 | 需要 | 读取授权账号、发布独立 Worker、设置服务地址和 SQLite Durable Object |
| Zone · Read | 无需 | 需要 | 列出激活域名并核对归属 |
| DNS · Read | 无需 | 需要 | 检查目标主机名及通配记录 |
| Workers Routes · Read | 无需 | 需要 | 检查可能拦截流量的现有 Worker 路由 |

Workers Scripts 编辑权限可影响账号内其他 Worker。只把短期凭证交给可信的 Ferry 安装。Ferry 不把部署 Token 写入本机配置，日常收发使用独立的设备凭据。Ferry 不申请 Token 管理权限，无法替你撤销 Token。撤销部署 Token 不会撤销已绑定设备或已发出的链接。

免费地址适合个人使用。网址可以公开访问，设备与取件仍需授权。若当前网络访问不了 workers.dev，可选用可访问的自有域名。免费地址不代表不限流量或请求次数。详见 [Cloudflare 的 workers.dev 说明](https://developers.cloudflare.com/workers/configuration/routing/workers-dev/)、[Token 模板](https://developers.cloudflare.com/fundamentals/api/how-to/account-owned-token-template/)和[授权账号列表](https://developers.cloudflare.com/api/accounts/methods/list/)。

## 访问、计量和隐私

- 扫码绑定时，只在两台设备显示相同验证数字且确认是自己的设备后放行。两分钟的邀请只允许与邀请方通信。配对完成后新设备需用永久凭据重连。同一私人服务里的设备只会与直接配对的设备交换在线状态和文件。邀请码在旧连接丢失后不能再用作永久凭据。授权先保持临时状态，新设备在时限内用独立凭据登录后才会成为正式成员。移除自己邀请的设备会撤销该设备的登录资格。移除邀请自己的设备只解除双方绑定，不影响两边的其他设备。部署设备可查看并撤销未与其直接配对的成员。此列表仅用于管理，陌生设备不会因此成为发送目标。
- 浏览器取件链接的 # 后面是解密密钥。必须转发完整链接，有取件码时请分开发送。链接持有人能够尝试取件。浏览器读取密钥后立即从地址栏移除片段，刷新页面需重新打开原链接。
- 发送端核验取件码、下载次数、有效期和授权。网页只收到本次分享的单个文件。文件内容、名称、摘要、取件码和 SDP 信令均在客户端加密。请只打开可信发送者和可信域名提供的网页。控制网页代码的人能够更换页面，因此用户仍须信任私人服务的管理者。
- 下载次数在发送端释放最后一个字节前扣减。网页若在这一步断网，同一页面可在两分钟内补取最后一个字节，无需再扣次数。刷新、另开页面或过期后不能沿用该次授权。空文件在开始取件时扣次。
- 在同一页面内切网，网页重新验证身份并比对文件名、大小和 SHA-256 后续传。64 MiB 及以下使用浏览器内存，校验后提供可再次点击的保存入口。更大文件要求支持 showSaveFilePicker 的浏览器，按块写入临时流，校验成功后提交。取消、校验失败或撤销会放弃未提交的流。浏览器可能预留一个空的目标文件，已保存到本地的副本无法追回。
- 两端优先尝试 WebRTC 直连。客户端和新部署的网页接收端会向 [Cloudflare](https://developers.cloudflare.com/realtime/turn/) 和 [Metered Open Relay](https://www.metered.ca/tools/openrelay/tutorials/datachannel/) 查询可用的公网地址。两个 STUN 服务都能看到请求来源 IP，不接收文件内容、设备密钥或配对信息。只有双方许可时才允许加密中转。中转仍需端到端验证。Cloudflare 可以看到连接 IP、时间、传输大小、设备随机标识和服务地址。
- Worker 按 UTC 自然月统计成功受理转发的二进制密文字节，扣除 16 字节路由头，包含加密开销和重传数据。新服务默认上限 5 GB，已部署的服务保留原上限，只有部署设备可调整为 1 至 10000 GB，1 GB 按十亿字节计。超过上限的数据帧会被拒绝，控制通信和直连不受此限制。这是应用内估算，无法限制整个账户的账单。
- 服务通过 [Durable Object 定时通知](https://developers.cloudflare.com/durable-objects/api/alarms/) 在 UTC 月初向在线设备推送新额度。仅因额度用完而暂停的传输可自动继续，无需重新连接。用户手动暂停的任务仍等待用户操作。
- 云端长期数据只包括成员随机标识、认证凭据摘要、邀请或链接的创建者及到期时间、月度用量和上限。不会将文件或中转帧写入数据库。原始认证凭据只用于 WSS 登录校验。登录不使用 URL 查询参数，房间不记录消息内容。Cloudflare 自身的访问记录和数据备份遵循账号设置。

免费方案使用 SQLite Durable Object 和可休眠 WebSocket。每个二进制数据帧会更新一次持久计量。过多小帧、同时使用的其他服务和频繁唤醒可能更早用尽每日免费额度。具体额度及费用以 [Durable Objects 计费](https://developers.cloudflare.com/durable-objects/platform/pricing/) 和 [Workers 计费](https://developers.cloudflare.com/workers/platform/pricing/) 为准。浏览器支持情况见 [Web Crypto 摘要](https://developer.mozilla.org/en-US/docs/Web/API/SubtleCrypto/digest)、[保存文件选择器](https://developer.mozilla.org/en-US/docs/Web/API/Window/showSaveFilePicker) 和 [流式保存](https://developer.mozilla.org/en-US/docs/Web/API/FileSystemFileHandle/createWritable)。

## 失败、取消和移除

- 免费地址使用账号级后缀。部署中断、取消或移除 Worker 时，已开通的账号后缀会保留，以免影响其他服务。请避免在不同窗口同时开通或改名。账号未完成初始化时，按 Cloudflare 提示在 Workers 和 Pages 中完成设置再重试。
- 自有域名的子域名存在 DNS 记录、通配记录、匹配的 Worker 路由或其他服务绑定时，部署会停止。请改用空闲子域名，勿为继续部署随意删除已有记录。
- 自有域名在创建前和绑定前各检查一次。Cloudflare API 不提供跨 DNS、路由、部署的统一事务。部署期间请避免在其他窗口同时修改该地址。新 Worker 使用随机名称和仅创建接口，绑定请求不允许覆盖原服务。
- HTTPS 检测只接受本次服务的标识，不携带部署 Token，不跟随重定向。证书签发和 DNS 生效可能需要时间，约 150 秒后仍未验证则本次部署失败。
- HTTPS 服务检查通过但一直显示离线时，先确认网络允许长连接，使用自有域名时再查看域名的 [WebSockets 设置](https://developers.cloudflare.com/network/websockets/)和是否有规则拦截 /v1/ws 的握手。请勿为此给部署 Token 增加账号管理权限。
- 正常取消或失败时，Ferry 核对本次新建 Worker 的不可变 ID、名称和标签，仅移除本次匹配的绑定和 Worker。未收到创建响应、身份已变化、断网、账号权限不足、凭证到期或进程被强制关闭，均可能导致无法清理。请在 Cloudflare 的 Workers & Pages 中按本次提示的 ferry- 开头名称、创建时间和域名逐项核对。
- 只想撤销某个网页链接时，在发送端撤销该链接。要移除已绑定的普通设备，在已授权设备中解除绑定。本机退出远程配置不会删除 Cloudflare 资源。要彻底停用云端服务，先确认不再使用，核实对应 Worker 和域名后，再通过 Cloudflare 管理页自行解除域名、移除该 Worker。删除前注意相关数据库和绑定也会受影响。

## 部署与协议维护

Rust 入口位于 ../src/deploy.rs。安装包内嵌此目录的服务端及接收页源文件和现有 Ferry 图标。构建和部署均不需要 npm、Wrangler 或额外 CDN。生产部署未包含任何本地测试适配器。

1. 免费地址先[读取账号后缀](https://developers.cloudflare.com/api/workers/subdomains/methods/get/)，只有明确未开通时才复查并[申请随机后缀](https://developers.cloudflare.com/api/workers/subdomains/methods/update/)。自有域名先检查归属和占用。保存加密的设备凭据后，用 [创建 Worker](https://developers.cloudflare.com/api/workers/methods/create/) 的 POST 独占名称，关闭 workers.dev 域名、预览和主动日志推送。
2. 按 [Durable Objects 的首次部署顺序](https://developers.cloudflare.com/workers/platform/infrastructure-as-code/#considerations-with-durable-objects) 分两轮[创建版本](https://developers.cloudflare.com/api/workers/versions/methods/create/)和[部署版本](https://developers.cloudflare.com/api/workers/deployments/methods/create/)。第一轮导出 FerryRoom，用 new_sqlite_classes 建立存储。第一轮部署成功后，第二轮才绑定 ROOM 和设备参数，不重复迁移。两轮期间都不绑定域名。
3. 免费地址复查账号后缀后，按新建 Worker 的 ID [开启生产地址](https://developers.cloudflare.com/api/workers/methods/edit/)，关闭预览。自有域名复查资源后，按 [自定义域名](https://developers.cloudflare.com/workers/configuration/routing/custom-domains/) 和 [绑定接口](https://developers.cloudflare.com/api/workers/domains/methods/update/) 将服务绑定至用户域名。
4. 访问 GET /v1/health，验证服务名、协议版本和本次随机实例标识。正式请求严格使用 HTTPS。首次绑定以服务配置中的 OWNER 和 OWNER_HASH 为准。
5. GET /v1/ws 升级后，登录首帧为包含 op=login、id、auth 的 JSON。标识为 16 随机字节，凭据为 32 随机字节，使用无填充 base64url。云端保存原始凭据字节的 SHA-256。未登录 15 秒、越权、超限或凭据失效的连接会被拒绝或断开。房间最多 128 个成员和临时访问记录，包含首台设备。
6. 正式设备在 ready 中收到可见在线标识、owner、month、usage、limit、可见正式设备标识列表 members 和直接配对标识列表 bound，离线期间解除的绑定随之失效。访客仅获知创建者 host 与相关在线状态。presence 维护上线和掉线。grant 只可创建 pair 或 link；promote 只允许邀请方确认配对，旧连接保留访客范围；revoke 支持重试，禁止删除首台部署设备。只有部署设备可用 limit 调整月上限，并接收所有正式成员的 roster。meter 向正式设备广播计量。
7. send/recv 只携带路由标识和密文，控制帧最多 128 KiB。WSS 二进制消息前 16 字节在发送时是目标标识，转发时改为来源标识。访客只可向创建者发送控制帧。每个服务只有一个 [可休眠 WebSocket 房间](https://developers.cloudflare.com/durable-objects/best-practices/websockets/)，用 [SQLite](https://developers.cloudflare.com/durable-objects/api/sqlite-storage-api/) 承担成员和计量持久化。

网页链接使用独立随机密钥。认证凭据由 HKDF-SHA256 派生，盐为原始访客 ID，info 为 ferry.auth.v1。控制消息和数据帧采用 Web Crypto 的 AES-256-GCM，前 12 字节随机 nonce，末尾 16 字节认证标签，AAD 为 ferry.v1|发送者ID|接收者ID|类型，类型 c 或 d。数据明文为 16 字节会话标识、8 字节大端偏移和文件字节。文件摘要按 [FIPS 180-4](https://csrc.nist.gov/pubs/fips/180-4/upd1/final) 增量计算，避免整个大文件进入内存。

## 离线验收

从 Cargo workspace 根目录运行以下命令。仅测试使用本机 Python 的 aiohttp 和独立配置的 Chrome。无需实际 Cloudflare 凭据，不连接外部服务器，不传入个人链接。

    cargo test --offline -p ferry_remote deploy::tests
    node --test packages/ferry_remote/cloud/*.test.mjs
    node packages/ferry_remote/cloud/tests/smoke.mjs
    node packages/ferry_remote/cloud/tests/smoke.mjs --resume
    cargo test --offline --locked -p ferry_remote --lib e2e:: -- --ignored --test-threads=1

第一组在 IPv4 回环模拟 Cloudflare API，检查账号分页、新开通和复用免费地址、自有域名冲突、真实 HTTP 请求及回滚顺序。第二组运行 Node 内置 SQLite 和 Web Crypto，覆盖凭据、计量、竞态、重连、分块与校验。smoke.mjs 启动 127.0.0.1 测试适配器，让独立无头 Chrome 使用正式接收页完成取件码验证、加密中转下载和落盘摘要核对。测试适配器只将通信改为本地 HTTP/WS 并禁用外部 STUN。测试浏览器限定回环候选，临时数据在 target/ferry-web-qa 中，正常退出后清除。额外的 --screenshots 可保留验收截图。--resume 会模拟最后一个字节传输前断开连接。最后一条命令还会模拟免费地址部署，关闭部署接口并重启客户端后，使用设备凭据完成配对和加密传输。其他用例使用相同服务器进行原生引擎间端到端互传、断点恢复、权限、离线解绑和真实浏览器直连、中转取件测试。

网页取件测试还会对同一链接连续下载两次，核对每次传输都单独申请流量许可。大文件用例把超过 64 MiB 的文件流式写入 Chrome 独立配置下的站点私有文件系统，保存后重新读取并核对摘要。测试替代了系统文件选择弹窗，未操作用户的下载目录。

这些检查不能证明真实 Cloudflare 账号具备部署权限、证书已经签发、特定网络可以直连，或各款手机浏览器均支持大文件流式保存。上线前需在获准使用的测试账号和真实网络分别验证。
