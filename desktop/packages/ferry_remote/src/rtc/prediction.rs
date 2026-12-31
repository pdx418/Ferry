//! A single extra ICE check is possible only on the coordinated path.
//! Never exchange a port range. All four destinations below are the two
//! existing STUN services seen from two independent local sockets.
use super::mapping::{sample, Measured};
use std::{net::SocketAddr, time::Duration};
use tokio::{
    net::UdpSocket,
    time::{timeout_at, Instant},
};

const WINDOW: Duration = Duration::from_millis(900);
pub(super) const FRESH: Duration = Duration::from_millis(1200);

fn stride(a: SocketAddr, b: SocketAddr) -> Option<i16> {
    if !a.is_ipv4() || a.ip() != b.ip() || a.port().min(b.port()) < 1024 {
        return None;
    }
    let delta = i32::from(b.port()) - i32::from(a.port());
    matches!(delta, -2 | -1 | 1 | 2).then_some(delta as i16)
}

fn next_slot([a, b, c, d]: [SocketAddr; 4]) -> Option<SocketAddr> {
    let step = stride(a, b)?;
    if stride(b, c)? != step || stride(c, d)? != step {
        return None;
    }
    let port = d.port().checked_add_signed(step)?;
    (port >= 1024).then_some(SocketAddr::new(d.ip(), port))
}

/// The first two allocations have already been observed twice each.
/// Require two more in order and confirm both with fresh transaction IDs.
/// A missing or inconsistent sample only removes the optional check.
pub(super) async fn confirm(first: &Measured) -> Option<SocketAddr> {
    let [a, b] = first.endpoints;
    stride(a, b)?;
    let [left, right] = first.targets;
    if left == right {
        return None;
    }
    let limit = Instant::now() + WINDOW;
    let socket = timeout_at(
        limit,
        UdpSocket::bind((first.socket.local_addr().ok()?.ip(), 0)),
    )
    .await
    .ok()?
    .ok()?;
    let [Some(c)] = sample(&socket, &[left], WINDOW, 1, limit).await? else {
        return None;
    };
    if stride(b, c) != stride(a, b) {
        return None;
    }
    let [Some(d)] = sample(&socket, &[right], WINDOW, 1, limit).await? else {
        return None;
    };
    let slot = next_slot([a, b, c, d])?;
    let again = sample(&socket, &first.targets, WINDOW, 1, limit).await?;
    (again == [Some(c), Some(d)]).then_some(slot)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    fn ports(p: [u16; 4]) -> [SocketAddr; 4] {
        p.map(|n| SocketAddr::from((Ipv4Addr::LOCALHOST, n)))
    }

    #[test]
    fn one_bounded_check_only_for_four_ordered_observations() {
        for step in [-2i16, -1, 1, 2] {
            let series = [0, 1, 2, 3].map(|n| 40000u16.checked_add_signed(step * n).unwrap());
            assert_eq!(
                next_slot(ports(series)).unwrap().port(),
                40000u16.checked_add_signed(4 * step).unwrap()
            );
        }
        for p in [
            [45000, 45001, 45004, 45005],
            [34000, 34001, 34002, 34002],
            [5000, 5002, 5003, 5005],
            [5000, 5001, 5000, 4999],
            [49000, 49003, 49006, 49009],
            [65532, 65533, 65534, 65535],
            [1027, 1026, 1025, 1024],
            [1023, 1024, 1025, 1026],
        ] {
            assert!(next_slot(ports(p)).is_none());
        }
        let mut split = ports([5000, 5001, 5002, 5003]);
        split[2].set_ip(Ipv4Addr::new(127, 0, 0, 2).into());
        assert!(next_slot(split).is_none());
    }
}
