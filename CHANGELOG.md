# Changelog

All notable changes to Scroop are documented here.

## [0.2.1] — 2026-12-29

- Add 24-word Scruple eCash wallet restore with balance and history recovery, SeedQR import/export, and optional encrypted seed backup on Nostr relays.
- Add forum post details, Scruple zaps, 3-dot menus, mainnet eCash, and in-app link/event cards.
- Add @mention member popout and forum mention notifications.
- Add composer media attachments, quoted notes, inline custom emoji, live preview, and countdown bar.
- Add emoji pack discovery/management and one-tap emoji reactions.
- Add key QR and ncryptsec sign-in/export, and require device lock on every Android version.
- Update Spark wallet with stablecoins and on-chain withdrawal fixes; align the Scruple wallet UI with Bitcoin and fix balance/typing issues.
- Make Scruple the default theme and add new palettes.
- Show muted and hidden replies quietly; fix profile edit data loss, draft cleanup, and persist denied relay auth decisions.

## [0.2.0] — 2026-12-20

- Switch built-in Scruple eCash wallet and tips to Mainnet (`https://scruple.grownostr.org`).
- Migrate Scruple Tips to NIP-XX v2 (`kind:10022` configuration, `pubkey_prev` key rotation, SIP-0002 §3.7 `salt` attribution, and `cm`/`nf` deduplication).
- Upgrade Scruple eCash SDK to `0.2.0` with SQIsign mint-quote owner authentication and terminal owner-auth / legacy-quote handling in the wallet UI and pending deposit monitor.
- Strictly decode and validate `scashA...` tokens (with `cm` deduplication) for Scruple tip notifications instead of trusting the optional `amount` tag.
- Share `SoundPool` across burst effects and harden tip/signer crash paths.

## [0.1.0] — 2026-12-13

- Support simultaneous Bitcoin and Scruple wallets with a UX toggle.
- Show Scruple tips above zaps in note details and render inline eCash token cards.
- Match zap notification layout for Scruple tips.
- Passively monitor and surface pending L1 deposits.
- Fix main-thread deadlock when sending concurrent Scruple tips.

## [0.0.2] — 2026-12-13

- Bump version to 0.0.2.

## [0.0.1] — 2026-12-13

First GitHub release.

- Scruple eCash wallet and server-less Scruple Tips (`kind:9322`)
- Outbox/inbox relay routing, NIP-29 groups, live streams, hashtag feeds, and search
- NIP-17 private messages with NIP-44 encryption
- Built-in Lightning wallet powered by Breez SDK (Spark), plus NWC

## [v1.2.5] — 2026-09-21
- Bump version to 1.2.5.

## [v1.2.4] — 2026-09-18
- Fix NIP-22 nested dark.

## [v1.2.3] — 2026-09-02
- Bump version to 1.2.3.

## [v1.2.2] — 2026-09-01
- Bump version to 1.2.2.

## [v1.2.1] — 2026-07-23
- Fix blurhash zero-dimension crash.

## [v1.2.0] — 2026-07-20
- nsec paste guard.

## [v1.1.0] — 2026-06-16
- Fix extra translation lint.

## [v1.0.0] — 2026-06-10
- Initial 1.0 release. NIP-A3 payment targets.

## [v0.0.1-alpha] — 2026-06-10
- Rebrand to Scroop (`com.scroop.app`).
