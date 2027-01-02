<div align="center">

<h1>Showshin's Patches</h1>

<p>
  <strong>Morphe patches for Chess.com Android (4.10.40+)</strong><br>
  Offline Stockfish 19 · Showshin Train (FSRS v5) · 6-Source Game Review · AMOLED Black · 10 Languages
</p>

<p>
  <a href="https://github.com/Showshin/Showshin-Patches/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/Showshin/Showshin-Patches?style=flat-square&logo=chessdotcom&logoColor=81B64C&label=Release&labelColor=1F242A&color=6E9E3D"></a>&nbsp;
  <a href="https://github.com/Showshin/Showshin-Patches/releases"><img alt="Downloads" src="https://img.shields.io/github/downloads/Showshin/Showshin-Patches/total?style=flat-square&logo=github&logoColor=E6EDF3&label=Downloads&labelColor=1F242A&color=2D333B"></a>&nbsp;
  <a href="https://github.com/Showshin/Showshin-Patches/releases/latest"><img alt="Updated" src="https://img.shields.io/github/release-date/Showshin/Showshin-Patches?style=flat-square&label=Updated&labelColor=1F242A&color=2D333B"></a>&nbsp;
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/github/license/Showshin/Showshin-Patches?style=flat-square&label=License&labelColor=1F242A&color=2D333B"></a>
</p>

<p>
  <a href="https://morphe.software/add-source?github=Showshin/Showshin-Patches"><img alt="Add to Morphe" src="assets/btn-morphe.svg"></a>&nbsp;
  <a href="CHANGELOG.md"><img alt="Changelog" src="assets/btn-changelog.svg"></a>
</p>

</div>

| Engine | Game Review | Training & Puzzles | Look & UX |
| :---: | :---: | :---: | :---: |
| **Stockfish 19** Full + Lite (~2 MB) | **6 Sources** · CAPS2 · Game Rating | **Showshin Train** (FSRS v5) + Lichess Puzzles | **AMOLED Black** · Speak Moves · Arcade |

---

## Quick Install

1. Tap **Add to Morphe** above to add this repo to [Morphe](https://morphe.software) Manager, or paste manually under **Sources**:
   ```text
   https://raw.githubusercontent.com/Showshin/Showshin-Patches/main/patches-bundle.json
   ```
2. Patch **Chess.com `4.10.40-googleplay`** (or newer supported builds) using a full/universal APK or `.apkm` bundle containing `lib/arm64-v8a` (or `lib/armeabi-v7a` on 32-bit devices).
3. Sign in with email/password, or with Google via **MicroG-RE** (see [Notes](#notes)).

> [!IMPORTANT]
> Do not patch a standalone split `base.apk` without native libraries (`lib/arm64-v8a` / `lib/armeabi-v7a`).

---

## Highlights

### 1. Game Review — 6 Sources, One Screen

Configure active sources in **More → Showshin's Patches → Game Review**. Selecting a single source launches it directly; completed reviews are cached locally for instant reopening.

| Source | Runs | Move Marks | Accuracy & Rating | Login |
|---|---|---|---|---|
| **Phone Stockfish 19** *(Lite / Full)* | 100% Offline | `!!` `!` `!?` `★` `✓` `?!` `?` `✕` `??` | **CAPS2 all-Elo** + native **Game Rating** | None |
| **PC Stockfish 19** *(`sf-bridge` TLS)* | LAN / Remote Host | `!!` `!` `!?` `★` `✓` `?!` `?` `✕` `??` | **CAPS2 all-Elo** + native **Game Rating** | Token + TLS pin |
| **Lichess** | Server / Analysis Board | Lichess (`?!` `?` `??` + `✕` / Book) | Lichess scale | Optional |
| **Chessigma** | Full-screen WebView | Chessigma | Chessigma | None |
| **ChessBird** | Full-screen WebView | ChessBird *(auto-flip + hint fix)* | ChessBird | None |
| **Chess.com** | Official Server | Native | Native | Chess.com |

<details>
<summary><strong>Under the hood: Stockfish 19 engine, CAPS2 Accuracy, Game Rating &amp; Offline Coach</strong></summary>

| Component | Details |
|---|---|
| **Two-Stage Stockfish 19 Engine** | Bundles **Lite (~2 MB SmallNet)** + **Full** on `arm64-v8a`; runs Pass 1 `MultiPV=1` + hot-TT `searchmoves` probing (`1.34×–1.46×` faster offline), monotone bound tightening, up to 6–7 Lite workers, a 60s warm pool (`0 ms` repeat start), `0 ms` forced-move skips, and persistent disk-cached **Lichess Cloud Eval** (`512` positions, 3-way pipelining). |
| **CAPS2-Aligned Accuracy** | Elo-scaled Expected Points + power mean (`p = 0.5`), skipping forced moves — calibrated across **368–3401 Elo** (~2–3% of Chess.com's official accuracy). |
| **Native Game Rating** | Populates Chess.com's native **Game Rating** row per time control (`bullet` / `blitz` / `rapid` / `daily`), rounded to the nearest `50`. |
| **`!!` Brilliant · `!` Great · `!?` Tricky** | Pin-aware SEE sacrifice check + 4-ply PV short-trade filter + Pass 2 confirmation (`!!`); MultiPV 2 gap + `outcomeFlip` + only-refutation & narrow check-escape (`!`); 4-motif trap verification in `Good / Inaccuracy` band (`!? · Beta`). |
| **Offline Tactical Coach** | Built directly into Game Review (`< 1 ms/game`), covering 20+ tactical motifs, board highlights, and all **13 native animated expressions** in **10 languages**. |
| **Encrypted `sf-bridge` v2** | TLS 1.2+ with SHA-256 certificate pinning (TOFU/manual), HMAC-SHA256 challenge-response auth, Android Keystore AES-256-GCM token storage, per-IP rate limiting, and strict UCI whitelisting ([`bridge/`](bridge/README.md)). |

</details>

### 2. Showshin Train — Personal Mistake Book & Spaced Repetition

Unlocks Chess.com's native **Train** screen for non-Diamond accounts while keeping Chess.com's native UI and progress bar intact (**Showshin's Patches → Play & Unlocks → Showshin Train**):

- **Real-tier auto-detection:** checks your actual (unspoofed) Chess.com subscription so Diamond accounts keep native Train automatically.
- **50-game background harvester:** fetches your last 50 played games, analyzes them locally with 2 Stockfish Lite (`MultiPV=2`) workers (auto-pauses during live games), and extracts mistakes into a local Mistake Book across **Opening**, **Strategy**, **Endgame**, **Blunders**, and **Misses**.
- **FSRS v5 spaced repetition:** schedules **Retry Blunders**, **Retry Misses**, **Your Opening / Strategy / Endgame Mistakes** right on the board so mistakes you miss come back at the right interval.

### 3. Board, Audio & Visual Polish

- **Speak Moves & Coordinates:** announces moves as they happen and/or speaks square coordinates (`a1–h8`) on tap — included by default, turned **off** until enabled in **Board & Look → Speak moves**.
- **AMOLED Black & Custom Styling:** pure `#000000` across Chess.com and every patch screen, **Move highlights** (Last move / Selected Fill·Border·Glow / Check), **Legal-move dots**, **All-square coordinates**, **Arcade animations** (incl. v2 Rated Puzzles), and **Arrows** across games, bots, puzzles, and reviews.
- **Bento Settings Hub:** 10 live languages (**Auto**, EN, VI, RU, ES, ZH, PT, FR, DE, HI, ID), default **`Home · Puzzles · Train · Learn · More`** bottom bar with one-tap reset, and full-log bug reporting.

---

## All Patches (37)

35 patches are enabled by default; **`Clone Chess.com`** and **`Enable debugging`** are opt-in.

### Analysis, Training & Accounts

| Patch | What it does | Mode |
|---|---|---|
| **Unlimited Game Review** | 6 sources, local review cache, CAPS2 accuracy, native Game Rating, Offline Tactical Coach | `Offline / Online` |
| **Great & Brilliant Moves** | `!!` Brilliant, `!` Great, `!?` Tricky (Beta), saved brilliant list | `MultiPV 2 + SEE` |
| **Showshin Train** | Native Train unlock with real-tier check, 50-game Mistake Book & FSRS v5 spaced repetition | `Offline · Auto` |
| **Stockfish Analysis** | Custom-color & opacity multi-PV arrows, eval bar, and opt-in **Show against bots** (player-turn filtered) | `Fair-play gated` |
| **PC Stockfish & Network Scan** | TLS 1.2+ / HMAC `sf-bridge` ([`bridge/`](bridge/README.md)), cert pinning, LAN discovery & inline benchmark | `LAN / Remote` |
| **Lichess Puzzles + Sync Elo** | Millions of offline puzzles in Chess.com's UI, O(1) sampling, local Glicko-2 & Lichess Elo sync | `Offline packs` |
| **Account Switcher** | Long-press Home avatar to switch accounts · **Android Keystore AES-256-GCM** · no passwords saved | `100% Local` |
| **Google Sign-in (MicroG-RE)** | Restores Google login on non-root patched/cloned installs; untouched on root mounts | `Non-root` |

### Theme, Board & Controls

| Patch | What it does | Default |
|---|---|---|
| **AMOLED Black** | Pure `#000000` dark theme across Chess.com and Showshin's Patches | `Off` *(Board & Look)* |
| **Arcade Animations** | Full web-matched Arcade effects, legal-move dots & capture rings (v1 + v2 Rated Puzzles) | `On` |
| **Speak Moves** | Spoken move announcements & tapped square coordinates (`a1–h8`) with voice/speed controls | `Off` *(Board & Look)* |
| **All-Square Coordinates** | Subtle `a1–h8` notation on all 64 squares underneath pieces; flips live with board | `Off` *(Board & Look)* |
| **Arrows in Games, Puzzles & Reviews** | Draw arrows & square highlights in live, bot/coach, puzzles (Rated/Lichess, Daily, Learning, Battle), and reviews | `On` |
| **Board, Accent & Themes** | **Unlock all themes**, custom accent & board colors *(Off by default)*, **Move highlights**, **Legal-move dots** | `Configurable` |
| **Custom Home & Bottom Bar** | Reorder/hide Home sections; default `Home · Puzzles · Train · Learn · More` bar with reset | `Configurable` |

### Unlocks, Privacy & Utilities

| Category | Included Patches |
|---|---|
| **Unlocks** | **Unlock all bots** · **Unlimited Play Coach** · **Unlock Premium content** · **Time controls under a minute** (down to 10s) |
| **Network & Privacy** | **Prefer IPv4** (fixes broken-IPv6 stalls) · **Disable telemetry** (AppsFlyer, Facebook, Firebase) · **Disable `FLAG_SECURE`** · **No ads** · **No rating prompts** · **Hide Premium clutter** · **Limits as toasts** |
| **Social & Diagnostics** | **Discord Rich Presence** (on-device OAuth2 + PKCE) · **Global Crash Handler** · **App logs** (buffered, full-log bug report & safe copy) · **Showshin's Patches settings** |
| **Optional *(opt-in)*** | **Clone Chess.com** (`com.chess.showshin` side-by-side install) · **Enable debugging** (`android:debuggable="true"` for dev/emulator testing) |

---

## Notes

> [!NOTE]
> **Fair play:** Built strictly for post-game analysis and offline training. No engine assistance is provided during live games against human opponents; a fair-play gate blocks live-game analysis.

<details>
<summary><strong>Signing in after patching</strong></summary>

Non-root patched and cloned installs use a new APK signature, so Google/Facebook/Apple native sign-in won't authenticate directly unless you root-mount over the stock APK or use **MicroG-RE**:
- **Email / Password:** Add a password to your Chess.com account once at [chess.com](https://www.chess.com) (**Settings → Account**), then sign in with email/username and password.
- **Google Sign-in:** Works on non-root builds with **MicroG-RE** installed (via the included `Google sign-in` patch).
- **Root mount:** Leaves native Google Play Services sign-in untouched automatically.

</details>

<details>
<summary><strong>Account Switcher ToS notice</strong></summary>

Chess.com's Terms of Service allow **one account per person** unless approved; keeping or switching between many accounts is strongly discouraged. Sessions stay 100% local in `no_backup` encrypted with **Android Keystore (AES-256-GCM)**, and passwords (`pref_password`) are never saved.

</details>

<details>
<summary><strong>Root mount limitations</strong></summary>

Android keeps the stock app's manifest on a root mount, so **Showshin's Patches** and Lichess login open in a dialog there. Separate activities (App logs, Crash screen, Discord login, and Lichess/Chessigma/ChessBird in-app WebViews) require a normal non-root install.

</details>

---

## Build & Testing

Requires **JDK 17**, **Android SDK** (`ANDROID_HOME`), and GitHub Packages credentials with `read:packages` (`gpr.user`/`gpr.key` in `~/.gradle/gradle.properties` or `GITHUB_ACTOR`/`GITHUB_TOKEN` env vars):

```bash
./gradlew :patches:clean :patches:buildAndroid :patches:generatePatchesList
```

Outputs `patches/build/libs/patches-<version>.mpp` and updates `patches-list.json`.

> [!TIP]
> **Testing on Soalth** &nbsp;<a href="https://github.com/Showshin/Soalth"><img alt="Soalth" src="https://img.shields.io/badge/Soalth-Android%20Emulator%20Studio-5E9E36?style=flat-square&amp;labelColor=161B22&amp;logo=rust&amp;logoColor=FFFFFF"></a><br>
> Runtime UI, patch verification, and regression testing are tested on [**Soalth**](https://github.com/Showshin/Soalth) — my minimalist, high-performance Android Emulator Studio built with Rust, Tauri 2, and React.

---

## Contributing, License & Credits

- **Contributing:** Bug reports, translations, and PRs are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md), or use **More → Showshin's Patches → Report a bug** in-app to auto-attach full logs.
- **License:** Open source under **GNU GPL-3.0** — see [LICENSE](LICENSE). Forks and derivatives must credit **Showshin**, link back to [Showshin/Showshin-Patches](https://github.com/Showshin/Showshin-Patches), keep notices intact, and remain **GPL-3.0**.
- **Credits:** Built upon [Quwi's Patches](https://github.com/quwi26/Quwis-Patches) and [Noam's Morphe Patches](https://github.com/ImNoammm/Noams-Morphe-Patches); includes ports from [Prathxm-Patches](https://github.com/PrathxmOp/Prathxm-Patches), [hyzor-morphe-patches](https://github.com/hyzor/hyzor-morphe-patches), and [ArchiveTune](https://github.com/rukamori/ArchiveTune) (all GPL-3.0). Uses official SHA-256-verified [Stockfish 19](https://stockfishchess.org/), [Chessigma](https://www.chessigma.com/) public API, and [ChessBird](https://www.chessbird.online/).
