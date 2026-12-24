<p align="center">
  <img src="assets/termsail_icon_512.png" alt="TermSail icon" width="120">
</p>

# TermSail

A free, open-source SSH client for Android, built as a lightweight alternative to Termius.
Dark host list, session tabs, a real terminal, hotkey row, scrollback, 256-color/truecolor
support - no account, no cloud, no telemetry.

Built for people who got tired of heavy SSH apps eating battery: no WebView, no Electron,
no background service, no keepalive pings while the screen is off. Native views, one reader
thread per connection, and rendering only when data actually arrives.

## Screenshots

<table>
  <tr>
    <td align="center"><a href="assets/screenshot-vaults.jpg"><img src="assets/screenshot-vaults.jpg" height="360"></a><br><b>Hosts vault</b><br>search, sort, session badges</td>
    <td align="center"><a href="assets/screenshot-connections.jpg"><img src="assets/screenshot-connections.jpg" height="360"></a><br><b>Quick connect</b><br>recent connections, SFTP entry</td>
  </tr>
  <tr>
    <td align="center"><a href="assets/screenshot-terminal.jpg"><img src="assets/screenshot-terminal.jpg" height="360"></a><br><b>Live session</b><br>real terminal + hotkey chip row</td>
    <td align="center"><a href="assets/screenshot-sftp.jpg"><img src="assets/screenshot-sftp.jpg" height="360"></a><br><b>SFTP browser</b><br>toolbar actions, jump-to-path, progress</td>
  </tr>
  <tr>
    <td align="center"><a href="assets/screenshot-settings.jpg"><img src="assets/screenshot-settings.jpg" height="360"></a><br><b>Settings</b><br>fonts, keychain, backup &amp; restore, autofit</td>
    <td align="center"><a href="assets/screenshot-about-license.jpg"><img src="assets/screenshot-about-license.jpg" height="360"></a><br><b>License</b><br>MIT, no accounts, no telemetry</td>
  </tr>
  <tr>
    <td align="center"><a href="assets/screenshot-local.jpg"><img src="assets/screenshot-local.jpg" height="360"></a><br><b>Local shell</b><br>on-device root shell (PTY)</td>
  </tr>
</table>

## Features

- **Vaults** - host list with search/sort, "Active" state and session count badges,
  long-press for Connect / Edit / Delete, FAB to add a host.
- **Connections** - top session tabs with titles (follows OSC window-title reports, like a
  real terminal would), quick-connect bar accepting `ssh user@host -p 2222`, embedded
  terminals, extra-keys hotkey row.
- **SFTP browser** - list, navigate, mkdir, rename, delete, upload via system picker,
  download to the Downloads folder; toolbar icon actions, jump-to-path, transfer progress;
  reachable from the Connections page with a saved host or a quick `user@host`.
- **Local shell** - on-device terminal session from the Connections page: root PTY when
  KernelSU grants the app, root or app-uid pipe shells as fallbacks, with cooked-mode
  echo for the no-PTY modes.
- **Snippets** - store, insert and manage reusable command blocks.
- **Keychain** - SSH key and password store with a per-host picker (JSON in the app-private
  dir; the platform encrypts app-private storage at rest).
- **Backup & restore** - export or restore your whole setup as a SAF zip.
- **Wake-on-LAN** - wake action with MAC auto-discovery on connect.
- **Settings** - Font & colours (typeface / size / palette), terminal type, hotkey enable +
  reorder, back buffer size, bell (vibration / sound), TUI auto-fit columns.

## Terminal emulator (written from scratch)

Pure-Kotlin VT100/xterm subset: SGR (16/256-color + truecolor, bold/italic/underline/
inverse/faint/hidden), scroll regions, scrollback with pull-back-on-scroll-down, alt screen
(DECALTBUF 47/1047/1049), DECSTBM, DECOM, DECTCEM, DECCKM (application cursor keys),
bracketed paste mode, OSC 0/2 titles, OSC 4/10/11 color overrides, OSC 52 clipboard, DEC
line-drawing charset (vim/htop frames), CPR/DSR/DA device reports, RIS, save/restore cursor,
IL/DL/ICH/DCH/ECH, resize reflow with scrollback.

Battery choices: no wakelock, no foreground service, no polling, sessions live only while
the app is open, scrollback is capped (default 1000 lines, adjustable 100-10000), and
repaints are event-driven.

## SSH

- sshj (Apache 2.0) transport: ed25519 / RSA / ECDSA / DSA, password auth, key auth,
  host-key pinning (TOFU with fingerprint confirm dialog, SHA-256 fingerprints stored
  locally).
- Host keys: PEM (PKCS#1/PKCS#8) and PuTTY .ppk import via the storage browser.
  New-style OpenSSH keys with bcrypt KDF work through BouncyCastle; keys protected with a
  passphrase are not prompted for one yet (strip the passphrase or re-export).
- PTY: TERM is configurable (xterm-256color default), window-change (SIGWINCH) sent on
  rotation/resize.

## Known v0.1 limitations

- Sessions end when you swipe the app away (no foreground service - this is also why it
  sips battery; Termius-style "keep running forever" costs exactly that).
- No account system: no master passphrase for the keychain, no multi-vault or team
  sharing (deliberate: no account, no cloud).
- No port forwarding, no jump hosts / proxy yet.
- No mouse-reporting passthrough (apps requesting mouse mode just won't get clicks).

## Building

Requirements: JDK 17, Android SDK platform 35 + build-tools 34/35, Gradle 8.9.

    ./gradlew :app:assembleRelease    # or: gradle :app:assembleRelease

The release APK is signed with the checked-in `app/termsail.keystore`
(store/key password `termsail`, alias `termsail`) - a convenience keystore. Replace it
with your own before publishing:

    keytool -genkeypair -keystore app/termsail.keystore -alias termsail \
        -keyalg RSA -keysize 2048 -validity 10950

Install on a phone:

    adb install -r app/build/outputs/apk/release/app-release.apk

Licenses: app MIT; Source Code Pro OFL (see LICENSE-OFL.txt); sshj / BouncyCastle /
slf4j / AndroidX Apache 2.0.