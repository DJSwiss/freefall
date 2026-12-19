# Freefall for Android

The Android app runs Freefall on the phone itself: the Python brain is
embedded (Chaquopy, Python 3.13) and serves the app on a loopback port, and an
accessibility service is its eyes and hands. Say or type what you want; the
model you pick plans taps, swipes and typing on the phone's screen.

Android 11 or later (API 30: accessibility screenshots and the IME enter action).

## Setup on the phone

1. Install the APK (from the `android-*` releases, the CI artifact
   `freefall-android-debug`, or build it below).
2. Open Freefall, then **Open accessibility settings** and turn on Freefall
   (under Installed or Downloaded apps). Android warns that the app can see and
   control the screen: that is exactly what it does, and only while a session
   is open.
3. Pick a model and paste its key. Keys are encrypted with a key that stays in
   the Android Keystore and reach only the brain, as environment variables.
   `fake:demo` needs no key and plans a scripted dry run.
4. Pick a mode, tap **Start session**, then type or tap 🎤. Freefall steps
   aside so it works on the phone; the bar on top of every app shows what it
   does and has 🎤 (push to talk from any app) and **Stop**.

| Mode | What it does |
|---|---|
| Dry run (default) | Plans every step and shows where it would tap; posts nothing |
| Do it (`drive`) | Taps, swipes and types; asks first before sending, buying, deleting or posting |
| Explain (`guide`) | Answers and points on screen; refuses every tap and key itself |

**Stop:** the Stop button on the bar, or volume down twice within a second
(the phone's "Esc twice"). Both drop every queued command and stop the task.

## How the brain's lines become touch

The brain plans for `platform: android` (protocol), so its prompt speaks of
taps, swipes and the phone's buttons. The client keeps the one command grammar
of every Freefall client (`Lines.kt`, same cases as `clients/core/src/lines.rs`):

| Line | On the phone |
|---|---|
| `click X Y` | tap (`x2`: tap twice) |
| `click X Y right` | long press |
| `double X Y` | double tap |
| `drag X1 Y1 X2 Y2` | swipe from the first point to the second |
| `scroll X Y DX DY` | swipe the other way (DY > 0 shows what is further down) |
| `hold mouse`, `move X Y`, `release mouse` | finger down, drag, finger up (one continued gesture) |
| `type "text"` | inserted at the cursor of the focused field; `\n` submits a single-line field |
| `press back` / `home` / `recents` / `notifications` | the system buttons (`escape` is back) |
| `press return` / `backspace` / `tab` | IME enter, delete before the cursor, next field |
| `open "Name"` | the launcher app with that label; http(s), mailto, tel, geo links open in their app |

Coordinates are pixels of the screenshot the line names (`frame_seq`), scaled
to the screen. Password fields are never typed into, and Freefall's own bar and
markers are hidden while a screenshot is taken.

Not yet: element tables (`press #N`), drawing shapes beyond the v1 ink and
`point`, agent voice (say lines are spoken by the phone's text to speech), Live.

## Build

```
cd clients/android
FREEFALL_BUILD_PYTHON=$(which python3.13) ./gradlew testDebugUnitTest assembleDebug
```

Needs JDK 17+ (21 tested), the Android SDK (platform 36) and Python 3.13 for
Chaquopy's build step. The APK embeds `src/freefall` straight from this
repository plus the brain's runtime packages pinned in `app/build.gradle.kts`
(Pillow from Chaquopy's index, the rest pure Python).

A release build is signed with your own key, kept outside the repository:

```
keytool -genkeypair -keystore ~/.config/freefall-android/release.jks \
  -storetype PKCS12 -alias freefall -keyalg RSA -keysize 4096 -validity 10000
FREEFALL_KEYSTORE=~/.config/freefall-android/release.jks \
FREEFALL_KEYSTORE_PASSWORD=... ./gradlew assembleRelease
```

Without `FREEFALL_KEYSTORE` it falls back to the debug key. Keep the keystore
safe: updates must be signed with the same key, and a phone with the debug
build must uninstall it before installing the release build.

On an ARM64 Linux host (for example a Raspberry Pi), AAPT2 is x86-64 only: it
runs under qemu-user with `QEMU_LD_PREFIX` pointing at x86-64 glibc libraries.

## iPhone and iPad

iOS does not let an app operate other apps, so there is no on-device Freefall
for iOS. Use `freefall remote` (README: "Phones and tablets") to drive Freefall on
your Mac, Windows or Linux computer from the iPhone's home screen instead; it
works the same from an Android phone.
