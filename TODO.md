# TODO

Living checklist for TGTV Android TV. Update this file with each change; move finished work into
[CHANGELOG.md](CHANGELOG.md). Last updated: 2026-11-27.

## Guardrails

- Playback errors stay generic — never mention codecs, the emulator or internal paths.
- Cloud backup remains rebranded **Sync across devices**, on by default, for continuing on a phone what started on TV.
- Settings order stays: Search → Refresh → Sort & view → Add chats → Sync → Subtitles → TMDB → App icon → Pair via phone → Sign out → Check updates → Beta → Movie requests.
- Movie requests are appended after Beta; do not reorder the established cards.
- Publish a release only when explicitly asked.

## Now

- [ ] Verify with a signed-in user library on the Android TV AVD (`TGTV_TV`, 1920x1080):
  - [ ] Series cards fold multiple episodes into one show; season screen opens on the highest season and shows `Sxx Eyy` rows.
  - [ ] Continue Watching X hides the card and keeps the saved position after restart.
  - [ ] Movie requests completes search → unlock channels → save to Saved Messages → cleanup, including the user-account gate.
  - [ ] TMDB wordmark/cast render on details; season names/overviews/stills render on the series screen.
  - [ ] Bot captions no longer appear as titles or leak into TMDB searches.
- [ ] Visually confirm the new `SEASONS` label, always-visible season chip and two-carousel-per-chat layout; polish spacing if it still looks cluttered.
- [ ] Watch TMDB logs after the parallel season fetches; lower concurrency if 429s return.
- [ ] Decide version bump and release only on explicit request.

## Next

- [ ] Add small unit tests/fixtures for `SeriesEntry.group`, `TmdbClient.parseEpisodeInfo`, `parseTitle` and `parseSearchResults`, and `VideoMapper.titleOf` once test infrastructure is in place.
- [ ] Consider disk caching for `seasonDetails` (currently session-only) so a cold series screen is instant.
- [ ] Consider limiting concurrent TMDB image loads on low-end TVs; artwork is cached but many cards can start at once.
- [ ] Re-check mobile after each upstream change for new v1.6+ behaviour to port.

## Done recently

- [x] `abb4ed4` — season numbers instead of counts, series/movies rows under one chat name, TV-preferred and faster TMDB lookups, caption-free titles.
- [x] `eebe291` — series grouping, Continue Watching dismissal, Movie Requests, v1.6 TMDB merge.
- [x] `cef5a6c` — v1.4 launcher themes, TV banner and version bump.
- [x] `7e3d8ec` / `d1738af` / `bbc3ae9` / `5a91395` — mobile episode parsing, sync/sort rebrand, empty-library fix, TDLib auto-restart.
