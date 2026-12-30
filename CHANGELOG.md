# Changelog

All notable changes to TGTV for Android TV are documented here. Release assets live on
[GitHub Releases](https://github.com/aravindbuilds/TelegramVideoTV/releases).
Work still in progress is tracked in [TODO.md](TODO.md).

## [Unreleased]

### Added
- **Series cards** with a season/episode detail screen (highest season first), ported from mobile.
- **Continue Watching dismissal** — the X hides a resume card but keeps the saved position.
- **Movie requests (beta)** — Settings → Movie requests asks a Telegram movie bot for a film, joins its unlock channels in-app, saves the movie to Saved Messages, then leaves the temporary channels. Requires a user (QR) session.
- **v1.6 TMDB additions** — official title wordmarks, actor/role credits, 429-aware retries, and enriched cache records that survive a restart.
- **Two carousels per chat** — series and movies stay separate but both sit under the chat name, with series first.
- **Season numbers** on cards and details (`Season 1`, `Seasons 1–3`); the season chip is now shown even for a single-season show.
- **TODO.md** and this changelog as living project notes.

### Changed
- Settings order is now: Search → Refresh → Sort & view → Add chats → Sync → Subtitles → TMDB → App icon → Pair via phone → Sign out → Check updates → Beta → Movie requests.
- Details render a quick TMDB hit immediately, then enrich with genres/runtime/cast/logo in the background.
- Series lookups prefer TV results over same-named movies and use a separate quick cache; season metadata requests run in parallel.
- Card metadata shows season numbers instead of a season count.

### Fixed
- Selected chats and their indexed videos load even when TDLib's dialog list is stale/missing the chat — the library no longer comes up empty after selecting chats; `OpenChat` plus a one-time server search tries to materialize the dialog so live history can load.
- Bot captions no longer become library titles or TMDB queries — file names are used first, captions are fallback only.
- Playback error messages stay generic; they never mention codecs or the emulator.
- Sort & view lists every option with the active one checked.
- TDLib auto-restarts after `AuthorizationStateClosed`; `ownChat()` no longer produces an empty library after a fresh QR login.
- Continue Watching art/title and mobile episode-marker parsing (`SxxEyy`, `NxNN`, `Season x Ep y`, `EPn`).

## [1.4] - 2026-11-07

### Added
- Three launcher themes: **CRT** (default), **Noir** and **Cyberpunk**, switchable from Settings → App icon without reinstalling.
- TV banner and per-theme launcher icons.

### Changed
- `versionName` 1.4 / `versionCode` 11.
- README download links point at the stable APK names.

## [1.3] - 2026-11-02

### Added
- Series awareness: episode markers resolve to the show on TMDB, details show an `Sxx Eyy` badge, and subtitles are pinned to the exact episode.
- Continue Watching row with real art, show + episode titles, and resume on OK.
- Sort & view settings: newest/oldest/title/largest plus the detailed file-list view.
- Add-chats dialog with pinned-first, recency sort and live search.

### Changed
- Sync across devices rebranded from cloud backup; on by default with a toggle and Sync now dialog.
- All sort/view options are listed with the active one checked.

### Fixed
- TDLib auto-restart and empty-library race after fresh QR login.
- UTF-8/README mojibake from the v1.3 rename.

## [1.2] - 2026-10-28

### Added
- Cross-device watch progress sync through Saved Messages.
- Cloud backup/restore (`#TGTVBackup`) for pinned chats, progress and preferences.
- Global Telegram search, in-app updates and playback hardening.
- QR login input pane, on-demand subtitles and a baked OpenSubtitles key.
- User sessions pin Saved Messages by default.

## [1.1] - 2026-10-28

### Added
- Baked API credentials, QR-first login, resume playback and a local library index.
- In-player settings panel, wake lock, cast & crew details.

## [1.0] - 2026-10-19

### Added
- Netflix-style details screen, TMDB details with built-in key + web resolution, version picker, My List and user-session chat loading.
- Selection glow rings, focus reliability and separate `v7a`/`universal` APK flavors.
