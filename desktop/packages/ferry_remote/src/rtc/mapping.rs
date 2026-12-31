//! Compare two observations of one UDP socket. ICE gathers each server
//! reflexive candidate on a separate socket, so their ports aren't comparable.
//! Only repeatable, distinct endpoints can pass this socket to the same dial's
//! optional coordinated path. No address is stored in the diagnostic result.
use super::STUN_URLS;
use std::{
    net::{Ipv4Addr, SocketAddr},
    time::Duration,
};
use tokio::{
    net::{lookup_host, UdpSocket},
    time::{timeout_at, Instant},
};
use webrtc::stun::{
    agent::TransactionId,
    attributes::ATTR_XORMAPPED_ADDRESS,
    message::{Getter, Message, BINDING_REQUEST, BINDING_SUCCESS},
    xoraddr::XorMappedAddress,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Mapping {
    Same,
    PortChanged,
    AddressChanged,
    Unstable,
    Insufficient,
}

impl Mapping {
    pub fn varies(self) -> bool {
        matches!(
            self,
            Self::PortChanged | Self::AddressChanged | Self::Unstable
        )
    }
}

async fn resolve(url: &str) -> Option<SocketAddr> {
    lookup_host(url.strip_prefix("stun:")?)
        .await
        .ok()?
        .find(SocketAddr::is_ipv4)
}

pub(super) struct Measured {
    pub socket: UdpSocket,
    pub targets: [SocketAddr; 2],
    pub endpoints: [SocketAddr; 2],
    pub observed: Instant,
}

pub(super) async fn measure() -> (Mapping, Option<Measured>) {
    let deadline = Instant::now() + Duration::from_secs(4);
    let Ok(Some((socket, targets))) = timeout_at(deadline, async {
        let (a, b) = tokio::join!(resolve(STUN_URLS[0]), resolve(STUN_URLS[1]));
        let targets = [a?, b?];
        let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).await.ok()?;
        Some((socket, targets))
    })
    .await
    else {
        return (Mapping::Insufficient, None);
    };
    measure_on(socket, targets, deadline).await
}

pub(super) async fn measure_on(
    socket: UdpSocket,
    targets: [SocketAddr; 2],
    deadline: Instant,
) -> (Mapping, Option<Measured>) {
    let (result, verified) = compare(&socket, targets, Duration::from_millis(1100), deadline)
        .await
        .unwrap_or((Mapping::Insufficient, None));
    let measured = verified.map(|endpoints| Measured {
        socket,
        targets,
        endpoints,
        observed: Instant::now(),
    });
    (result, measured)
}

fn observation(data: &[u8], request: &Message) -> Option<SocketAddr> {
    let mut reply = Message::new();
    reply.unmarshal_binary(data).ok()?;
    if reply.typ != BINDING_SUCCESS
        || reply.transaction_id != request.transaction_id
        || reply.get(ATTR_XORMAPPED_ADDRESS).ok()?.len() != 8
    {
        return None;
    }
    let mut mapped = XorMappedAddress::default();
    mapped.get_from(&reply).ok()?;
    if !mapped.ip.is_ipv4()
        || mapped.ip.is_unspecified()
        || mapped.ip.is_multicast()
        || mapped.port == 0
    {
        return None;
    }
    Some(SocketAddr::new(mapped.ip, mapped.port))
}

async fn compare(
    socket: &UdpSocket,
    targets: [SocketAddr; 2],
    wait: Duration,
    deadline: Instant,
) -> Option<(Mapping, Option<[SocketAddr; 2]>)> {
    if targets[0] == targets[1] {
        return None;
    }
    let [Some(a), Some(b)] = sample(socket, &targets, wait, 2, deadline).await? else {
        return None;
    };
    // Re-check on this socket with new transaction IDs. A delayed copy of a
    // first reply must never establish repeatability. Missing repeats do not
    // erase an actual observation or count as evidence of instability.
    let again = sample(socket, &targets, wait, 1, deadline)
        .await
        .unwrap_or_default();
    let result = if again[0].is_some_and(|x| x != a) || again[1].is_some_and(|x| x != b) {
        Mapping::Unstable
    } else if a.ip() != b.ip() {
        Mapping::AddressChanged
    } else if a.port() != b.port() {
        Mapping::PortChanged
    } else {
        Mapping::Same
    };
    // A single observation is enough for the UI, never for reusing a socket.
    let verified = (matches!(result, Mapping::PortChanged | Mapping::AddressChanged)
        && again == [Some(a), Some(b)])
    .then_some([a, b]);
    Some((result, verified))
}

pub(super) async fn sample<const N: usize>(
    socket: &UdpSocket,
    targets: &[SocketAddr; N],
    wait: Duration,
    attempts: usize,
    deadline: Instant,
) -> Option<[Option<SocketAddr>; N]> {
    let mut requests: [_; N] = std::array::from_fn(|_| Message::new());
    for request in &mut requests {
        request
            .build(&[Box::new(BINDING_REQUEST), Box::new(TransactionId::new())])
            .ok()?;
    }
    let mut seen = [None; N];
    let mut buf = [0u8; 2048];
    // Retry only missing replies, with the same transaction and source port.
    for _ in 0..attempts {
        for (i, target) in targets.iter().enumerate() {
            if seen[i].is_some() {
                continue;
            }
            if Instant::now() >= deadline
                || !matches!(
                    timeout_at(deadline, socket.send_to(&requests[i].raw, target)).await,
                    Ok(Ok(_))
                )
            {
                return Some(seen);
            }
        }
        let receive = async {
            while let Ok((len, from)) = socket.recv_from(&mut buf).await {
                let Some(i) = targets.iter().position(|t| *t == from) else {
                    continue;
                };
                if seen[i].is_none() {
                    seen[i] = observation(&buf[..len], &requests[i]);
                }
                if seen.iter().all(Option::is_some) {
                    break;
                }
            }
        };
        // Return partial results on deadline. Cancelling compare() here
        // would also discard the two observations from the first round.
        if timeout_at(deadline.min(Instant::now() + wait), receive)
            .await
            .is_ok()
            || Instant::now() >= deadline
        {
            break;
        }
    }
    Some(seen)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::time::timeout;

    async fn observe(
        socket: &UdpSocket,
        targets: [SocketAddr; 2],
        wait: Duration,
    ) -> Option<Mapping> {
        compare(
            socket,
            targets,
            wait,
            Instant::now() + Duration::from_secs(3),
        )
        .await
        .map(|(result, _)| result)
    }

    async fn socket() -> UdpSocket {
        UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap()
    }
    async fn request(socket: &UdpSocket) -> (SocketAddr, Message) {
        let mut data = [0; 512];
        let (len, from) = socket.recv_from(&mut data).await.unwrap();
        let mut msg = Message::new();
        msg.unmarshal_binary(&data[..len]).unwrap();
        assert_eq!(msg.typ, BINDING_REQUEST);
        assert_eq!(len, 20); // Nothing beyond the STUN header.
        (from, msg)
    }
    fn reply(msg: Message, addr: &str) -> Vec<u8> {
        let addr: SocketAddr = addr.parse().unwrap();
        let mut out = Message::new();
        out.build(&[
            Box::new(msg),
            Box::new(BINDING_SUCCESS),
            Box::new(XorMappedAddress {
                ip: addr.ip(),
                port: addr.port(),
            }),
        ])
        .unwrap();
        out.raw
    }

    async fn simulate(second: Option<&str>) -> Option<Mapping> {
        let (a, b, client) = (socket().await, socket().await, socket().await);
        let targets = [a.local_addr().unwrap(), b.local_addr().unwrap()];
        let responder = async {
            let (from_a, one) = request(&a).await;
            let (from_b, two) = request(&b).await;
            assert_eq!(from_a, from_b);
            assert_ne!(one.transaction_id, two.transaction_id);
            let first = reply(one, "192.0.2.1:3478");
            let other = reply(two, second.unwrap_or("192.0.2.2:9999"));
            // A duplicate, cross-wired transaction and truncated datagram
            // must never count as a second observation.
            b.send_to(&first, from_b).await.unwrap();
            b.send_to(&other[..12], from_b).await.unwrap();
            a.send_to(&first, from_a).await.unwrap();
            a.send_to(&first, from_a).await.unwrap();
            socket().await.send_to(&other, from_b).await.unwrap();
            if second.is_some() {
                let (retry_from, retry) = request(&b).await;
                assert_eq!(from_b, retry_from);
                assert_eq!(
                    observation(&other, &retry),
                    second.map(|s| s.parse().unwrap())
                );
                b.send_to(&other, retry_from).await.unwrap();
            }
        };
        timeout(Duration::from_secs(3), async {
            tokio::join!(
                observe(&client, targets, Duration::from_millis(150)),
                responder
            )
            .0
        })
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn compares_both_address_and_port_on_one_socket() {
        assert_eq!(simulate(Some("192.0.2.1:3478")).await, Some(Mapping::Same));
        assert_eq!(
            simulate(Some("192.0.2.1:3479")).await,
            Some(Mapping::PortChanged)
        );
        assert_eq!(
            simulate(Some("192.0.2.2:3478")).await,
            Some(Mapping::AddressChanged)
        );
    }

    #[tokio::test]
    async fn repeated_targets_need_fresh_replies_from_the_same_socket() {
        let (a, b, client) = (socket().await, socket().await, socket().await);
        let targets = [a.local_addr().unwrap(), b.local_addr().unwrap()];
        let responder = async {
            for endpoint in [&a, &b] {
                let (from, msg) = request(endpoint).await;
                assert_eq!(from, client.local_addr().unwrap());
                endpoint
                    .send_to(&reply(msg, "192.0.2.1:3478"), from)
                    .await
                    .unwrap();
            }
            let (from, msg) = request(&a).await;
            assert_eq!(from, client.local_addr().unwrap());
            a.send_to(&reply(msg, "192.0.2.1:3500"), from)
                .await
                .unwrap();
            // The repeat at the other target can be lost.
        };
        let result = timeout(Duration::from_secs(3), async {
            tokio::join!(
                observe(&client, targets, Duration::from_millis(180)),
                responder
            )
            .0
        })
        .await
        .unwrap();
        assert_eq!(result, Some(Mapping::Unstable));
    }

    #[tokio::test]
    async fn one_server_or_unmatched_responses_are_insufficient() {
        assert_eq!(simulate(None).await, None);
        let client = socket().await;
        let one = client.local_addr().unwrap();
        assert_eq!(observe(&client, [one; 2], Duration::ZERO).await, None);
    }

    #[tokio::test]
    async fn deadline_during_repeat_preserves_first_two_observations() {
        let (a, b, client) = (socket().await, socket().await, socket().await);
        let targets = [a.local_addr().unwrap(), b.local_addr().unwrap()];
        let responder = async {
            for (endpoint, addr) in [(&a, "192.0.2.1:3400"), (&b, "192.0.2.1:3500")] {
                let (from, msg) = request(endpoint).await;
                endpoint.send_to(&reply(msg, addr), from).await.unwrap();
            }
            // The repeat is sent but neither reply makes the deadline.
            let _ = request(&a).await;
        };
        let deadline = Instant::now() + Duration::from_millis(400);
        let actual = timeout(Duration::from_secs(2), async {
            tokio::join!(
                compare(&client, targets, Duration::from_secs(3), deadline),
                responder
            )
            .0
        })
        .await
        .unwrap();
        assert_eq!(actual, Some((Mapping::PortChanged, None)));
    }
}
