# Automatic Cloudflare bypass

Every site the extensions use can put a Cloudflare check in front of it. The app already had the
manual way: when a request came back challenged, a hidden WebView opened, the check passed, and the
request was repeated. That stays exactly as it is. This adds a second way that runs on its own.

## What it does

- **When the app opens** (and the phone has internet) the site of every installed extension is asked
  for its page in turn, one after another, off the main thread. Only a site that answers with a
  Cloudflare challenge is opened in the small window. A site that answers normally is never opened,
  and a site whose clearance cookie is still there is not asked at all.
- **When a request in the app meets a challenge later** (a search, a page, a library refresh, a
  video) the same small window solves it and the request is sent once more. This covers the sites
  that only challenge the search page or the extension itself.
- **The window** is a small card at the bottom corner, about a third of the screen: the site name,
  one line of status, and the challenge page under it at its real size. It is not full screen, it
  does not dim the app, and a tap outside it goes to the app, so the app stays usable while the
  sites are checked one by one. It closes itself.
- **What is remembered.** A site whose clearance is still there — in the cookie store or in the
  app's own copy of it — is skipped without a request, across app restarts too. A site that answered
  normally is remembered on disk with no expiry and is skipped until it actually answers with a
  challenge again.

## Why the manual bypass is untouched

`CloudflareInterceptor` is unchanged. The automatic path sits behind it in the client chain as one
more interceptor (`AutoInterceptors.beforeCloudflare`, added in `NetworkHelper`), so it is the one
that sees the site's own answer first and the manual interceptor only sees what it hands back. When
it cannot solve a site, it returns the challenge response untouched and the manual interceptor
handles it exactly as before. Nothing is removed, renamed or rewired on that path.

## Cookies

The app's HTTP client already reads cookies through `AndroidCookieJar`, which is backed by the
WebView `CookieManager`. So the clearance the small window collects is the clearance the app sends,
with no second store to keep in step.

The cookie store can hand a clearance back as a session cookie that dies with the process, so the app
keeps its own copy: after a pass it reads the clearance out of the cookie store and writes it to the
app's storage together with the user agent it was earned with, and at startup, before anything can
make a request, it writes it back into the cookie store as a persistent cookie and flushes. The value
is kept byte for byte; only how long the browser holds it is the app's. It stays until the site stops
accepting it, and when that happens the site answers with a challenge and is solved again.

Nothing in the automatic path removes a cookie. The one place a cookie is removed is the untouched
manual path, which clears its own site's clearance at the moment Cloudflare has already answered that
site with a challenge — a cookie the site has just refused, not a working one.

A site he solves by hand in the manual window is kept the same way: after that window succeeds, its
clearance is read out of the cookie store and saved with the user agent the window presented, so it
survives a restart like one the automatic path earned. The manual window's own logic — clearing the
old clearance, noticing the new one, deciding it succeeded — is untouched.

The user agent: the challenge window presents the WebView's own user agent rather than the
extension's, because a browser whose user agent disagrees with its engine is what a strict check
rejects. Requests to a site whose clearance this bypass earned are sent with that same user agent,
since the site ties the clearance to it.

## Switches

`المميزات` → **Cloudflare**:

- **Automatic Cloudflare bypass** — the master switch. Off means the app behaves exactly as it did
  before this feature.
- **Check the sites when the app opens** — the startup pass only. Turning it off keeps the solving
  during use.
- **Sites** — one switch per installed extension. All on by default, including extensions installed
  later; a site is only turned off by hand.

## What cannot be automated

- A picture grid, an order puzzle, a slider or a "press and hold" check needs a tap on the small
  window. The window is there for that: it stays up until the time runs out.
- The «I am not a robot» box is ticked by the page itself once the WebView looks like a browser. The
  app also clicks the box when it is part of the same page, and taps the challenge frame's own
  corner when the box sits inside that frame.
- A site that refuses the WebView entirely (an old WebView version) still falls back to the manual
  path and the existing "update WebView" message.

## Files

- `app/.../data/cloudflare/CloudflareBypass.kt` — the switch reading, the startup pass, the queue,
  the challenge test, the cookie handling.
- `app/.../data/cloudflare/CloudflarePanel.kt` — the small window and the WebView in it.
- `app/.../data/cloudflare/AutoCloudflareInterceptor.kt` — the request path in front of the manual
  bypass.
- `core/common/.../network/AutoInterceptors.kt` + `NetworkHelper.kt` — the hook the app fills in.
- `app/.../presentation/more/settings/screen/SettingsCloudflareScreen.kt` — the per-site list.
- `domain/.../feature/service/FeaturePreferences.kt` — the switches.
- `app/.../App.kt` — start and stop.
- `i18n-aniyomi/.../moko-resources/{base,ar}/strings-cloudflare.xml` — the words.
