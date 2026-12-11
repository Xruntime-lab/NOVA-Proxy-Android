# NOVA Proxy — VPN mode v1.4.0 (NOTES)

Version 1.4.0 / versionCode 140. Adds a system-wide VPN mode next to the
existing local-proxy mode. Proxy mode is untouched and still the default.

## VLESS endpoint — verified from the server source, not guessed

Source read: `~/workspace/proxy-bot-debug/main.py` (the main proxy bot).

- Host: `node18.botkeep.cloud` (PROXY_HOST env, default value)
- Public port: `61974` (PROXY_PORT env, single public port)
- Multiplexer on 0.0.0.0:61974 routes by first bytes: `GET /vmess` -> VMess
  internal 2097; any other `GET ...` (WebSocket upgrade) -> VLESS internal
  2096; other bytes (Telegram TLS) -> MTProto internal 61975.
- VLESS inbound (Xray, 127.0.0.1:2096): protocol vless, decryption none,
  network ws, path `/`. **Plain ws, NO TLS**
  (`encryption=none&security=none` in the bot's own vless:// links).
- Bot link format:
  `vless://{uuid}@{h}:{p}?encryption=none&security=none&type=ws&host={h}&path=%2F#{name}`
- Per-user UUIDs: `str(uuid.uuid4())` per user account (main.py lines 970,
  2831) — one UUID per user, issued when a VLESS/VMess service is created.
  The app ships with the UUID field EMPTY; each user must enter their own
  UUID from the proxy bot.

Defaults baked into the app (`VlessClient.DEFAULT_*`, also the
`AppSettings` defaults): host `node18.botkeep.cloud`, port `61974`,
path `/`.

## Files in this zip (repo-relative paths — copy over the repo, same as v1.3.2)

### New files
- `app/src/main/java/com/novaproxy/android/proxy/vpn/VlessClient.kt`
  VLESS-over-WebSocket client (version 0 header, UUID, TCP command,
  target host/port), `VpnConfig` data class, `parseUuid()`,
  `parseVlessLink()` for pasting a `vless://` link. One WS stream per TCP
  connection; the response header (`[version][addonLen][addon...]`) is
  stripped, the rest is raw payload.
- `app/src/main/java/com/novaproxy/android/proxy/vpn/TunTcpStack.kt`
  The user-space TCP/IP engine: `TunEngine` (TUN reader/timer threads),
  TCP state machine (SYN -> SYN-ACK -> relay -> FIN/RST, seq/ack,
  checksums, MSS 1400 clamping, retransmit RTO 500ms-2s up to 6 retries,
  120s idle timeout), DNS responder (UDP/53 answered via DoH, TTL 60),
  `VpnStatsSnapshot`.
- `app/src/main/java/com/novaproxy/android/proxy/vpn/NovaVpnService.kt`
  `VpnService` subclass: TUN 10.0.0.2/32, DNS 10.0.0.1, route 0.0.0.0/0,
  MTU 1500, foreground notification, `protect()` wiring for VLESS and DoH
  sockets, `onRevoke()` handling.

### Changed files
- `app/src/main/java/com/novaproxy/android/proxy/RawWebSocket.kt`
  Only addition: optional `protectSocket: ((Socket) -> Boolean)?` parameter
  on `connect()` (threaded through `connectTcpHappyEyeballs` ->
  `connectSingleTcp`, invoked right after `Socket()` creation and BEFORE
  `connect()`). No existing call site changes behaviour (default null).
- `app/src/main/java/com/novaproxy/android/proxy/DnsResolver.kt`
  Two additions: (1) `@Volatile var socketProtector` hook + a custom
  `SocketFactory` on the DoH OkHttp client that calls it on every created
  socket (read at creation time, so it works when set after the client was
  built); (2) `resolveViaDohOnly()` — DoH-only resolution with NO system
  fallback, for the VPN DNS handler (the system resolver would loop back
  through our own VPN DNS).
- `app/src/main/java/com/novaproxy/android/data/AppSettings.kt`
  New fields: `mode` ("proxy"|"vpn", default "proxy"), `vpnHost`,
  `vpnPort`, `vpnPath`, `vpnUuid` (default empty); `hasSameVpnConfigAs()`,
  `toVpnConfig()`; export/import JSON covers the new fields (validated:
  host must be a domain or IP, port 1-65535, UUID must parse).
- `app/src/main/java/com/novaproxy/android/data/SettingsRepository.kt`
  DataStore keys `mode`, `vpn_host`, `vpn_port`, `vpn_path`, `vpn_uuid`.
- `app/src/main/java/com/novaproxy/android/ui/Strings.kt`
  20 new strings in all four locales (ru/en/fa/ar), data class now 211
  fields, all four language blocks verified at 211 each:
  modeProxy, modeVpn, vpnNoUuid, vpnNeedPermission, vpnPermissionDenied,
  vpnActiveRoute, sectionVpn, labelVpnHost, labelVpnPort, labelVpnPath,
  labelVpnUuid, hintVpnUuid, btnPasteVlessLink, toastVlessLinkApplied,
  errInvalidVpnHost, errInvalidVpnPort, errInvalidVpnUuid,
  errInvalidVpnLink, vpnInfoTitle, vpnInfoBody.
- `app/src/main/res/values/strings.xml`, `values-fa/`, `values-ar/`,
  `values-ru/strings.xml` — VPN notification channel name/desc and the
  notification text (`VPN active · %1$s:%2$d`), translated in all four.
- `app/src/main/java/com/novaproxy/android/service/ProxyController.kt`
  Mode + VPN lifecycle: `activeEngine` ("proxy"|"vpn"|null), `vpnStats`,
  `vpnStartRequested`, `startVpn()` / `stopVpn()` / `restartVpn()` /
  `setModeAsync()` / `acknowledgeVpnStartRequest()`; `stopProxy()` now
  stops whichever engine is active; `applyLiveOrRestart()` never runs the
  proxy restart while VPN is active (restarts the VPN only when VPN fields
  changed); the 1s ticker reads VPN stats when the engine is VPN;
  `onNetworkChanged`/`onNetworkLost` are proxy-only. A generation counter
  guards against stale service callbacks (e.g. a VPN start that lands after
  the user already stopped it kills the orphan service instead of tracking
  it).
- `app/src/main/java/com/novaproxy/android/MainActivity.kt`
  VPN consent flow: `VpnService.prepare()` + `StartActivityForResult`
  launcher; denial shows a toast and stays in Proxy mode (no crash).
  The start button dispatches on the selected mode. Observes
  `vpnStartRequested` (mode switched to VPN while running) and runs the
  consent flow then.
- `app/src/main/java/com/novaproxy/android/ui/ConnectionScreen.kt`
  Proxy/VPN `SegmentedChoiceBar` at the top; mode-aware stop (VPN stop
  does not touch the proxy foreground service); VPN hero variant
  (endpoint = vpnHost:vpnPort, route strip = "VPN -> host:port -> all
  traffic via VPN"); Telegram action stack replaced by a `VpnInfoCard` in
  VPN mode; Pro routing switches hidden in VPN mode (telemetry grid kept).
- `app/src/main/java/com/novaproxy/android/ui/SettingsScreen.kt`
  New "VPN (VLESS)" section after Section 1 (MTProto): host/port/path/
  UUID fields + "Paste vless:// link" button (reads the clipboard, fills
  all four fields); wired into draft / `hasUnsavedChanges` / validation /
  Apply flow and config export/import.
- `app/src/main/java/com/novaproxy/android/service/ProxyTileService.kt`
  Mode-aware: tile subtitle shows `VPN :<port>` in VPN mode; tap stops the
  active engine; tap to start in VPN mode starts the VPN directly when
  consent was already granted, otherwise opens the app (the tile cannot
  run the consent flow).
- `app/src/main/java/com/novaproxy/android/service/BootReceiver.kt`
  On boot / package-replaced, restarts whichever engine was active
  (VPN consent survives reboots).
- `app/src/main/AndroidManifest.xml`
  `BIND_VPN_SERVICE` permission + `NovaVpnService` declaration
  (`android.permission.BIND_VPN_SERVICE`, intent-filter
  `android.net.VpnService`, foregroundServiceType specialUse). The
  `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` permissions were
  already declared — no new permission needed for the foreground service.
- `app/build.gradle.kts`, `docs/app.js`, `docs/index.html`
  Version bump 1.3.2 / 132 -> 1.4.0 / 140 (same three places as v1.3.2).

### NOT touched
The local MTProto proxy engine (`NovaProxyServer`, `ProxyConfig`, `WsPool`,
etc.) except for the two additive hooks above; `LICENSE`; signing config;
workflow; any secret.

## How to test
1. Push these files into the repo, commit, tag `v1.4.0`, push the tag
   (same flow as v1.3.2 — the workflow builds and releases the APK).
2. Install v1.4.0 over v1.3.2 (same keystore — in-place update).
3. Settings -> VPN (VLESS): the host/port/path are prefilled
   (`node18.botkeep.cloud:61974`, `/`). Enter your own VLESS UUID — get it
   from your proxy bot (each user has their own; the bot issues one UUID
   per user when a VLESS service is created). Or paste a full `vless://`
   link from the bot with the "Paste vless:// link" button — it fills all
   four fields. Tap Save/Apply.
4. Home screen: switch the top toggle from Proxy to VPN.
5. Tap the power button. First time: Android shows the VPN permission
   dialog ("Nova Proxy wants to set up a VPN connection...") — allow it.
   If you deny it, the app stays in Proxy mode with a toast (no crash).
6. Check: the hero shows `node18.botkeep.cloud:61974` and the route strip
   says all traffic goes through the VPN; the notification shows the VPN
   service; browsing / Telegram / any app should work through the VPN.
   The Quick Settings tile shows `VPN :61974` while it runs.
7. Switch back to Proxy: toggle stops the VPN; the proxy starts as before
   (Telegram-only, 127.0.0.1:1443).

## Known limits (v1)
- UDP other than DNS is dropped: no UDP gaming/voice traffic, and QUIC
  (HTTP/3) falls back to TCP. DNS (UDP/53) works via DoH.
- ICMP is dropped (ping to the internet will not reply).
- Fragmented IP packets are dropped.
- No kill-switch: if the VLESS stream drops, the affected TCP connection
  is reset; the VPN interface itself stays up until stopped.
- Only one VLESS server (no server list) — per your "VPN only" decision.
- The docs `sha256` fallback in `docs/app.js` is still the v1.3.2 hash;
  it is overwritten from live release data by the JS, but update it from
  the v1.4.0 release's `SHA256SUMS.txt` after the build if you want the
  static fallback to match.

## Could not verify (no Android SDK on this machine)
- Nothing here was compile-tested. GitHub Actions is the first build
  test. Extra care was taken instead: every import and resource ID was
  checked against the real files, API calls were kept at minSdk 26
  (`ContextCompat` helpers where the platform API needs a newer level,
  `UPSIDE_DOWN_CAKE` gate for the API 34 foreground-service type), Kotlin
  nullability was checked, brace/paren balance was verified mechanically
  for every changed file, and string parity is 211/211 in all four locales.
- The VLESS handshake against the live Xray server was not tested from
  here (the sandbox cannot test raw outbound TCP reliably). The first
  real test is on your phone after installing v1.4.0.
- Whether the Xray ws inbound accepts the `Sec-WebSocket-Protocol:
  binary` and `Origin: https://web.telegram.org` headers that
  `RawWebSocket` sends: Xray's ws inbound accepts arbitrary extra headers
  by default, but this was not verified against the live server.
