// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
//! Enumeration and filtering of the local network interfaces.

use std::net::{IpAddr, Ipv4Addr};

/// Restricts the network interfaces that are used.
///
/// Filters are matched against every address of an interface. A `*` matches one
/// or more characters that are not a `.`, so `192.168.1.*` matches
/// `192.168.1.42` but not `192.168.10.1`.
#[derive(Clone, Debug, Default)]
pub struct InterfaceFilter {
    /// When set, only interfaces with a matching address are used.
    pub whitelist: Option<Vec<String>>,

    /// When set, interfaces with a matching address are skipped.
    pub blacklist: Option<Vec<String>>,
}

impl InterfaceFilter {
    /// Returns `true` when an interface with the given addresses must not be used.
    pub fn is_ignored(&self, addresses: &[IpAddr]) -> bool {
        if let Some(whitelist) = &self.whitelist {
            if !any_address_matches(addresses, whitelist) {
                return true;
            }
        }

        if let Some(blacklist) = &self.blacklist {
            if any_address_matches(addresses, blacklist) {
                return true;
            }
        }

        false
    }
}

/// Returns `true` when at least one of `addresses` matches at least one of `patterns`.
fn any_address_matches(addresses: &[IpAddr], patterns: &[String]) -> bool {
    addresses.iter().any(|address| {
        let address = address.to_string();
        patterns
            .iter()
            .any(|pattern| matches_ip_filter(pattern, &address))
    })
}

/// Matches the whole address against a filter pattern.
fn matches_ip_filter(pattern: &str, address: &str) -> bool {
    match pattern.split_once('*') {
        None => pattern == address,
        Some((prefix, rest)) => {
            let Some(remainder) = address.strip_prefix(prefix) else {
                return false;
            };

            // `*` must consume at least one character and may not cross a `.`.
            let max_len = remainder
                .find('.')
                .unwrap_or(remainder.len())
                .min(remainder.len());

            (1..=max_len).any(|len| matches_ip_filter(rest, &remainder[len..]))
        }
    }
}

/// A local IPv4 address that a multicast socket can be bound to.
#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct LocalInterfaceV4 {
    /// The name of the interface, only used for logging.
    pub(crate) name: String,

    /// The IPv4 address of the interface, used to join the multicast group.
    pub(crate) address: Ipv4Addr,
}

/// A local interface that an IPv6 multicast socket can be bound to.
///
/// IPv6 group membership is joined per interface rather than per address, so a
/// single socket per interface covers all of its IPv6 addresses.
#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct LocalInterfaceV6 {
    /// The name of the interface, only used for logging.
    pub(crate) name: String,

    /// The index of the interface, used to join the multicast group.
    pub(crate) index: u32,
}

/// The local network interfaces that multicast sockets can be bound to.
pub(crate) struct LocalInterfaces {
    /// One entry per IPv4 address of an interface.
    pub(crate) v4: Vec<LocalInterfaceV4>,

    /// One entry per interface that has at least one IPv6 address.
    pub(crate) v6: Vec<LocalInterfaceV6>,
}

/// Returns `true` when `ip` belongs to a loopback, APIPA/link-local, or proxy
/// TUN range (e.g. Clash / Mihomo `198.18.0.0/15`).
pub fn is_virtual_or_proxy_ipv4(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    a == 127 || (a == 169 && b == 254) || (a == 198 && (b == 18 || b == 19))
}

/// Returns `true` when an interface name matches common proxy, VPN, VM, or
/// Bluetooth PAN virtual adapters.
pub fn is_virtual_interface_name(name: &str) -> bool {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return false;
    }
    if trimmed.contains("蓝牙") {
        return true;
    }

    let lower = trimmed.to_ascii_lowercase();
    if lower.contains("sing-box") || lower.contains("hyper-v") {
        return true;
    }

    for token in lower.split(|c: char| !c.is_ascii_alphanumeric()) {
        if token.is_empty() {
            continue;
        }
        if matches!(
            token,
            "meta"
                | "clash"
                | "mihomo"
                | "singbox"
                | "wintun"
                | "v2ray"
                | "flclash"
                | "nekobox"
                | "shadowsocks"
                | "surge"
                | "wireguard"
                | "tailscale"
                | "zerotier"
                | "vethernet"
                | "wsl"
                | "hyperv"
                | "vmware"
                | "virtualbox"
                | "openvpn"
                | "nordlynx"
                | "radmin"
                | "hamachi"
                | "bluetooth"
                | "loopback"
                | "pseudo"
        ) {
            return true;
        }

        // Prefix + optional digits: tun0, utun3, tap0, wg0, vmnet8, vboxnet0, docker0
        for prefix in ["utun", "tun", "tap", "wg", "vmnet", "vboxnet", "docker"] {
            if let Some(rest) = token.strip_prefix(prefix) {
                if rest.is_empty() || rest.bytes().all(|b| b.is_ascii_digit()) {
                    return true;
                }
            }
        }
    }

    false
}

/// Returns the addresses of all non-loopback interfaces that pass `filter`.
pub(crate) fn local_interfaces(filter: &InterfaceFilter) -> std::io::Result<LocalInterfaces> {
    struct Entry {
        name: String,
        index: Option<u32>,
        addresses: Vec<IpAddr>,
    }

    // Filters apply to an interface as a whole, so all of its addresses have to
    // be known before any of them can be accepted.
    let mut by_name: Vec<Entry> = Vec::new();
    for interface in if_addrs::get_if_addrs()? {
        if interface.is_loopback() {
            continue;
        }
        // On Windows, unplugged Ethernet / disconnected Wi-Fi adapters still
        // keep cached IPv4 addresses with `OperStatus != Up`; skip them so
        // discovery only binds active links (e.g. USB tethering `以太网 3`).
        if interface.oper_status != if_addrs::IfOperStatus::Up {
            tracing::debug!(
                "Skipping non-up network interface {} ({:?}, status={:?})",
                interface.name,
                interface.ip(),
                interface.oper_status
            );
            continue;
        }
        if filter.whitelist.is_none() && interface.is_p2p {
            tracing::info!(
                "Skipping point-to-point/tunnel interface {} ({:?}) for multicast discovery",
                interface.name,
                interface.ip()
            );
            continue;
        }

        match by_name
            .iter_mut()
            .find(|entry| entry.name == interface.name)
        {
            Some(entry) => {
                entry.index = entry.index.or(interface.index);
                entry.addresses.push(interface.ip());
            }
            None => by_name.push(Entry {
                name: interface.name.clone(),
                index: interface.index,
                addresses: vec![interface.ip()],
            }),
        }
    }

    let kept: Vec<Entry> = by_name
        .into_iter()
        .filter(|entry| {
            if filter.is_ignored(&entry.addresses) {
                tracing::debug!(
                    "Ignoring network interface {} ({:?})",
                    entry.name,
                    entry.addresses
                );
                false
            } else {
                true
            }
        })
        .collect();

    Ok(select_local_interfaces(
        kept.into_iter()
            .map(|e| (e.name, e.index, e.addresses))
            .collect(),
        filter.whitelist.is_some(),
    ))
}

fn select_local_interfaces(
    entries: Vec<(String, Option<u32>, Vec<IpAddr>)>,
    respect_explicit_whitelist: bool,
) -> LocalInterfaces {
    let build = |skip_virtual: bool| -> LocalInterfaces {
        let mut result = LocalInterfaces {
            v4: Vec::new(),
            v6: Vec::new(),
        };
        for (name, index, addresses) in &entries {
            if skip_virtual && is_virtual_interface_name(name) {
                tracing::info!(
                    "Skipping virtual/proxy interface {} ({:?}) for multicast discovery",
                    name,
                    addresses
                );
                continue;
            }

            let mut has_physical_v4 = false;
            let mut has_v6 = false;
            for address in addresses {
                match address {
                    IpAddr::V4(v4) => {
                        if skip_virtual && is_virtual_or_proxy_ipv4(*v4) {
                            tracing::info!(
                                "Skipping virtual/proxy IPv4 {} on interface {} for multicast discovery",
                                v4,
                                name
                            );
                            continue;
                        }
                        has_physical_v4 = true;
                        result.v4.push(LocalInterfaceV4 {
                            name: name.clone(),
                            address: *v4,
                        });
                    }
                    IpAddr::V6(_) => has_v6 = true,
                }
            }

            // When skipping virtual adapters, only attach IPv6 multicast on interfaces
            // that are not virtual-only (avoids Tailscale/TUN IPv6 send errors).
            let allow_v6 = !skip_virtual || has_physical_v4 || !addresses.iter().any(|a| matches!(a, IpAddr::V4(_)));
            if has_v6 && allow_v6 {
                match index {
                    Some(index) => result.v6.push(LocalInterfaceV6 {
                        name: name.clone(),
                        index: *index,
                    }),
                    None => tracing::debug!(
                        "Interface {} has no index, not using it for IPv6 multicast",
                        name
                    ),
                }
            }
        }
        result
    };

    if respect_explicit_whitelist {
        return build(false);
    }

    let physical = build(true);
    if !physical.v4.is_empty() || !physical.v6.is_empty() {
        return physical;
    }

    build(false)
}

/// The IPv4 addresses of all usable (non-loopback, unfiltered) local
/// interfaces, e.g. the subnets to fall back-scan when multicast is silent.
pub fn local_interface_addresses(filter: &InterfaceFilter) -> std::io::Result<Vec<Ipv4Addr>> {
    Ok(local_interfaces(filter)?
        .v4
        .into_iter()
        .map(|interface| interface.address)
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(address: &str) -> IpAddr {
        address.parse().unwrap()
    }

    #[test]
    fn test_exact_pattern() {
        assert!(matches_ip_filter("192.168.1.42", "192.168.1.42"));
        assert!(!matches_ip_filter("192.168.1.42", "192.168.1.43"));
    }

    #[test]
    fn test_wildcard_does_not_cross_dots() {
        assert!(matches_ip_filter("192.168.1.*", "192.168.1.42"));
        assert!(!matches_ip_filter("192.168.1.*", "192.168.1.42.1"));
        assert!(!matches_ip_filter("192.168.*", "192.168.1.42"));
        assert!(matches_ip_filter("192.168.*.42", "192.168.1.42"));
    }

    #[test]
    fn test_wildcard_requires_at_least_one_character() {
        assert!(!matches_ip_filter("192.168.1.*", "192.168.1."));
    }

    #[test]
    fn test_multiple_wildcards() {
        assert!(matches_ip_filter("192.*.*.42", "192.168.1.42"));
        assert!(!matches_ip_filter("192.*.*.42", "192.168.1.43"));
    }

    #[test]
    fn test_ipv6_wildcard() {
        assert!(matches_ip_filter("1::1:*:3", "1::1:2:3"));
        assert!(!matches_ip_filter("1::1:*:3", "1::1:2:4"));
    }

    #[test]
    fn test_no_filter_accepts_everything() {
        let filter = InterfaceFilter::default();
        assert!(!filter.is_ignored(&[ip("192.168.1.42")]));
    }

    #[test]
    fn test_whitelist_skips_non_matching_interfaces() {
        let filter = InterfaceFilter {
            whitelist: Some(vec!["192.168.1.*".to_string()]),
            blacklist: None,
        };

        assert!(!filter.is_ignored(&[ip("192.168.1.42")]));
        assert!(filter.is_ignored(&[ip("10.0.0.1")]));
        // A single matching address is enough to keep the interface.
        assert!(!filter.is_ignored(&[ip("10.0.0.1"), ip("192.168.1.42")]));
    }

    #[test]
    fn test_blacklist_skips_matching_interfaces() {
        let filter = InterfaceFilter {
            whitelist: None,
            blacklist: Some(vec!["10.0.0.*".to_string()]),
        };

        assert!(!filter.is_ignored(&[ip("192.168.1.42")]));
        assert!(filter.is_ignored(&[ip("10.0.0.1")]));
        // A single matching address is enough to drop the interface.
        assert!(filter.is_ignored(&[ip("192.168.1.42"), ip("10.0.0.1")]));
    }

    #[test]
    fn test_blacklist_wins_over_whitelist() {
        let filter = InterfaceFilter {
            whitelist: Some(vec!["192.168.*.*".to_string()]),
            blacklist: Some(vec!["192.168.1.*".to_string()]),
        };

        assert!(!filter.is_ignored(&[ip("192.168.2.42")]));
        assert!(filter.is_ignored(&[ip("192.168.1.42")]));
    }

    #[test]
    fn test_virtual_interface_and_proxy_ip_filtering() {
        assert!(is_virtual_or_proxy_ipv4(Ipv4Addr::new(198, 18, 0, 1)));
        assert!(is_virtual_or_proxy_ipv4(Ipv4Addr::new(198, 19, 255, 254)));
        assert!(is_virtual_or_proxy_ipv4(Ipv4Addr::new(169, 254, 12, 34)));
        assert!(is_virtual_or_proxy_ipv4(Ipv4Addr::new(127, 0, 0, 1)));
        assert!(!is_virtual_or_proxy_ipv4(Ipv4Addr::new(172, 22, 10, 56)));
        assert!(!is_virtual_or_proxy_ipv4(Ipv4Addr::new(192, 168, 1, 20)));

        assert!(is_virtual_interface_name("Meta"));
        assert!(is_virtual_interface_name("Tailscale"));
        assert!(is_virtual_interface_name("vEthernet (WSL)"));
        assert!(is_virtual_interface_name("蓝牙网络连接 2"));
        assert!(is_virtual_interface_name("utun3"));
        assert!(!is_virtual_interface_name("以太网"));
        assert!(!is_virtual_interface_name("WLAN"));

        let selected = select_local_interfaces(
            vec![
                ("Meta".into(), Some(57), vec![ip("198.18.0.1")]),
                (
                    "Tailscale".into(),
                    Some(8),
                    vec![ip("100.88.1.2"), ip("fd7a:115c:a1e0::1")],
                ),
                (
                    "以太网".into(),
                    Some(18),
                    vec![ip("172.22.10.56"), ip("fe80::1")],
                ),
            ],
            false,
        );
        assert_eq!(selected.v4.len(), 1);
        assert_eq!(selected.v4[0].address, Ipv4Addr::new(172, 22, 10, 56));
        assert_eq!(selected.v6.len(), 1);
        assert_eq!(selected.v6[0].name, "以太网");
    }

    #[test]
    fn test_select_local_interfaces_falls_back_when_only_virtual() {
        let selected = select_local_interfaces(
            vec![("Tailscale".into(), Some(8), vec![ip("100.88.1.2")])],
            false,
        );
        assert_eq!(selected.v4.len(), 1);
        assert_eq!(selected.v4[0].address, Ipv4Addr::new(100, 88, 1, 2));
    }
}
