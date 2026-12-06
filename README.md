# DineOS for Android

The owner's phone app for [DineOS](https://github.com/PranjolDas10/DineOS), the operations and profit platform for independent restaurants, used daily by 3 restaurants. Built for the floor: wet hands, one thumb, a kitchen where the Wi-Fi drops. **Offline-first: every write is saved on the phone first and synced when there is a network.**

<table>
<tr>
<td><img src="docs/screenshots/today-light.png" alt="Today: low-stock alert and the closing checklist with progress, photo proof and a Synced chip" width="260"></td>
<td><img src="docs/screenshots/today-dark.png" alt="The same screen in dark mode" width="260"></td>
<td><img src="docs/screenshots/count.png" alt="Stock count filtered to low and out items, with par levels and a Log waste with photo action" width="260"></td>
</tr>
<tr>
<td><b>Today.</b> Closing checklist with photo proof, and the low-stock alert on top.</td>
<td><b>Dark</b> is designed with the light theme from one token file.</td>
<td><b>Count.</b> Status is always an icon and a word; waste is logged with a photo.</td>
</tr>
</table>

> The screenshots use seeded demo data for a fictional restaurant.

## What is built

| Tab | What it does |
|---|---|
| **Today** | The day's closing checklists with progress and due time, optional photo proof per item, the worst low-stock item (tap to open Count on "Low & out"), and today's shifts in the restaurant's timezone. Readable offline from a Room cache. |
| **Scan** | CameraX capture or the photo picker, normalized (upright, at most 2400 px) and queued in Room. WorkManager presigns, uploads straight to storage and creates the receipt with a phone-generated UUIDv7, so a retry cannot create a second one. Then a review screen with the web rules: worst confidence first, percentage per line, "Review" flag, Accept N, a line sheet with an ingredient picker, and an `If-Match` confirm. |
| **Count** | Stock list with filters (All, Low & out, Not counted), par levels, 64 dp steppers for wet hands, a delta preview, and a waste log with reason, note and photo. Counts and waste are queued as idempotent operations. |
| **Orders** | The day's feed with channel chips (All, Uber Eats, DoorDash, Pickup, Dine-in), live over the backend's Server-Sent Events stream (resumes with `Last-Event-ID`), an order sheet, a day total that leaves out cancelled orders, day arrows and a date picker. The last viewed day is cached in Room. |
| **More** | Purchase orders (suggested per supplier, with a Reorder shortcut on Today), Schedule (week, read-only; staff see their own shifts), Recipes and costs (per dish, with cost share bars and margin), Suppliers (tap to call or email), Customers (read-only), Waste log, Price alerts, Alerts with an unread badge, Sync status (per-queue counts, last sync, Sync now, refused changes with their reason), Settings (restaurant details, theme: system, light, dark; sign out). |

Also built:

- **Several restaurants and roles.** A restaurant switcher that drains the sync queues first and refuses to switch with unsent changes; staff accounts see a reduced app.
- **Push (Firebase Cloud Messaging).** A channel per alert kind, deep links into the right screen, token registration and removal on sign-in and sign-out. Off until `google-services.json` is added (below).
- **Sync that is always visible.** A chip says Synced, N to send, or Offline. A change the server refuses (for example a count on an ingredient someone deleted) leaves the queue at once and stays on the Sync screen with its reason until it is discarded.
- **Offline record edits with a conflict merge screen.** Par levels, reorder points and supplier details are edited offline against the version they were read at, and sent with `If-Match`. On a 412 the app runs a three-way merge (base, mine, theirs): fields only one side changed merge on their own; a field both changed to different values goes to a merge screen that asks "mine or theirs" per field.
- **Phones, tablets and landscape.** A bottom bar on phones and a navigation rail on wider screens.
- **Failed receipts can be retried** from the receipt list, and a scan that times out says so instead of spinning.
- **Secure sign-in.** Tokens are encrypted with an Android Keystore key; expired sessions refresh once however many requests fail together.

## Screenshots

<table>
<tr>
<td width="33%"><img src="docs/screenshots/orders.png" alt="Orders: today's 69 orders and total, a Live indicator, channel filters and the order list"></td>
<td width="33%"><img src="docs/screenshots/scan.png" alt="Scan invoice: camera viewfinder with framing tip, shutter, gallery and receipts with a count badge"></td>
<td width="33%"><img src="docs/screenshots/scan-review.png" alt="Check receipt: a sum warning, two lines to review least sure first with confidence, and one line that looks right with Accept 1"></td>
</tr>
<tr>
<td><b>Orders.</b> Every channel live in one list, filtered by channel, with the day's total.</td>
<td><b>Scan.</b> One tap to the camera; the photo uploads in the background. (The emulator's camera shows a test room.)</td>
<td><b>Check receipt.</b> Least-sure lines first, a sum check against the total, Accept for the rest.</td>
</tr>
<tr>
<td width="33%"><img src="docs/screenshots/f4-more-light.png" alt="More: restaurant switcher, schedule, customers, recipes and costs, purchase orders, suppliers, waste log, price alerts and alerts"></td>
<td width="33%"><img src="docs/screenshots/today-shifts-role.png" alt="Today: the rest of the closing checklist and today's shifts with each person's role"></td>
<td width="33%"><img src="docs/screenshots/f4-customer-light.png" alt="Customer: orders, spend, average, where and what they order"></td>
</tr>
<tr>
<td><b>More.</b> Everything off the main tabs, grouped by job.</td>
<td><b>Shifts today.</b> Who is on, their role and hours, in the restaurant's timezone.</td>
<td><b>Customer.</b> Read-only history built from order events: channel mix and favorite dishes.</td>
</tr>
<tr>
<td><img src="docs/screenshots/suppliers-contact-light.png" alt="Suppliers with contact name, tap-to-call and email, and an edit action"></td>
<td><img src="docs/screenshots/count-areas-light.png" alt="Stock count grouped by storage area with par levels and an OK or Low status per item"></td>
<td><img src="docs/screenshots/f4-today-dark.png" alt="Today in dark mode"></td>
</tr>
<tr>
<td><b>Suppliers.</b> Tap to call or email; edits work offline and merge on conflict.</td>
<td><b>Count by area.</b> Grouped by storage area (walk-in, dry storage), so a count follows the walk.</td>
<td><b>Today, dark.</b> Same tokens as the web dashboard.</td>
</tr>
</table>

<img src="docs/screenshots/f4-count-landscape-dark.png" alt="Stock count in landscape on a wide screen with a navigation rail instead of the bottom bar">

<b>Wide screens.</b> In landscape, on foldables and on tablets the bottom bar becomes a navigation rail.

## Architecture

```mermaid
flowchart LR
    subgraph phone["Android app"]
        ui["Compose UI<br/>Material 3, tokens-generated theme"]
        vm["ViewModels<br/>StateFlow, Hilt"]
        room[("Room<br/>local source of truth")]
        queue["Op queue<br/>checks, counts, waste,<br/>photos, uploads"]
        wm["WorkManager<br/>network constraint, backoff"]
        vault["Keystore vault<br/>encrypted tokens"]
        fcmc["FCM client"]
    end

    api["DineOS API<br/>REST /v1, generated client"]
    s3[("Object storage<br/>presigned PUT")]
    fcm["Firebase Cloud<br/>Messaging"]

    ui --> vm --> room
    vm -->|"enqueue in the same<br/>transaction as the change"| queue
    queue --- room
    wm -->|"drain"| queue
    wm -->|"idempotent ops,<br/>refresh on 401"| api
    wm -->|"photos"| s3
    api -->|"pull, merge under unsent ops"| room
    vault --> api
    fcm -.->|"alert + deep link"| fcmc --> ui
    api -.->|"push via adapter"| fcm
```

| Concern | Choice |
|---|---|
| UI | Jetpack Compose, Material 3 (dynamic color off), colors generated from the dashboard's `tokens.json`, Geist bundled (SIL OFL, `third_party/geist`) |
| State | MVVM: `ViewModel` + `StateFlow`, Hilt for injection, type-safe Navigation Compose routes |
| Local data | Room is the source of truth; screens read Room, never the network |
| Sync | An op queue in Room, drained by one WorkManager worker (network constraint, backoff) |
| Network | Retrofit + OkHttp + kotlinx.serialization; client **generated** from the backend's OpenAPI spec |
| Auth | Access token in memory, refresh on 401 behind a lock (`TokenRefresher`), tokens at rest encrypted by a Keystore key |
| Min / target SDK | 26 / 36 |

Five ideas carry the offline behavior:

1. **Ops, not state.** A tap becomes a pending op with an id made on the phone (UUIDv7) and the time it happened. The server stores each op once, so retries, duplicates and late arrivals are harmless. Stock changes are deltas, which commute, so two phones never conflict.
2. **One transaction per change.** The visible row and the queued op change together.
3. **Unsent ops win locally.** When a refresh lands before the queue is sent, the merge re-applies the queue on top of the server's list, so nothing flickers back.
4. **Photos are two steps.** The photo is a file plus a queue row; the worker presigns, PUTs, then attaches the object key. A 404 on attach means the parent record has not synced yet, so the op waits.
5. **Edits are versioned, deltas are not.** Stock changes commute and never conflict. Record edits do, so they carry the version they started from, and a stale one is merged three ways (`data/Merge.kt`, a pure function with a unit test per case) instead of overwriting.

## Metrics

Real measurements only.

| Metric | Value |
|---|---|
| JVM tests | 240 `@Test` functions (JUnit, MockK, Turbine, coroutines-test, Robolectric Compose UI tests), run in CI |
| Cold start, battery, sync latency | TBD, measure (`reportFullyDrawn` and baseline-profile tooling are in place) |
| Crash-free sessions | TBD, measure |

## Run it

Needs JDK 17 and the Android SDK (platform 37). The backend runs from the DineOS repo with `docker compose up` and `python -m app.seed`.

```
./gradlew installDebug                                   # emulator: talks to http://10.0.2.2:8000/
./gradlew installDebug -Pdineos.apiUrl=http://192.168.1.20:8000/   # a phone on the same Wi-Fi
./gradlew testDebugUnitTest assembleDebug lintDebug
```

Demo account (after the backend seed): `demo@dineos.dev` / `demo-password-123`. On the emulator (API at `10.0.2.2`), photo uploads to local storage on port 8333 work with no setup: the app resolves `localhost` to the dev machine for those URLs (`EmulatorDns`). A physical phone on USB still needs `adb reverse tcp:8333 tcp:8333`, and it must be run again whenever adb restarts. After the backend is reseeded, sign in again: the demo restaurant is new.

CI (`.github/workflows`) regenerates the theme from `design/tokens.json` and fails on drift, then runs `testDebugUnitTest assembleDebug assembleRelease lintDebug`. The release build is minified with R8.

## Push alerts (Firebase)

The app builds and runs without any Firebase setup: with no `google-services.json` the Google Services Gradle plugin is not applied, Firebase never starts, and push is simply off. To turn it on:

1. In the [Firebase console](https://console.firebase.google.com/) create a project (the free Spark plan covers Cloud Messaging) and add an Android app with package name `dev.dineos.app`.
2. Download `google-services.json` and put it in `app/` (next to `app/build.gradle.kts`). It is gitignored; do not commit it.
3. Rebuild. The same project's service-account key goes to the **backend** as `FCM_SERVICE_ACCOUNT_JSON` (see the DineOS repo), which is what actually sends.
4. Sign in on a phone. The app registers its token with `POST /v1/devices` on sign-in and app start, and removes it with `DELETE /v1/devices/{token}` on sign-out.

Notification channels are one per alert kind (`checklist_overdue`, `low_stock`, `price_change`), so each can be silenced on its own. On Android 13+ the Today tab offers to turn alerts on (once there is a checklist to be alerted about); the system permission dialog only appears after the owner says yes. A tapped notification opens its screen: `today`, `count` (Count on "Low & out"), or the alerts list for `price_alerts` and `alerts`.

Test a notification without Firebase: with the app in the foreground, `adb shell cmd notification post -S bigtext -t "Low stock" low_stock "Paneer is low"` shows the channel; to check the deep link, start the activity with the extras the backend sends:
`adb shell am start -n dev.dineos.app/.MainActivity --es target count --es alert_id test-1`.

## Contract with the backend

`contract/openapi.json` and `design/tokens.json` are copies from the DineOS repo. `scripts/sync-contract.sh` refreshes them and reruns `design/build-tokens.mjs`, which writes `Tokens.kt` for Compose and `res/values*/colors.xml` for the launch window and the launcher icon. The Kotlin API client is generated from the spec on every build, so an API change that breaks the app breaks the build first.

## Icon

The launcher icon is the dashboard's mark: a serving dome on a rule with one green dot (the part you keep). The adaptive icon has a near-black background, a foreground vector sized to the 66 dp safe zone, round and square variants, and a monochrome layer for Android 13 themed icons.

## Release

A signed Play bundle (AAB) needs an upload key, a production API URL, and nothing else. All settings are read from Gradle properties (`-Pdineos.x=...` or `~/.gradle/gradle.properties`) or environment variables; none is in the repo, and `*.jks`, `*.keystore` and `*.p12` are gitignored.

| Setting | Property | Environment variable |
|---|---|---|
| Keystore file | `dineos.keystore.path` | `DINEOS_KEYSTORE_PATH` |
| Keystore password | `dineos.keystore.password` | `DINEOS_KEYSTORE_PASSWORD` |
| Key alias | `dineos.key.alias` | `DINEOS_KEY_ALIAS` |
| Key password | `dineos.key.password` | `DINEOS_KEY_PASSWORD` |
| API base URL | `dineos.apiUrl` | `DINEOS_API_URL` |
| Version code / name | `dineos.versionCode`, `dineos.versionName` | `DINEOS_VERSION_CODE`, `DINEOS_VERSION_NAME` |

- **No signing settings:** `assembleRelease` still works (CI runs it for R8) and produces an unsigned APK pointing at a placeholder host. It is a build check, not something to install.
- **All four signing settings:** the release is signed, and the build refuses to run unless the API URL is set and starts with `https://`. The release manifest has no cleartext exception (only the debug build allows `http://10.0.2.2`).
- **Debug** builds keep defaulting to `http://10.0.2.2:8000/`.
- **versionCode** must rise on every Play upload. It defaults to the git commit count (full history needed) and CI passes the run number; versionName defaults to `0.1.0`.

### One-time: create the upload key

```
keytool -genkeypair -v -keystore dineos-upload.jks -alias upload -keyalg RSA -keysize 2048 -validity 10000
```

Keep the file and both passwords in a password manager, outside the repo. With Play App Signing (the default for new apps) Google holds the real app signing key, and this one only proves uploads are yours; if it is lost, Play support can reset the upload key.

### Build the bundle

```
export DINEOS_KEYSTORE_PATH=/path/to/dineos-upload.jks DINEOS_KEYSTORE_PASSWORD=... DINEOS_KEY_ALIAS=upload DINEOS_KEY_PASSWORD=...
export DINEOS_API_URL=https://api.your-domain.example/
./gradlew bundleRelease          # app/build/outputs/bundle/release/app-release.aab
jarsigner -verify app/build/outputs/bundle/release/app-release.aab
```

In CI, the `bundle` job (pushes to `main` only, never pull requests) builds and uploads the signed AAB as a workflow artifact when these repository secrets exist, and skips otherwise: `DINEOS_KEYSTORE_BASE64` (`base64 -w0 dineos-upload.jks`), `DINEOS_KEYSTORE_PASSWORD`, `DINEOS_KEY_ALIAS`, `DINEOS_KEY_PASSWORD`, `DINEOS_API_URL`.

### Play Console, internal testing

1. Create a Play Console developer account and an app (package `dev.dineos.app`). Accept Play App Signing when asked.
2. Complete the required App content forms: privacy policy URL, Data safety, app access (give reviewers the demo account), ads (none), content rating, target audience.
3. Testing > Internal testing > create a release, upload the AAB, add testers by email list, and share the opt-in link. Internal tracks have no review wait, so a new build reaches testers within minutes.
4. To promote later: Closed testing, then Production. Personal developer accounts created after November 2023 must run a closed test with at least 12 testers for 14 days before Production access, so plan for that.

### Privacy policy and Data safety notes

Publish a policy page at a public URL before submitting. What the app does, to declare accurately:

- **Collected and sent to the DineOS server (encrypted in transit, https):** account email and sign-in tokens; restaurant data the user enters or scans (stock counts, waste, checklist check-offs, supplier details, shifts); receipt and waste photos the user takes or picks, uploaded to the restaurant's storage; the Firebase push token, if push is enabled.
- **Camera:** used only when the user opens Scan or attaches proof photos; photos leave the device only when the user sends them. No background capture.
- **Notifications:** Android 13+ runtime permission, asked after sign-in; used for checklist, low-stock and price alerts.
- **On the device only:** a Room database of the restaurant's data for offline use, and sign-in tokens encrypted with an Android Keystore key. Backup is disabled.
- **Not collected:** location, contacts, advertising ID, analytics SDKs. Data is not sold. Firebase Cloud Messaging (Google) receives the push token to deliver alerts.
- **Deletion:** state how a user requests account and data deletion (Play requires a link or contact for apps with accounts).
