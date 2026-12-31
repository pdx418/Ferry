"""Check the OS loopback first, then the original Rust tests. No phone, LAN scan or pairing."""
import argparse
import errno
from pathlib import Path
import socket
import subprocess
import sys

DESKTOP = Path(__file__).resolve().parents[1] / "desktop"
SUITES = ("hash", "internal_server", "v2_server", "v2_tls_pinning", "v2_web_send", "event_backpressure")
BLOCKED = {
    errno.EACCES, errno.EPERM, errno.EAFNOSUPPORT, errno.EADDRNOTAVAIL, errno.ENETUNREACH,
    10013, 10047, 10049, 10051,
}


def echo(family, host):
    with socket.socket(family, socket.SOCK_STREAM) as server:
        server.settimeout(3)
        server.bind((host, 0))
        server.listen(1)
        with socket.socket(family, socket.SOCK_STREAM) as client:
            client.settimeout(3)
            client.connect(server.getsockname())
            peer, _ = server.accept()
            with peer:
                peer.settimeout(3)
                client.sendall(b"F")
                if peer.recv(1) != b"F":
                    raise RuntimeError("loopback data mismatch")
                peer.sendall(b"Y")
                if client.recv(1) != b"Y":
                    raise RuntimeError("loopback echo mismatch")


def probe():
    echo(socket.AF_INET, "127.0.0.1")
    print("PASS  OS IPv4 127.0.0.1", flush=True)
    try:
        echo(socket.AF_INET6, "::1")
    except OSError as error:
        code = getattr(error, "winerror", None) or error.errno
        if code not in BLOCKED:
            raise
        print(f"BLOCKED  OS IPv6 ::1 (socket error {code}). IPv6 registration unverified.", flush=True)
        return False
    print("PASS  OS IPv6 ::1", flush=True)
    return True


def commands(ipv6, offline):
    cmd = ["cargo", "test", "--locked"] + (["--offline"] if offline else [])
    yield cmd + [
        "--lib", "-p", "localsend", "-p", "rust_lib_localsend_app", "-p", "ferry_remote", "--features", "localsend/full",
        "--", "--skip", "lists_paired_devices_without_error", "--test-threads=2",
    ]
    tests = cmd + ["-p", "localsend", "--features", "full"]
    for suite in SUITES:
        tests.extend(["--test", suite])
    tests.extend(["--", "--skip", "subnet_scan_finishes_when_events_are_not_consumed", "--test-threads=2"])
    if not ipv6:
        tests.extend(["--skip", "test_register_over_ipv6"])
    yield tests


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--probe-only", action="store_true", help="Check system TCP loopback without Cargo.")
    parser.add_argument("--offline", action="store_true", help="Use cached Cargo dependencies.")
    parser.add_argument("--allow-blocked-ipv6", action="store_true",
                        help="Allow an unavailable OS IPv6 loopback. Does not mask any Rust failure.")
    args = parser.parse_args()
    ipv6 = probe()
    if not args.probe_only:
        for command in commands(ipv6, args.offline):
            subprocess.run(command, check=True, cwd=DESKTOP)
    if not ipv6:
        print("INCOMPLETE  Run again on a host with IPv6 loopback enabled.")
        return 0 if args.allow_blocked_ipv6 else 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
