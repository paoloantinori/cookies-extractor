# WebView Cookie Extractor

A small Android app for **extracting your own session cookies** from a website after you
log in manually inside an in-app WebView; handy for passing them to `curl`, `wget`,
`yt-dlp`, or any script that needs an authenticated session.

It exists because headless automation (Selenium/Playwright, etc.) is increasingly blocked
by 2FA QR codes, interactive challenges, and anti-bot flows. Here you log in **by hand**,
exactly like in a normal browser, then tap one button to pull the session cookies.

## What it does
- Address bar + in-app WebView (links stay inside the app, including ones that
  ask for a new window).
- Log in manually with **password / 2FA / OTP** (and most SSO-redirect flows).
- **FAB** → extracts cookies and sends them through the Android **share sheet**
  (messaging apps, clipboard, etc.). Default since v2: the structured multi-domain JSON
  (see Extra domains); the overflow menu's cookie-format entry switches back to the
  legacy flat "cookies for the loaded domain" string. While an OAuth code is captured
  (see below) the same button shares the code instead; it returns to cookies when the
  capture is dismissed (banner ✕), expires, or the session is cleared.
- **Share template**: long-press the share FAB to define the message template used for
  both shares (cookies and captured OAuth tokens). Placeholders: `{payload}` (the
  cookie/token text), `{url}`, `{title}`, `{host}`, `{date}` (ISO-8601). Unknown
  placeholders stay as written; an empty template restores the default message.
- **Extra domains** (overflow menu): the user's list of domains the structured cookie
  share collects beyond the current page (default: the Google family; one URL or bare
  host per line, `#` comments). The structured share and `?format=structured` both emit
  this envelope:

  ```json
  {"version":2,"cookies":[{"name":"SID","value":"...","domain":".google.com"}]}
  ```
- **Bookmarks** (overflow menu): add by URL or current entry URL, tap to reload, delete.
  The list renders sorted by label and a search box filters it as you type.
- **Guide** (overflow menu, first entry): quick start, the structured envelope, extra
  domains, the share template with copyable examples, and the experimental Chrome mode,
  on the phone.
- **OAuth redirect capture**: non-http OAuth redirects (e.g. `urn:ietf:wg:oauth:2.0:oob?code=…`)
  are caught before the WebView shows an error page, and the **full redirect URL is shared as
  one line** (a URL has no spaces, so no paste or relay hop can corrupt the code). The same
  captures authorize-landing addresses such as the Microsoft sign-in landing
  (`…/oauth2/nativeclient?code=…`, the system-browser redirect target of authorization-code
  flows): an https address that carries the one-time code is captured instead of loading,
  per the configured landing profiles. The capture is a visible state, not a flash:
  while it is held a banner under the address bar says what was captured and from where,
  the share button becomes the code share, and both stay on screen (surviving
  navigation) until you dismiss them or the code expires after about ten minutes; when
  it expires the banner turns amber and tells you instead of vanishing. Once you share
  the code, the banner concludes in gray ("captured at HH:mm and handed off; the
  exchange completes on the gateway") and the app replaces the frozen login page with a
  short built-in conclusion screen, because the code is single-use and the rest of the
  login happens on the server. Clearing the session while a code is held asks you
  first.
- **Session reset** (overflow menu): wipes cookies + WebView storage behind a confirm and
  reloads, for when a login flow gets wedged and needs a from-zero restart.
- **Desktop site** (overflow menu): swaps the WebView's user agent to a desktop Chrome one
  and reloads. Some services gate their real web client on the user agent (Slack workspace
  domains serve a "get the app" page to mobile agents); this is the browser-standard
  escape hatch, default off. slack.com hosts get the desktop agent automatically even
  with the toggle off, so the Slack login reaches the web client on its own.
- **Slack tokens in the share** (structured format): sharing from a slack.com page adds
  an optional top-level `slack` field to the version-2 envelope carrying the web
  client's per-team tokens (`{team_id, enterprise_id, team_name, xoxc}`) read from
  the page's localStorage, next to the usual cookies. Nothing is added when no signed-in
  session is found; a toast says so.
- **Session monitor** (overflow menu): polls a state document on your gateway and raises a
  native notification when a service's login expires (see the dedicated section).
- **Chrome mode** (overflow menu, experimental): reads session cookies from the phone's real Chrome after you sign in there by hand, passkeys included, over the local wireless-debugging ADB channel with a one-time 6-digit pairing. The read covers the chosen tab's page plus extra sites you explicitly tick for that one extraction; sharing goes through the same share template and nothing leaves the phone until you pick a share target (see the dedicated section).
- **Debug channel** (overflow menu, Developer options): opt-in HTTP endpoint to pilot the app from a laptop
  (see below).

## What it does NOT do
- **Passkeys / WebAuthn do not work in the app's WebView.** Android's security model only lets the system browser, apps the site asset-links to itself, or browser apps the credential provider trusts assert passkey credentials for an origin; each provider keeps its own trusted-caller list, and Google Password Manager additionally requires Google's privileged-app approval. A third-party WebView app like this one does not qualify; use a password/OTP login, or sign in inside Chrome itself through the experimental Chrome mode. See `PRD.md` §4.3.
- No headless automation, no covert cross-app cookie reading, no root. The main flow reads cookies only from the app's own WebView through the public `CookieManager` API; the experimental Chrome mode reads Chrome's cookies only over the wireless-debugging channel you pair yourself, limited to the URLs you authorize for one extraction (see below).

## Build & run
Requirements: JDK 21, Android SDK (`compileSdk`/`targetSdk` 36).

```bash
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Toolchain: AGP 8.10.0, Kotlin 2.2.0, Gradle wrapper 8.11.1.

## Release signing

Release builds require signing credentials in
`~/.cookies-extractor/keystore.properties` (outside the repository; never commit it):

```properties
store.file=/absolute/path/to/release.keystore
store.password=...
key.alias=cookies-extractor-release
key.password=...
```

Generate a fresh key (one per app; do not reuse another app's certificate):

```bash
keytool -genkeypair -v -keystore release.keystore -alias cookies-extractor-release \
  -keyalg RSA -keysize 2048 -validity 10000
```

With the file in place, `./gradlew assembleRelease` produces a signed APK; without it,
debug builds and tests run normally while release builds fail with a pointer to this
section. Losing the key means every existing sideload install needs uninstall+reinstall:
back it up.

## Keeping personal data out

Development on this project runs with a pre-commit guard (not shipped in this repository)
that refuses commits whose added lines look like personal data or secrets: private IP
ranges, local home paths, the device hostname, and API tokens. Intentional commits bypass
it with `git commit --no-verify`.

## Scope
A personal power tool: extract your own session cookies from sites you log into.
Licensed under the Apache License 2.0 (see `LICENSE`).

## Project layout
- `app/src/main/java/com/cookiesextractor/app/`: Kotlin source (`MainActivity`,
  `RedirectCapture`, `BookmarksRepository`, `Bookmark`, `DebugHttp`, `DebugChannel`,
  `ShareTemplate`, `ShareTemplateRepository`, `Api`, `CookieCollector`, `ExtraUrlsRepository`,
  `MonitorAlerts`, `MonitorRepository`, `MonitorPoller`).
- `fastlane/metadata/android/`: store listing metadata (en-US, it-IT: descriptions,
  icon, screenshots, changelogs) consumed by F-Droid.
- `app/src/main/res/`: layouts, strings, themes, launcher icon.
- `app/src/main/assets/`: the bundled in-app pages (guide, handoff conclusion screen);
  static HTML, scriptless, local-only.
- `tools/gen_icon.py`: regenerates the ten legacy launcher PNGs (committed bytes are the
  Pillow output).
- `PRD.md`: product requirements (including the passkey limitation).

## Debug channel
Off by default. Enable it from the overflow menu (Developer options): the dialog shows the
URL (`http://<phone-ip>:8777`) and a per-enable random token. Every request must carry it
(`Authorization: Bearer <token>` or `?token=`); the server binds the phone's LAN address,
and `/navigate` accepts http(s) URLs only. Endpoints (GET):

| endpoint | returns / does |
|---|---|
| `/status` | JSON: current URL, page title, whether a capture is held |
| `/navigate?url=` | loads the URL in the WebView |
| `/text` | the page's rendered text (`document.body.innerText`) |
| `/screenshot` | JPEG of the topmost window (dialog when one is open, else the activity) |
| `/capture` | the captured OAuth parameters (404 if none live: none held, expired, or already shared) |
| `/clear` | wipes cookies + storage and reloads (same as the overflow menu's Clear session) |
| `/console?n=50` | the last N page-console lines (recorded only while enabled) |
| `/tap?x=&y=` | dispatches a touch to the topmost window (dialog-aware) |

`/capture` and `/screenshot` expose session data by design: keep the channel disabled
except while testing, and only on networks you trust. Note (2026-09-08): Android plans a
Local Network Permission (staged in Android 16, enforcement expected around 2026 Q2) that
will require granting the app local-network access for this server to accept connections.

## Agent SPI (`/api/v1`)

The same channel also serves a versioned, JSON API for agents that need to drive the app
programmatically **without simulating UI touches**. One server, one token: every request
carries the channel token exactly like the legacy endpoints. `GET /api/v1/info` returns
the API level and the capability list; agents should feature-detect on it rather than
hardcode. Errors are always `{"error":{"code":"...","message":"..."}}`. Mutations are
GET-only, matching the channel's parser.

| endpoint | does / returns |
|---|---|
| `/api/v1/info` | name, version, `api_level`, `capabilities` (discovery) |
| `/api/v1/status` | current url/title, entry url, capture held, api level |
| `/api/v1/navigate?url=&wait=load` | loads the URL; `wait=load` answers after `onPageFinished` (10s cap, 504 on timeout). The channel serves one connection at a time: a waiting navigate holds it until it answers |
| `/api/v1/text` | `{"text": ...}` rendered page text |
| `/api/v1/cookies` | `{"url": ..., "cookies": ...}` for the current page; `?format=structured` returns the version-2 multi-domain JSON, the same document the share FAB emits with the structured format active (the FAB's flat/structured toggle does not affect the API; 404 `no_cookies` when the jar is empty) |
| `/api/v1/capture` | `{"url": ...}` the captured redirect (404 `no_capture` if none) |
| `/api/v1/clear` | wipes cookies + storage and reloads |
| `/api/v1/bookmarks` | list (stored insertion order; the sheet sorts by label); `.../add?url=&title=` and `.../delete?url=` mutate |
| `/api/v1/template` / `.../set?t=` | read / replace the share template (empty `t` clears) |
| `/api/v1/console?n=50` | last N page-console lines |
| `/api/v1/fill?selector=&value=` | sets an input/textarea via JS (native setter + input/change events); selector is CSS, a bare name falls back to `[name=...]` |
| `/api/v1/submit?selector=` | clicks the element, or submits the first form (`requestSubmit` then `submit`) |

`/tap` and `/screenshot` are deliberately NOT part of the SPI contract: they exist as the
UI-simulation fallback for pages the API cannot drive. Threat model: the SPI can navigate,
read pages, and reveal cookies, exactly like a person holding the phone; it is off by
default and token-gated, so enable it only on networks you trust.

## Session monitor (native alerts when a login expires)

The overflow menu's Session monitor entry configures an **inbound** alert source: a state document on your own
gateway. When a service's session dies, your monitor (Uptime Kuma) tells the gateway, and
the app tells **you**, with a native notification: "Login needs redoing. Session for
`<service>` needs re-login. Tap to open it."

- **Wiring:** Kuma's Webhook notification provider POSTs its heartbeat payload to a small
  script on your gateway; that script maintains the state document the app polls. Any
  endpoint serving the documented JSON works, whatever produces it.
- **Document contract:** `{"alerts":[{"service":"...","url":"...","state":"expired|ok","ts":0}]}`
- **Configuration (overflow menu, Session monitor):** state-document URL, bearer token, poll period in minutes
  (15-240), enable switch, and a manual "Check now". Everything is persisted.
- **Behavior:** the app polls on the configured period (JobScheduler, survives reboots),
  notifies only on `ok -> expired` transitions (no repeat spam), and clears the
  notification when the service reports `ok`. Tapping the notification opens the app on
  the alerted URL.
- **Threat model:** like the debug channel, this is an inbound control surface: the app
  calls out to a URL you configured with a token you configured, and the payload controls
  which URL the app navigates to on tap. Point it only at gateways you control; keep the
  token secret. Latency is the poll period, not real time.

## Chrome mode (experimental)

The overflow menu's **Chrome mode** entry opens a second screen that reads session cookies from the phone's real Chrome after you sign in by hand in Chrome itself. The sign-in is Chrome's own, so passkey-only logins work there; the app never asserts passkey credentials for any site.

The app reaches Chrome over local ADB through Android's wireless debugging. You pair once: the app opens Developer options for you, you tap Pair device with pairing code in Wireless debugging, and you type the code into the app's notification without ever leaving Settings (the system closes that dialog the moment you do). The first connection after pairing pins the device's TLS certificate, so a different certificate is refused from then on, and only a connection to this phone's own address is ever attempted. The connection lives only while that screen is open; leaving it closes the connection and discards the result.

The extraction is deliberately narrow. You select one http(s) tab, and Chrome internal pages or non-http(s) tabs are listed with the reason they cannot be used. The read covers exactly the selected page plus any extra sites you explicitly tick for that one extraction; the checkboxes start empty, and the WebView extra-domains list is only a suggestion of what to offer. Cookies come from Chrome's shared default profile, so pre-existing sessions are included, while incognito and other profiles are refused. Anything that would make the version-2 share lossy refuses the whole extraction by design: partitioned cookies, cookies that match none of the authorized URLs, over-broad public-suffix domains, or two distinct cookies collapsing onto one name and domain. Sharing goes through the same saved share template with the Chrome page's URL and title, the tab is re-verified before the share, and nothing leaves the phone until you pick a share target. The main screen's Clear session entry never touches Chrome.

The ADB stack is vendored in this repository (`third_party/libadb`, with its own provenance and license notes) and ships in every build; if it ever fails to initialize, the screen renders with every action disabled and a typed engine-unavailable state. The in-app guide (overflow menu, Guide) carries the phone-facing walkthrough, and `PRD.md` §4.6 records the constraints.

## Security note
Extracted cookies **are** session credentials; anyone holding them can impersonate your
session. Share them only over trusted channels.
