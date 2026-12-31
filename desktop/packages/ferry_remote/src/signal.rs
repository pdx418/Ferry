//! Authenticated WebSocket client. Only act on events belonging to the current socket generation.
use crate::{crypto::MAX_CONTROL, model::Login};
use futures_util::{stream::FuturesUnordered, SinkExt, StreamExt};
use serde_json::json;
use std::{future::Future, net::SocketAddr, sync::Arc, time::Duration};
use tokio::{
    net::{lookup_host, TcpStream},
    sync::mpsc,
    time::{interval, sleep_until, timeout, Instant},
};
use tokio_tungstenite::{
    client_async_tls_with_config,
    tungstenite::{
        client::IntoClientRequest,
        http::{header::USER_AGENT, HeaderValue},
        protocol::{Message, WebSocketConfig},
    },
    Connector, MaybeTlsStream, WebSocketStream,
};
use tokio_util::sync::CancellationToken;

pub(crate) type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;
type Attempt<T> = Result<T, ConnectError>;

#[derive(Debug, Copy, Clone, Eq, PartialEq, Ord, PartialOrd)]
pub enum ConnectError {
    Dns,
    Tcp,
    Handshake,
    Upgrade,
    Busy,
    Closed,
}

impl ConnectError {
    pub fn message(self) -> &'static str {
        match self {
            Self::Dns => "未能解析私人服务域名，正在重试。",
            Self::Tcp => "无法连接私人服务的 443 端口，正在重试。",
            Self::Handshake => "私人服务的安全连接握手未完成，正在重试。",
            Self::Upgrade => "私人服务未接受 WebSocket 连接，正在重试。",
            Self::Busy => "私人服务连接过多，稍后自动重试。",
            Self::Closed => "私人服务连接中断，正在重试。",
        }
    }
}

pub struct Signal {
    pub generation: u64,
    pub message: Attempt<Message>,
}
pub struct Socket {
    pub queue: mpsc::Sender<Message>,
    cancelled: CancellationToken,
}
impl Drop for Socket {
    fn drop(&mut self) {
        self.cancelled.cancel()
    }
}
#[derive(Clone, Default)]
pub struct Endpoint {
    #[cfg(test)]
    pub local: Option<String>,
}
impl Endpoint {
    pub fn connect(&self, login: Login, generation: u64, tx: mpsc::Sender<Signal>) -> Socket {
        let url = format!("wss://{}/v1/ws", login.domain);
        #[cfg(test)]
        let url = self.local.clone().unwrap_or(url);
        let (queue, rx) = mpsc::channel(96);
        let cancelled = CancellationToken::new();
        let stop = cancelled.clone();
        tokio::spawn(async move {
            tokio::select! {
             biased;
             _=stop.cancelled()=>(),
             failure=stream(&url,login,generation,tx.clone(),rx)=>{
               let _=tx.send(Signal{generation,message:Err(failure)}).await;
             }
            }
        });
        Socket { queue, cancelled }
    }
}

// Preserve the resolver's first choice, then alternate families (RFC 8305).
// A tunnel's synthetic addresses must be used exactly as returned by the OS.
pub(crate) fn ordered(addresses: impl IntoIterator<Item = SocketAddr>) -> Vec<SocketAddr> {
    let mut addresses = addresses.into_iter();
    let Some(first) = addresses.next() else {
        return vec![];
    };
    let mut same = vec![first];
    let mut other = vec![];
    for a in addresses {
        let group = if a.is_ipv4() == first.is_ipv4() {
            &mut same
        } else {
            &mut other
        };
        if group.len() < 4 && !group.contains(&a) {
            group.push(a);
        }
    }
    (0..same.len().max(other.len()))
        .flat_map(|i| [same.get(i), other.get(i)])
        .flatten()
        .copied()
        .collect()
}

// Stagger full handshakes. A TCP connection alone can still stall at TLS.
// No task is detached: dropping the race closes all remaining sockets.
pub(crate) async fn race<T, F, Fut>(addresses: Vec<SocketAddr>, dial: F) -> Attempt<T>
where
    F: Fn(SocketAddr) -> Fut,
    Fut: Future<Output = Attempt<T>>,
{
    let mut addresses = addresses.into_iter().peekable();
    let mut pending = FuturesUnordered::new();
    let mut error = ConnectError::Dns;
    let mut next = Instant::now();
    while !pending.is_empty() || addresses.peek().is_some() {
        tokio::select! {
            biased;
            Some(result) = pending.next(), if !pending.is_empty() => match result {
                Ok(socket) => return Ok(socket),
                Err(ConnectError::Busy) => return Err(ConnectError::Busy),
                Err(failure) => {
                    error = error.max(failure);
                    next = Instant::now();
                }
            },
            _ = sleep_until(next), if pending.len() < 2 && addresses.peek().is_some() => {
                let address = addresses.next().unwrap();
                pending.push(dial(address));
                next = Instant::now() + Duration::from_millis(250);
            }
        }
    }
    Err(error)
}

async fn open(url: &str) -> Attempt<Ws> {
    websocket(url, false).await
}

pub(crate) fn tls_config() -> Attempt<Arc<rustls::ClientConfig>> {
    let roots = rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let config = rustls::ClientConfig::builder_with_provider(Arc::new(
        rustls::crypto::ring::default_provider(),
    ))
    .with_safe_default_protocol_versions()
    .map_err(|_| ConnectError::Handshake)?
    .with_root_certificates(roots)
    .with_no_client_auth();
    Ok(Arc::new(config))
}

pub(crate) async fn websocket(url: &str, mqtt: bool) -> Attempt<Ws> {
    let uri = url
        .parse::<tokio_tungstenite::tungstenite::http::Uri>()
        .map_err(|_| ConnectError::Dns)?;
    let host = uri.host().ok_or(ConnectError::Dns)?;
    let port = uri.port_u16().unwrap_or(443);
    let deadline = Instant::now() + Duration::from_secs(15);
    let addresses = timeout(Duration::from_secs(5), lookup_host((host, port)))
        .await
        .map_err(|_| ConnectError::Dns)?
        .map_err(|_| ConnectError::Dns)?;
    let cfg = WebSocketConfig::default()
        .max_frame_size(Some(1024 * 1024 + 128))
        .max_message_size(Some(1024 * 1024 + 128));
    let connector = Some(Connector::Rustls(tls_config()?));
    #[cfg(test)]
    let connector = if url.starts_with("ws://127.0.0.1:") {
        Some(Connector::Plain)
    } else {
        connector
    };
    // workers.dev evaluates browser integrity before reaching our Worker.
    // Send the application's own identifier on native WebSocket upgrades.
    race(ordered(addresses), |addr| {
        let connector = connector.clone();
        async move {
            if Instant::now() >= deadline {
                return Err(ConnectError::Tcp);
            }
            let mut request = url
                .into_client_request()
                .map_err(|_| ConnectError::Upgrade)?;
            request
                .headers_mut()
                .insert(USER_AGENT, HeaderValue::from_static(crate::USER_AGENT));
            if mqtt {
                request
                    .headers_mut()
                    .insert("sec-websocket-protocol", HeaderValue::from_static("mqtt"));
            }
            let until = deadline.min(Instant::now() + Duration::from_secs(8));
            let stream = tokio::time::timeout_at(until, TcpStream::connect(addr))
                .await
                .map_err(|_| ConnectError::Tcp)?
                .map_err(|_| ConnectError::Tcp)?;
            let _ = stream.set_nodelay(true);
            // Keep the hostname for certificate validation, SNI and the HTTP Host header.
            tokio::time::timeout_at(
                until,
                client_async_tls_with_config(request, stream, Some(cfg), connector),
            )
            .await
            .map_err(|_| ConnectError::Handshake)?
            .map_err(|e| match e {
                tokio_tungstenite::tungstenite::Error::Http(response)
                    if response.status() == 429 =>
                {
                    ConnectError::Busy
                }
                tokio_tungstenite::tungstenite::Error::Http(_)
                | tokio_tungstenite::tungstenite::Error::Protocol(_) => ConnectError::Upgrade,
                _ => ConnectError::Handshake,
            })
            .and_then(|(ws, response)| {
                if mqtt
                    && !response
                        .headers()
                        .get("sec-websocket-protocol")
                        .is_some_and(|p| p == "mqtt")
                {
                    return Err(ConnectError::Upgrade);
                }
                Ok(ws)
            })
        }
    })
    .await
}

async fn stream(
    url: &str,
    login: Login,
    generation: u64,
    tx: mpsc::Sender<Signal>,
    rx: mpsc::Receiver<Message>,
) -> ConnectError {
    match open(url).await {
        Err(error) => error,
        Ok(ws) => {
            // Exactly one authenticated login, even when two routes are reachable.
            session(ws, login, generation, tx, rx).await;
            ConnectError::Closed
        }
    }
}

async fn session(
    mut ws: Ws,
    login: Login,
    generation: u64,
    tx: mpsc::Sender<Signal>,
    mut rx: mpsc::Receiver<Message>,
) -> Option<()> {
    let auth = json!({"op":"login","id":login.id,"auth":login.auth.encoded()});
    timeout(
        Duration::from_secs(8),
        ws.send(Message::Text(auth.to_string().into())),
    )
    .await
    .ok()?
    .ok()?;
    let (mut send, mut recv) = ws.split();
    let writer = async {
        let mut ping = interval(Duration::from_secs(22));
        ping.tick().await;
        loop {
            let msg = tokio::select! {
             item=rx.recv()=>match item{Some(v)=>v,None=>break},
             _=ping.tick()=>Message::Text(r#"{"op":"ping"}"#.into())
            };
            timeout(Duration::from_secs(20), send.send(msg))
                .await
                .ok()?
                .ok()?;
        }
        Some(())
    };
    let reader = async {
        let mut wait = Duration::from_secs(15);
        while let Some(msg) = timeout(wait, recv.next()).await.ok()? {
            wait = Duration::from_secs(55);
            let received = msg.ok()?;
            match &received {
                Message::Close(_) => return None,
                Message::Text(s) if s.len() > MAX_CONTROL => return None,
                Message::Text(_) | Message::Binary(_) => tx
                    .send(Signal {
                        generation,
                        message: Ok(received),
                    })
                    .await
                    .ok()?,
                _ => {}
            }
        }
        Some(())
    };
    tokio::select! {res=writer=>res,res=reader=>res}
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    fn v4(port: u16) -> SocketAddr {
        (Ipv4Addr::LOCALHOST, port).into()
    }
    fn v6(port: u16) -> SocketAddr {
        (Ipv6Addr::LOCALHOST, port).into()
    }

    #[test]
    fn respects_resolver_order_and_deduplicates_both_families() {
        assert_eq!(
            ordered([v6(1), v6(1), v6(3), v4(2), v4(2), v4(4)]),
            [v6(1), v4(2), v6(3), v4(4)]
        );
        assert_eq!(ordered([v4(1), v4(3), v6(2)]), [v4(1), v6(2), v4(3)]);
        assert_eq!(ordered([v4(1), v4(1)]), [v4(1)]);
    }

    #[tokio::test]
    async fn http_replies_are_not_successful_signal_connections() {
        use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
        for (status, failure) in [
            ("200 OK", ConnectError::Upgrade),
            ("404 Not Found", ConnectError::Upgrade),
            ("429 Too Many Requests", ConnectError::Busy),
        ] {
            let listener = tokio::net::TcpListener::bind(v4(0)).await.unwrap();
            let url = format!("ws://{}/v1/ws", listener.local_addr().unwrap());
            let serve = async {
                let (mut stream, _) = listener.accept().await.unwrap();
                let mut lines = BufReader::new(&mut stream).lines();
                assert_eq!(
                    lines.next_line().await.unwrap().unwrap(),
                    "GET /v1/ws HTTP/1.1"
                );
                while let Some(line) = lines.next_line().await.unwrap() {
                    if line.is_empty() {
                        break;
                    }
                    assert!(!line.to_ascii_lowercase().starts_with("authorization:"));
                }
                let reply = format!("HTTP/1.1 {status}\r\nContent-Length: 0\r\n\r\n");
                stream.write_all(reply.as_bytes()).await.unwrap();
            };
            let (result, ()) = timeout(Duration::from_secs(3), async {
                tokio::join!(open(&url), serve)
            })
            .await
            .unwrap();
            assert_eq!(result.err(), Some(failure));
        }
    }

    #[tokio::test]
    async fn stalled_first_family_never_blocks_second_and_losing_attempt_is_dropped() {
        for (a, b) in [(v6(1), v4(2)), (v4(1), v6(2))] {
            let start = Instant::now();
            let guard = Arc::new(());
            let result = timeout(
                Duration::from_secs(3),
                race(vec![a, b], |addr| {
                    let held = guard.clone();
                    async move {
                        if addr == a {
                            let _held = held;
                            std::future::pending::<()>().await;
                        }
                        Ok(addr)
                    }
                }),
            )
            .await
            .unwrap();
            assert!(start.elapsed() >= Duration::from_millis(240));
            assert_eq!(result, Ok(b));
            assert_eq!(Arc::strong_count(&guard), 1);
        }
    }

    #[tokio::test]
    async fn tries_alternate_after_handshake_error_and_does_not_retry_rate_limits() {
        let result = race(vec![v4(1), v6(1)], |addr| async move {
            if addr.is_ipv4() {
                Err(ConnectError::Handshake)
            } else {
                Ok(addr)
            }
        })
        .await;
        assert_eq!(result, Ok(v6(1)));
        assert_eq!(
            race(vec![], |_| async { Ok(()) }).await,
            Err(ConnectError::Dns)
        );
        assert_eq!(
            race(vec![v6(1), v4(1)], |addr| async move {
                assert!(addr.is_ipv6());
                Err::<(), _>(ConnectError::Busy)
            })
            .await,
            Err(ConnectError::Busy)
        );
    }
}
