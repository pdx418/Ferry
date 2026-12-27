use super::ClientError;
use reqwest::{Client, ClientBuilder};

/// Both pools are built with the same certificate, verifier, timeout and redirect policy.
pub(super) struct PeerClient {
    default: Client,
    #[cfg(windows)]
    build: Box<dyn Fn() -> ClientBuilder + Send + Sync>,
    #[cfg(windows)]
    direct: std::sync::Mutex<Option<(std::net::Ipv4Addr, Client)>>,
}

impl PeerClient {
    pub(super) fn new(
        build: impl Fn() -> ClientBuilder + Send + Sync + 'static,
    ) -> Result<Self, ClientError> {
        Ok(Self {
            default: build().build()?,
            #[cfg(windows)]
            build: Box::new(build),
            #[cfg(windows)]
            direct: std::sync::Mutex::new(None),
        })
    }

    pub(super) fn for_peer(&self, host: &str) -> Result<Client, ClientError> {
        #[cfg(windows)]
        if let Some(source) = route::lan_source(host) {
            let mut cache = self.direct.lock().unwrap_or_else(|e| e.into_inner());
            if let Some((ip, client)) = &*cache {
                if *ip == source {
                    return Ok(client.clone());
                }
            }
            let client = (self.build)()
                .local_address(std::net::IpAddr::V4(source))
                .build()?;
            *cache = Some((source, client.clone()));
            return Ok(client);
        }
        #[cfg(not(windows))]
        let _ = host;
        Ok(self.default.clone())
    }
}

#[cfg(any(windows, test))]
mod route {
    use std::net::Ipv4Addr;

    // A normal Windows route (including an intentional VPN route) stays unchanged.
    // The Meta/Mihomo TUN uses 198.18.0.0/15 even for off-subnet campus peers.
    fn proxy_route(source: Ipv4Addr) -> bool {
        matches!(source.octets(), [198, 18 | 19, _, _])
    }

    fn choose(peer: Ipv4Addr, links: &[(Ipv4Addr, Ipv4Addr)]) -> Option<Ipv4Addr> {
        if !peer.is_private() || links.iter().any(|(ip, _)| *ip == peer) {
            return None;
        }
        let mut best = None;
        let mut longest = 0;
        for &(ip, mask) in links {
            let matching_bits = if ip & mask == peer & mask {
                mask.to_bits().count_ones()
            } else {
                0
            };
            if matching_bits > longest {
                best = Some(ip);
                longest = matching_bits;
            } else if matching_bits == longest && best != Some(ip) {
                best = None;
            }
        }
        // Across subnets, only select a physical source if it is unambiguous.
        best.or(match links {
            [(ip, _)] => Some(*ip),
            _ => None,
        })
    }

    #[cfg(windows)]
    pub(super) fn lan_source(host: &str) -> Option<Ipv4Addr> {
        use crate::util::interface::{is_virtual_interface_name, is_virtual_or_proxy_ipv4};
        use std::net::{SocketAddr, UdpSocket};
        use std::sync::Mutex;
        use std::time::{Duration, Instant};

        let peer = host.parse::<Ipv4Addr>().ok()?;
        if !peer.is_private() {
            return None;
        }
        // A UDP connect asks Winsock for the selected source without sending any datagrams.
        let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).ok()?;
        socket.connect((peer, 53317)).ok()?;
        let SocketAddr::V4(local) = socket.local_addr().ok()? else {
            return None;
        };
        if !proxy_route(*local.ip()) {
            return None;
        }

        // A discovery burst may contain many requests. Enumerate once per burst,
        // while still following Wi-Fi / Ethernet changes on a long-lived client.
        struct Snapshot {
            at: Instant,
            links: Vec<(Ipv4Addr, Ipv4Addr)>,
        }
        static CACHE: Mutex<Option<Snapshot>> = Mutex::new(None);
        let mut entry = CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(cached) = &*entry {
            if cached.at.elapsed() < Duration::from_secs(2) {
                return choose(peer, &cached.links);
            }
        }
        let mut links = Vec::new();
        for adapter in if_addrs::get_if_addrs().ok()? {
            if adapter.oper_status != if_addrs::IfOperStatus::Up
                || adapter.is_p2p
                || is_virtual_interface_name(&adapter.name)
            {
                continue;
            }
            if let if_addrs::IfAddr::V4(addr) = adapter.addr {
                if addr.ip.is_private() && !is_virtual_or_proxy_ipv4(addr.ip) {
                    links.push((addr.ip, addr.netmask));
                }
            }
        }
        let selected = choose(peer, &links);
        *entry = Some(Snapshot { at: Instant::now(), links });
        selected
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn only_intercept_the_proxy_address_range() {
            for ip in ["198.18.0.1", "198.19.255.254"] {
                assert!(proxy_route(ip.parse().unwrap()));
            }
            for ip in ["198.17.0.1", "198.20.0.1", "127.0.0.1", "172.22.10.56", "100.64.0.1"] {
                assert!(!proxy_route(ip.parse().unwrap()));
            }
        }

        #[test]
        fn campus_cross_subnet_and_multiple_networks() {
            let phone = Ipv4Addr::new(172, 25, 8, 9);
            let ethernet = Ipv4Addr::new(172, 22, 10, 8);
            let mask = Ipv4Addr::new(255, 255, 255, 0);
            let mut links = vec![(ethernet, mask)];
            assert_eq!(choose(phone, &links), Some(ethernet));
            assert_eq!(choose(ethernet, &links), None);
            assert_eq!(choose(Ipv4Addr::new(203, 0, 113, 1), &links), None);
            assert_eq!(choose(phone, &[]), None);
            links.push((Ipv4Addr::new(192, 168, 0, 2), mask));
            assert_eq!(choose(phone, &links), None);
            let wifi = Ipv4Addr::new(172, 25, 8, 5);
            links.push((wifi, mask));
            assert_eq!(choose(phone, &links), Some(wifi));
        }
    }
}
