# Product Requirements Document (PRD): WebView Cookie Extractor

## 1. Project Overview
**Objective:** Build a small Android application that allows a user to navigate to any web application, manually authenticate (bypassing headless-automation blockers like 2FA QR codes and interactive logins), and extract the resulting session cookies for sharing. The in-app WebView does not support passkeys (see §4.3); the experimental Chrome mode covers passkey-only logins by doing the sign-in in Chrome itself (see §4.6).
**Target Audience:** A personal power tool, published for anyone who needs the same capability.
**Platform:** Android (Target SDK 36; see section 4.1).
**Language:** Kotlin.

## 2. Core Features
* **Dynamic Web Navigation:** An address bar allowing the user to input and load target URLs.
* **Manual Authentication:** A WebView configured to handle modern web standards, JavaScript, and DOM storage, supporting password, 2FA/OTP, and SSO-redirect logins. (Passkeys do not work in this WebView; see §4.3. The Chrome mode of §4.6 covers passkey-only logins by signing in inside Chrome.)
* **Session Extraction:** One-tap retrieval of all session cookies for the currently loaded domain.
* **Native Sharing:** Integration with the Android share sheet to send extracted cookies to messaging apps or the clipboard.
* **Chrome Mode (experimental):** A second, non-exported screen reads session cookies from the phone's real Chrome over the local wireless-debugging ADB channel, after a manual sign-in in Chrome itself (passkeys included). Scope and constraints in §4.6.

## 3. User Interface (UI) Requirements
A single `MainActivity` with three components:
1. **Top navigation bar:** A text field (`EditText`) for the URL and a "Go" button to load it into the WebView.
2. **Main content area:** A `WebView` occupying all space below the navigation bar.
3. **Action element:** A Floating Action Button (FAB) anchored bottom-right with a "Share" icon; tapping it triggers cookie extraction + share intent.

A second, non-exported screen (`BrowserSessionActivity`) hosts the experimental Chrome mode (§4.6); it is reachable only from the main screen's overflow menu.

## 4. Technical Implementation Details

### 4.1. Starting Template & SDK
* **Base:** Start with the Android Studio "Empty Views Activity" template.
* **Target SDK:** 36 (Android 16). Play requires API 36 for new apps since 2026-08-31, so the project targets 36 to keep every distribution channel open (sideload needs nothing).
* **Alternative bootstrap:** Clone a boilerplate wrapper such as `MonsterTechnoGits/android-webview-wrapper` and strip unneeded features, retaining only the core WebView setup.

### 4.2. Required APIs and Dependencies
* `android.webkit.WebView` — render the web application.
* `android.webkit.WebViewClient` — force links to open in-app rather than the system browser.
* `android.webkit.CookieManager` — the singleton used to extract session state.
* `android.content.Intent` — specifically `Intent.ACTION_SEND` to pass extracted data to other apps.
* No authentication-bridge dependencies; passkeys/WebAuthn are not supported in the app's WebView (see §4.3). Plain `WebView` + `CookieManager` + `Intent` suffice.

### 4.3. WebView Configuration & Passkey/WebAuthn (not supported)
Initialize the WebView with JavaScript and DOM storage enabled:
* `settings.javaScriptEnabled = true`
* `settings.domStorageEnabled = true`
* Set a `WebViewClient` to intercept URL loading.

**Passkey/WebAuthn in the app's WebView are not supported (out of scope).** Android's credential model separates two trust mechanisms. The app-associated WebView path (`WEB_AUTHENTICATION_SUPPORT_FOR_APP`) relies on app-site Digital Asset Links: the *website* must host `/.well-known/assetlinks.json` declaring this app, which arbitrary third-party sites will not do. The any-origin path for browser-like callers relies on provider-specific browser trust: each credential provider keeps its own trusted-caller allowlist, and Google Password Manager additionally requires **Google privileged-app approval** for third-party origins, granted to genuine browsers and not to a credential-extraction tool. The permission `CREDENTIAL_MANAGER_SET_ORIGIN` is documented and declared by AOSP as `protectionLevel normal`, so holding the permission is not the blocker; provider trust is.

A passkey bridge (COK-1.3) was implemented and verified on-device, then **removed** by decision. The historical observation is scoped to what was tested: with Bitwarden as the provider, the bridge's third-party passkey requests were refused for origins without Digital Asset Links. That record says nothing about other providers or other architectures. Whether any alternative (a provider that explicitly trusts this app, privileged approval, a provider fork) would complete a passkey login on a real device is unverified; none is pursued here. Primary sources: the Android WebView credential guide (https://developer.android.com/identity/sign-in/credential-manager-webview), the privileged-caller guide (https://developer.android.com/identity/sign-in/privileged-apps), and the `CREDENTIAL_MANAGER_SET_ORIGIN` reference (https://developer.android.com/reference/android/Manifest.permission#CREDENTIAL_MANAGER_SET_ORIGIN).

Password, 2FA/OTP, and SSO-redirect logins are unaffected and fully supported in the WebView. Passkey-only logins are served by the Chrome mode (§4.6): the sign-in happens in Chrome itself, so passkey support is Chrome's, and this app only reads the resulting cookies.

### 4.4. Extraction Logic
Bind to the FAB click listener. On tap, read the current URL from the WebView and pass it to the CookieManager.
* Method: `CookieManager.getInstance().getCookie(currentUrl)`
* Error handling: if the return value is null or empty, show a `Toast`: "No cookies found for this session."

### 4.5. Sharing Logic
Take the CookieManager output string and build a share intent:
* Action: `Intent.ACTION_SEND`
* Type: `"text/plain"`
* Extra text payload: `"Here are the extracted session cookies:\n\n[COOKIE_STRING]"`
* Wrap in `Intent.createChooser()` to invoke the native share sheet.

### 4.6. Chrome Mode (experimental)
An opt-in screen for sites whose login the in-app WebView cannot complete, passkey-only sign-ins above all. The user signs in inside the real Chrome app, so credential support (passkeys included) is Chrome's; this app reads the resulting cookies and asserts no credentials itself.

* **Transport:** local ADB over Android's wireless debugging. One-time pairing: the app opens the wireless debugging settings and takes the 6-digit code from a reply to its own notification (the system closes the pairing dialog the moment its screen is paused, so the user stays in Settings); the pairing port is discovered automatically and a manual port-and-code entry remains as a fallback. The first connection after pairing pins the device's TLS certificate, a different certificate is refused from then on, and only this phone's own address is ever dialed.
* **Session lifetime:** the connection lives only while the screen is visible. Leaving the screen closes the connection and discards tabs, selection, and results; only the paired identity persists. No intent, endpoint, or notification can reach the screen's functions. The one foreground service is the short-lived pairing one (maintainer-approved, 22/11): it runs from an explicit tap on Pair to the pairing outcome and holds no connection.
* **Extraction scope:** one selected http(s) tab, re-verified before the cookie exchange and again before the share; a changed or closed tab invalidates the selection instead of falling back to another tab. The single cookie read asks for exactly the selected page's URL plus the extra sites the user ticks for that one extraction; the checkboxes start empty and the WebView extra-domains list is only a suggestion. Chrome internal pages, non-http(s) tabs, incognito, and non-default profiles are refused.
* **Safety refusals (fail loudly, never filter silently):** partitioned cookies, over-broad public-suffix domains, cookies deliverable to none of the authorized URLs, or two distinct cookies collapsing onto one name-and-domain pair each refuse the whole extraction, because the version-2 share cannot represent them without loss.
* **Sharing:** the Android share sheet through the user's stored share template, rendered with the Chrome page's URL and title. Nothing leaves the phone until the user picks a share target.
* **Isolation:** the main screen's Clear session entry wipes only the app's WebView storage and never touches the Chrome profile.
* **Availability:** the ADB stack is vendored in the repository (third_party/libadb) and ships in every build; only a failed engine initialization renders the screen disabled with a typed engine-unavailable state.

## 5. Security & Permissions
* **Internet permission:** `<uses-permission android:name="android.permission.INTERNET" />` in `AndroidManifest.xml`.
* **Cleartext traffic:** Optionally add `android:usesCleartextTraffic="true"` to the application tag when testing against local HTTP dev servers.
* **Sandbox compliance:** The main flow operates strictly within the app's own sandbox, with no root permissions and no cross-app data extraction. The Chrome mode (§4.6) is the one deliberate exception: it reads Chrome's cookies over the wireless-debugging channel the user pairs, limited to the URLs authorized for one extraction.

## 6. Open Items / Verification Needed
* Confirm local Android SDK + JDK meet the Android Gradle Plugin requirements (see build-environment check).

## 7. License
Apache License 2.0; see `LICENSE` at the repository root.
