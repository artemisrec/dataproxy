"""Rotate the phone's mobile-data IP and check it through the SOCKS5 proxy.

Starts a rotation with DataProxy's POST /rotate, polls GET /rotate until it
finishes, then fetches the public IP through the proxy itself and checks it
matches the new_ip the phone reported.

    python scripts/rotate.py 192.168.1.42 --user u --password p --times 10

Needs `requests[socks]`.
"""

import argparse
import sys
import time

import requests

ECHO_URL = "https://api.ipify.org"
POLL_INTERVAL_S = 2
POLL_TIMEOUT_S = 180


def ip_through_proxy(host: str, socks_port: int, user: str, password: str) -> str:
    auth = f"{user}:{password}@" if user else ""
    proxy = f"socks5h://{auth}{host}:{socks_port}"
    return requests.get(ECHO_URL, proxies={"https": proxy}, timeout=20).text.strip()


def wait_for_result(url: str, auth: tuple[str, str] | None, rotation_id: int) -> dict:
    """Poll GET /rotate until this rotation finished. Airplane mode takes the
    phone's Wi-Fi down for a few seconds, so connection errors are expected."""
    deadline = time.monotonic() + POLL_TIMEOUT_S
    while time.monotonic() < deadline:
        time.sleep(POLL_INTERVAL_S)
        try:
            body = requests.get(url, auth=auth, timeout=5).json()
        except requests.exceptions.ConnectionError:
            continue
        except requests.exceptions.Timeout:
            continue
        if body["id"] == rotation_id and not body["rotating"]:
            return body
    raise TimeoutError(f"rotation {rotation_id} did not finish within {POLL_TIMEOUT_S}s")


def rotate_once(args: argparse.Namespace) -> bool:
    started = time.monotonic()
    url = f"http://{args.host}:{args.control_port}/rotate"
    auth = (args.user, args.password) if args.user else None
    resp = requests.post(url, auth=auth, timeout=10)
    if resp.status_code != 202:
        print(f"HTTP {resp.status_code}: {resp.json()['error']}")
        return False
    body = wait_for_result(url, auth, resp.json()["id"])
    if "new_ip" not in body:
        print(f"failed: {body['error']}")
        return False
    seen = ip_through_proxy(args.host, args.socks_port, args.user, args.password)
    changed = body["new_ip"] != body["old_ip"]
    matches = seen == body["new_ip"]
    print(
        f"{body['old_ip']} -> {body['new_ip']}  attempts={body['attempts']}"
        f"  phone={body['seconds']:.1f}s  total={time.monotonic() - started:.1f}s"
        f"  via-socks={seen}  {'ok' if changed and matches else 'FAIL'}"
    )
    return changed and matches


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("host", help="the phone's Wi-Fi address")
    parser.add_argument("--user", default="")
    parser.add_argument("--password", default="")
    parser.add_argument("--socks-port", type=int, default=1080)
    parser.add_argument("--control-port", type=int, default=1081)
    parser.add_argument("--times", type=int, default=1)
    args = parser.parse_args()
    results = [rotate_once(args) for _ in range(args.times)]
    print(f"{sum(results)}/{len(results)} rotations changed the IP and matched through SOCKS")
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main())
