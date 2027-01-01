# DataProxy call-in gateway protocol, version DPX1

A phone running DataProxy dials OUT to an ODI-side gateway (`phone_gateway` on
hzdocker4), so prod can use a phone behind NAT as a SOCKS5 proxy with an IP
rotation API. The phone side lives in github.com/Sir-MmD/dataproxy (our fork),
the gateway in artemisrec/odi. Both sides implement exactly this document.

## Transport

- Production: TLS to `phones.artemisrec.com:443`. Traefik on hzdocker4 has a
  TCP router (`HostSNI(phones.artemisrec.com)`, entrypoint `websecure`,
  certresolver `letsencrypt`) that terminates TLS and forwards plain TCP to
  the gateway's tunnel port (7000) on the compose network.
- Testing: plain TCP straight to the gateway's tunnel port. The phone setting
  is a URL: `tls://host:port` or `tcp://host:port` (the latter for tests only).
- The phone opens every tunnel socket on the Wi-Fi `Network` only
  (`wifiNetwork.socketFactory` / `bindSocket`), never cellular and never via
  `bindProcessToNetwork`. With no Wi-Fi the tunnel stays down and retries when
  Wi-Fi returns.
- All lines are ASCII, terminated by `\n`. Control messages are one JSON
  object per line.

## Enrollment (first launch)

1. On first launch the phone generates its own token: 32 random bytes from
   SecureRandom, base64url without padding, 43 chars. It stores it as
   `gateway_token` in dataproxy_prefs. It never changes unless the app's data
   is reset.
2. The phone opens a tunnel connection (same transport and Wi-Fi-only rule as
   CONTROL) and sends `DPX1 ENROLL <enroll_key> <token> <name>\n`.
   - `<enroll_key>` is one shared secret compiled into the APK as
     BuildConfig.GATEWAY_ENROLL_KEY. It comes from the gradle property
     `dataproxyEnrollKey` or the env var `DATAPROXY_ENROLL_KEY`, and is empty
     string when neither is set. Never put it in the source tree.
   - `<name>` matches `[a-z0-9-]{1,40}`: Build.MODEL lowercased with
     non-[a-z0-9] runs turned into '-', plus '-' and the last 6 hex chars of
     ANDROID_ID, trimmed to 40 chars (e.g. `pixel-4-3f9c21`).
3. The gateway answers `OK <phone_id>\n` and closes, or `ERR <reason>\n` and
   closes. Reasons: bad enroll key, bad name, name taken, revoked, enrollment
   disabled, enrollment limit.
4. ENROLL is idempotent for the same token. The phone sends ENROLL only while
   it has no remembered `gateway_phone_id`, and stores the id on OK.
5. Then the phone uses the normal `DPX1 CONTROL <token>`. If CONTROL answers
   `ERR bad token` and the token was self-generated, the phone clears
   `gateway_phone_id` and enrolls again with the same token. `ERR revoked` on
   CONTROL or ENROLL means the operator revoked this phone: show it and keep
   retrying at 60 s.
6. After any ERR on ENROLL the phone retries every 60 s, not on the normal
   1/2/4/5 s backoff.
7. With an empty compiled key the phone never sends ENROLL. The manual path
   stays: a token the user typed (`gateway_token_manual=true`) skips ENROLL.
   When a key is compiled in and the user has never set the switch,
   gateway_enabled defaults to true.

## Control connection (one per phone)

1. Phone sends `DPX1 CONTROL <token>\n`. `<token>` is the per-phone secret
   (43 chars base64url, 32 random bytes) shown once by `phone_proxy_add`.
2. Gateway answers `OK <phone_id> <session_id> <pool_size>\n` or
   `ERR <reason>\n` and closes. `session_id` is 32 hex chars, fresh per control
   connection. `pool_size` is how many idle data connections the phone keeps
   (default 4). A second control connection for the same phone replaces the
   first: the gateway closes the old one and its data connections.
3. Then JSON lines both ways:
   - `{"type":"ping"}` / `{"type":"pong"}`: either side sends a ping every
     20 s of silence; 60 s with nothing received means the link is dead
     (close and, on the phone, reconnect).
   - phone to gateway, right after OK: `{"type":"hello","app_version":"1.4",
     "public_ip":"1.2.3.4"|null,"carrier":"Hallon"|null,"tech":"LTE"|null,
     "last_rotation":<rotation result or null>}`
   - The phone may send `hello` again at any time on the same control connection, for example when its public IP becomes known or changes; the gateway takes the newest one.
   - gateway to phone: `{"type":"rotate","id":<int>}`
   - phone to gateway: `{"type":"rotate_started","id":N}` or
     `{"type":"rotate_refused","id":N,"error":"..."}` (a rotation already runs,
     or IpRotator.blocker() names a reason such as no way to switch airplane
     mode).
   - phone to gateway, when a rotation ends (on the same control connection if
     it survived, otherwise as `last_rotation` in the next hello):
     `{"type":"rotate_result","id":N,"old_ip":..,"new_ip":..,"attempts":..,
     "seconds":..}`, plus `"error":"..."` when it failed (same error texts as
     the phone's ControlServer GET /rotate). The phone keeps the last result
     and repeats it in every hello until a newer rotation replaces it; the
     gateway ignores a result whose id it already has.
   - Unknown `type` values are ignored by both sides (forward compatibility).

## Data connections (the idle pool)

1. Phone opens a connection and sends `DPX1 DATA <session_id>\n`.
2. Gateway answers `OK\n`, or `ERR <reason>\n` and closes (unknown or stale
   session).
3. The connection then idles in the gateway's pool. While idle the gateway
   sends a single `0x00` byte every 25 s; the phone discards `0x00` bytes.
4. To use it the gateway sends a single `0x01` byte, then the raw bytes of one
   SOCKS5 client connection, unmodified. The phone, on reading `0x01`, hands
   the socket to its existing `Socks5Connection` handler (cellular DNS,
   cellular-bound outbound sockets) with SOCKS auth treated as disabled (the
   tunnel is already authenticated), and immediately opens one new idle data
   connection to keep the pool at `pool_size`. From `0x01` on, the connection
   is a plain byte pipe both ways; closing either end closes the other.
5. UDP ASSOCIATE over the tunnel answers `REP_COMMAND_NOT_SUPPORTED`; BIND
   stays unsupported. CONNECT is the only command over the tunnel.
6. When the control connection drops, the gateway closes that session's idle
   data connections; claimed ones run until they end by themselves.

## Reconnect

- The phone reconnects the control connection after any drop with backoff
  1 s, 2 s, 4 s, then every 5 s, and immediately when Android reports Wi-Fi
  available again. An airplane-mode rotation drops Wi-Fi for 5-15 s; the
  reconnect after it is expected and carries the rotation result in hello.

## Gateway, bot-facing side (internal compose network only, no published port)

- SOCKS5 per phone on port `11000 + core_phoneproxy.id`. The gateway does not
  parse SOCKS: it accepts a TCP client, claims an idle data connection for
  that phone (waiting up to 10 s for one if the pool is empty), sends `0x01`
  and pipes bytes. No phone connected, or no data connection within 10 s:
  close the client.
- HTTP on port 10999, same JSON contract as the phone's own ControlServer, so
  `core/logic/phone_proxy_rotation.py` works unchanged:
  - `POST /phones/<id>/rotate` -> 202 `{"id":N,"rotating":true}`; 409
    `{"error":"a rotation is already running","id":N}`; 503
    `{"error":"phone is not connected"}` or the phone's rotate_refused error.
    The gateway waits up to 5 s for rotate_started/rotate_refused before
    answering.
  - `GET /phones/<id>/rotate` -> 200 `{"id":N,"rotating":bool,...}` with
    old_ip/new_ip/attempts/seconds or error once the result is in. While the
    phone is away mid-rotation it answers `rotating: true` (not a connection
    error). If the phone has not reported a result 120 s after
    rotate_started, the rotation ends with `"error":"phone did not come back"`.
  - `GET /phones` -> 200 list of `{id,name,connected,last_seen,public_ip,
    carrier,tech,idle_data_connections,rotating}` for debugging.
  - Basic auth headers from the existing client are accepted and ignored.
