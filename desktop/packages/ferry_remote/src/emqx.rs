//! Sealed signalling, and only for a specifically authorized job, sealed relay
//! frames. Neither Worker credentials nor broadcast topics belong here.
#[cfg(test)]
mod tests;
use crate::{
    crypto, model,
    signal::{self, ConnectError},
    Result,
};
use bytes::{Bytes, BytesMut};
use futures_util::{SinkExt, StreamExt};
use mqttbytes::{
    v4::{self, ConnectReturnCode as Code, Packet, SubscribeReasonCode},
    QoS,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::VecDeque;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{lookup_host, TcpStream},
    sync::mpsc,
    time::{timeout, Duration, Instant},
};
use tokio_tungstenite::tungstenite::Message;
use tokio_util::sync::CancellationToken;
use zeroize::{Zeroize, ZeroizeOnDrop};

#[derive(Clone, Serialize, Deserialize, ZeroizeOnDrop)]
pub struct Config {
    pub host: String,
    user: String,
    password: String,
}
impl Config {
    pub fn parse(v: &mut Value) -> Result<Self> {
        let host = model::field(v, "host").trim().to_ascii_lowercase();
        let user = model::field(v, "user").trim().to_string();
        let password = match v["password"].take() {
            Value::String(p) => p,
            _ => String::new(),
        };
        let c = Self {
            host,
            user,
            password,
        };
        if !valid_host(&c.host) {
            return Err("请填写 EMQX 中国站概览中的连接地址，不含端口或网址前缀".into());
        }
        if [&c.user, &c.password]
            .iter()
            .any(|v| v.trim().is_empty() || v.len() > 1024 || v.chars().any(char::is_control))
        {
            return Err("请填写客户端认证中的用户名和密码，不要使用控制台密码".into());
        }
        Ok(c)
    }
}
pub fn valid_host(s: &str) -> bool {
    model::valid_domain(s)
        && s.ends_with(".emqxsl.cn")
        && s.split('.').count() >= 5
        && s.rsplit('.')
            .nth(2)
            .is_some_and(|r| r.starts_with("cn-") && r.len() > 3)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Failure {
    Dns,
    Network,
    Certificate,
    Authentication,
    Subscription,
    Unconfirmed,
    Closed,
}
impl Failure {
    pub fn message(self) -> &'static str {
        match self {
            Self::Dns => "无法解析 EMQX 地址，请核对连接地址和网络。",
            Self::Network => "无法连接 EMQX，请检查网络以及 8883、8084 端口。",
            Self::Certificate => "EMQX 安全连接失败，请核对连接地址和系统时间。",
            Self::Authentication => "EMQX 拒绝登录，请核对客户端认证中的用户名和密码。",
            Self::Subscription => "EMQX 未允许订阅，请检查客户端授权。",
            Self::Unconfirmed => "EMQX 未收到连接自检回执，请检查发布和订阅权限。",
            Self::Closed => "EMQX 连接中断，正在重连。",
        }
    }
}
type Attempt<T> = std::result::Result<T, Failure>;
const MAX_BATCH: usize = 640 * 1024;
const MAX_FRAME: usize = crypto::MAX_CONTROL + 28;
// A relay record has its own AEAD purpose and bound. It cannot be decoded as a command.
pub const RELAY_PREFIX: &[u8] = b"FRYmq25\0";
pub const RELAY_CHUNK: usize = 96 * 1024;
pub fn charge(ciphertext: usize) -> u64 {
    // Include batch header, length, MQTT topic and packet header, conservatively
    // assuming one publish per frame. This is an estimate, not a provider bill.
    2 * (ciphertext as u64 + 96)
}
const PERIOD: Duration = Duration::from_millis(130);
fn mailbox(id: &str) -> String {
    format!("ferry/v1/{}", crypto::b64(crypto::sha(id.as_bytes())))
}
pub struct Control {
    /// Data may be waiting behind the broker rate limiter. Do not publish it
    /// once the corresponding flow has ended, paused or been revoked.
    pub flow: Option<std::sync::Weak<()>>,
    pub to: String,
    pub cipher: Vec<u8>,
}
pub enum Event {
    Ready(u16),
    Received(String, Vec<u8>),
    Down(Failure),
}
pub struct Notice {
    pub generation: u64,
    pub event: Event,
}
pub struct Link {
    pub queue: mpsc::Sender<Control>,
    stop: CancellationToken,
}
impl Drop for Link {
    fn drop(&mut self) {
        self.stop.cancel()
    }
}

#[derive(Clone, Default)]
pub struct Endpoint {
    #[cfg(test)]
    pub local: Option<u16>,
}
enum Pipe {
    Mqtt(Box<tokio_rustls::client::TlsStream<TcpStream>>),
    Web(Box<signal::Ws>),
    #[cfg(test)]
    Local(TcpStream),
}
struct Wire {
    pipe: Pipe,
    buffer: BytesMut,
    topic: String,
}
async fn mqtt_tls(host: &str) -> std::result::Result<Pipe, ConnectError> {
    let tls = tokio_rustls::TlsConnector::from(signal::tls_config()?);
    let name =
        rustls::pki_types::ServerName::try_from(host.to_string()).map_err(|_| ConnectError::Dns)?;
    let addresses = lookup_host((host, 8883))
        .await
        .map_err(|_| ConnectError::Dns)?;
    signal::race(signal::ordered(addresses), |addr| {
        let tls = tls.clone();
        let name = name.clone();
        async move {
            let stream = timeout(Duration::from_secs(5), TcpStream::connect(addr))
                .await
                .map_err(|_| ConnectError::Tcp)?
                .map_err(|_| ConnectError::Tcp)?;
            let _ = stream.set_nodelay(true);
            tls.connect(name, stream)
                .await
                .map(|s| Pipe::Mqtt(Box::new(s)))
                .map_err(|_| ConnectError::Handshake)
        }
    })
    .await
}
impl Endpoint {
    async fn open(&self, host: &str) -> Attempt<Pipe> {
        #[cfg(test)]
        if let Some(port) = self.local {
            return TcpStream::connect(("127.0.0.1", port))
                .await
                .map(Pipe::Local)
                .map_err(|_| Failure::Network);
        }
        let first = timeout(Duration::from_secs(7), mqtt_tls(host))
            .await
            .unwrap_or(Err(ConnectError::Tcp));
        let a = match first {
            Ok(pipe) => return Ok(pipe),
            Err(e) => e,
        };
        // Authenticate only after TLS has verified the real broker hostname.
        let url = format!("wss://{host}:8084/mqtt");
        match timeout(Duration::from_secs(8), signal::websocket(&url, true)).await {
            Ok(Ok(ws)) => Ok(Pipe::Web(Box::new(ws))),
            Ok(Err(ConnectError::Dns)) if a == ConnectError::Dns => Err(Failure::Dns),
            Ok(Err(ConnectError::Handshake)) => Err(Failure::Certificate),
            _ if a == ConnectError::Handshake => Err(Failure::Certificate),
            _ => Err(Failure::Network),
        }
    }
    async fn login(&self, c: &Config, me: &str) -> Attempt<Wire> {
        let mut stream = Wire {
            pipe: self.open(&c.host).await?,
            buffer: BytesMut::new(),
            topic: mailbox(me),
        };
        timeout(Duration::from_secs(9), stream.authenticate(c))
            .await
            .map_err(|_| Failure::Unconfirmed)??;
        Ok(stream)
    }
    pub async fn verify(&self, c: &Config) -> Attempt<()> {
        let mut wire = self.login(c, &crypto::id()).await?;
        wire.write(Bytes::from_static(b"\xe0\x00")).await
    }
    pub fn start(&self, c: Config, me: String, generation: u64, tx: mpsc::Sender<Notice>) -> Link {
        let (queue, rx) = mpsc::channel(64);
        let stop = CancellationToken::new();
        let cancel = stop.clone();
        let endpoint = self.clone();
        tokio::spawn(async move {
            let session = async {
                let mut wire = endpoint.login(&c, &me).await?;
                drop(c);
                let port = if matches!(wire.pipe, Pipe::Web(_)) {
                    8084
                } else {
                    8883
                };
                tx.send(Notice {
                    generation,
                    event: Event::Ready(port),
                })
                .await
                .map_err(|_| Failure::Closed)?;
                wire.run(&me, generation, &tx, rx).await
            };
            tokio::select! {
                biased;
                _=cancel.cancelled()=>(),
                result=session=>{
                    let _=tx.send(Notice{generation,event:Event::Down(result.err().unwrap_or(Failure::Closed))}).await;
                }
            }
        });
        Link { queue, stop }
    }
}

impl Wire {
    async fn write(&mut self, bytes: Bytes) -> Attempt<()> {
        timeout(Duration::from_secs(10), async {
            match &mut self.pipe {
                Pipe::Mqtt(t) => t.write_all(&bytes).await.map_err(|_| Failure::Closed),
                Pipe::Web(ws) => ws
                    .send(Message::Binary(bytes))
                    .await
                    .map_err(|_| Failure::Closed),
                #[cfg(test)]
                Pipe::Local(t) => t.write_all(&bytes).await.map_err(|_| Failure::Closed),
            }
        })
        .await
        .map_err(|_| Failure::Closed)?
    }
    async fn read(&mut self) -> Attempt<Packet> {
        loop {
            match v4::read(&mut self.buffer, 1024 * 1024) {
                Ok(p) => return Ok(p),
                Err(mqttbytes::Error::InsufficientBytes(_)) => {}
                Err(_) => return Err(Failure::Closed),
            }
            // Keep partial frames on the wire, including when select! cancels this read.
            let n = match &mut self.pipe {
                Pipe::Mqtt(t) => t
                    .read_buf(&mut self.buffer)
                    .await
                    .map_err(|_| Failure::Closed)?,
                Pipe::Web(ws) => match ws.next().await {
                    Some(Ok(Message::Binary(b))) => {
                        self.buffer.extend_from_slice(&b);
                        b.len()
                    }
                    Some(Ok(Message::Ping(_) | Message::Pong(_))) => continue,
                    _ => return Err(Failure::Closed),
                },
                #[cfg(test)]
                Pipe::Local(t) => t
                    .read_buf(&mut self.buffer)
                    .await
                    .map_err(|_| Failure::Closed)?,
            };
            if n == 0 {
                return Err(Failure::Closed);
            }
        }
    }
    async fn authenticate(&mut self, c: &Config) -> Attempt<()> {
        let mut connect = v4::Connect::new(format!("F{}", hex::encode(crypto::random::<11>())));
        connect.keep_alive = 45;
        connect.clean_session = true;
        connect.set_login(c.user.clone(), c.password.clone());
        let mut bytes = BytesMut::new();
        connect
            .write(&mut bytes)
            .map_err(|_| Failure::Authentication)?;
        if let Some(mut credentials) = connect.login.take() {
            credentials.password.zeroize();
            credentials.username.zeroize();
        }
        self.write(bytes.freeze()).await?;
        match self.read().await? {
            Packet::ConnAck(a) if a.code == Code::Success && !a.session_present => {}
            Packet::ConnAck(a)
                if matches!(a.code, Code::BadUserNamePassword | Code::NotAuthorized) =>
            {
                return Err(Failure::Authentication)
            }
            _ => return Err(Failure::Network),
        }
        let mut sub = v4::Subscribe::new(&self.topic, QoS::AtMostOnce);
        sub.pkid = 1;
        let mut bytes = BytesMut::new();
        sub.write(&mut bytes).map_err(|_| Failure::Subscription)?;
        self.write(bytes.freeze()).await?;
        match self.read().await? {
            Packet::SubAck(a)
                if a.pkid == 1
                    && a.return_codes == [SubscribeReasonCode::Success(QoS::AtMostOnce)] => {}
            _ => return Err(Failure::Subscription),
        }
        // A successful CONNECT alone does not imply either publish or subscribe access.
        // A short, non-retained echo has no identifier, name, file, or pairing data.
        let echo = crypto::random::<16>();
        self.publish(self.topic.clone(), Bytes::copy_from_slice(&echo))
            .await?;
        loop {
            if let Packet::Publish(p) = self.read().await? {
                if !p.retain && p.topic == self.topic && p.payload.as_ref() == echo {
                    return Ok(());
                }
            } else {
                return Err(Failure::Unconfirmed);
            }
        }
    }
    async fn publish(&mut self, topic: String, payload: Bytes) -> Attempt<()> {
        let mut b = BytesMut::new();
        v4::Publish::from_bytes(topic, QoS::AtMostOnce, payload)
            .write(&mut b)
            .map_err(|_| Failure::Closed)?;
        self.write(b.freeze()).await
    }
    async fn run(
        &mut self,
        me: &str,
        generation: u64,
        tx: &mpsc::Sender<Notice>,
        mut outgoing: mpsc::Receiver<Control>,
    ) -> Attempt<()> {
        let me = crypto::raw_id(me).map_err(|_| Failure::Closed)?;
        let mut ping = tokio::time::interval(Duration::from_secs(20));
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        let mut waiting = false;
        let mut pending = VecDeque::new();
        let mut next = Instant::now() + PERIOD;
        loop {
            tokio::select! {
                _=ping.tick()=>{
                    if waiting{return Err(Failure::Closed)}
                    self.write(Bytes::from_static(b"\xc0\x00")).await?;
                    waiting=true;
                }
                item=outgoing.recv(), if pending.len()<8=>pending.push_back(item.ok_or(Failure::Closed)?),
                _=tokio::time::sleep_until(next),if !pending.is_empty()=>{
                    while pending.len()<8{
                        let Ok(item)=outgoing.try_recv() else{break};
                        pending.push_back(item)
                    }
                    pending.retain(|frame|frame.flow.as_ref().is_none_or(|f|f.strong_count()!=0));
                    if pending.is_empty(){continue}
                    let (topic,data)=batch(&me,&mut pending)?;
                    self.publish(topic,data).await?;
                    next=Instant::now()+PERIOD;
                }
                incoming=self.read()=>match incoming?{
                    Packet::PingResp=>waiting=false,
                    Packet::Publish(p) if !p.retain && p.topic==self.topic && p.payload.len()<=MAX_BATCH=>{
                        if let Some((sender,frames))=unpack(&p.payload){
                            for cipher in frames {
                                tx.send(Notice{generation,event:Event::Received(sender.clone(),cipher.to_vec())}).await.map_err(|_|Failure::Closed)?;
                            }
                        }
                    },
                    Packet::Publish(_)=>{},
                    _=>return Err(Failure::Closed),
                }
            }
        }
    }
}

// One publish can cover several acknowledgements and manifest fragments. Keep
// order within each mailbox and stay below Serverless's 10 publishes/second.
fn batch(sender: &[u8; 16], pending: &mut VecDeque<Control>) -> Attempt<(String, Bytes)> {
    let dest = pending.front().ok_or(Failure::Closed)?.to.clone();
    let mut out = Vec::with_capacity(2048);
    out.push(1);
    out.extend_from_slice(sender);
    while let Some(c) = pending.front() {
        if c.to != dest || out.len() + 4 + c.cipher.len() > MAX_BATCH {
            break;
        }
        let c = pending.pop_front().unwrap();
        if !(28..=MAX_FRAME).contains(&c.cipher.len()) {
            return Err(Failure::Closed);
        }
        out.extend_from_slice(&(c.cipher.len() as u32).to_be_bytes());
        out.extend_from_slice(&c.cipher);
    }
    if out.len() == 17 {
        return Err(Failure::Closed);
    }
    Ok((mailbox(&dest), out.into()))
}
fn unpack(data: &[u8]) -> Option<(String, Vec<&[u8]>)> {
    if data.first() != Some(&1) || data.len() <= 17 || data.len() > MAX_BATCH {
        return None;
    }
    let from = crypto::b64(&data[1..17]);
    let mut bytes = &data[17..];
    let mut frames = Vec::new();
    while !bytes.is_empty() {
        let n = u32::from_be_bytes(bytes.get(..4)?.try_into().ok()?) as usize;
        if !(28..=MAX_FRAME).contains(&n) || frames.len() >= 64 {
            return None;
        }
        frames.push(bytes.get(4..4 + n)?);
        bytes = &bytes[4 + n..];
    }
    Some((from, frames))
}
