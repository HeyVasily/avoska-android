# iroh as a sync base

Evaluates an own sync stack on [iroh](https://github.com/n0-computer/iroh) (option D of the `choose-sync-protocol` task) against Syncthing option A, as of November 2026. Most sources were read in summary, not in full; unverified points are marked.

## What iroh provides

- Transport only: devices are addressed by Ed25519 key, connections are QUIC, NAT traversal with relay fallback. License MIT or Apache-2.0.
- Stability: the core reached 1.0 in June 2026 (1.5.0 on 2026-11-19). The promise covers the wire protocol and the language APIs; custom transports are excluded ([iroh 1.0](https://iroh.computer/blog/v1)).
- The protocols above the core are still 0.x:
  - `iroh-blobs` 0.105 (2026-11): BLAKE3 verified streaming, byte-range requests, collections. Its docs say it is "not yet considered production quality" and point to the old 0.35 line, whose public relays are supported only until 2026-12-31 ([docs.rs](https://docs.rs/iroh-blobs/latest/iroh_blobs/)). A 1.0 candidate API is on the [roadmap](https://www.iroh.computer/roadmap) without a date.
  - `iroh-docs` 0.101 (last release 2026-06): a signed key-value store with range-based set reconciliation. It has no notion of files, folders or renames.
  - `iroh-gossip` 0.103: part of the API is experimental.
- Relays and discovery: by default n0's public relays (rate-limited, meant for development) and DNS/pkarr discovery at `dns.iroh.link`. `iroh-relay` and `iroh-dns-server` are open source and can run on our server, so no third party sees device IDs or addresses.
- Android: official Kotlin bindings (`iroh-ffi`, uniffi) cover only the core, not blobs, docs or gossip. The Maven artifact is not built for Android; a build from source with the NDK is needed. n0's docs say Android kills sockets in the background and recommend shutting the endpoint down or a foreground service. Not found: APK size, 16 KB page support, battery data, a production Android app shipping it.

## What we would build ourselves

Everything that makes it a folder sync app, all of which Syncthing already has:

- On the computer: a background agent with a file watcher plus periodic rescans, hashing, a catalogue with a change cursor, deletes, renames, ignore rules, folder selection, pairing, autostart; later Windows and macOS (their watchers, case-insensitive names, Unicode normalization).
- On the phone: a Rust library with our own bindings, the catalogue, selective download, temporary files with atomic rename, resume.
- On the server: a peer that keeps a copy; for an untrusted server, our own encryption of names, content and index.
- Verification: sync bugs lose or corrupt files. Syncthing spent five years in beta before 1.0 (2019), and Dropbox rewrote its engine over about four years, relying on deterministic simulation run millions of times ([Dropbox](https://dropbox.tech/infrastructure/-testing-our-new-sync-engine)). The main cost is proving correctness, not writing the code.

One-way sync (computer to phone) removes conflicts, version vectors and the upload path, and content addressing makes renames cheap. It is still several times the scope of option A, whose remaining work is listed in [the spike report](syncthing-block-download-spike.md).

## Existing apps

- No mature folder sync app on iroh was found. The one folder sync daemon found, Codrop, is a small macOS and Linux project.
- Spacedrive moved from libp2p to iroh for connections but builds its own sync log and has no stable release.
- Delta Chat uses iroh for realtime channels between chat apps, not for files.

## The company

- n0, Inc. (Brooklyn). SEC Form D filings show about $4.0M raised in October 2024 and $4.3M in October 2025; investors are not public ([formds](https://www.formds.com/issuers/n0-inc)).
- About 94 % of iroh commits come from about eight people, all at n0.
- Revenue comes from hosted relays: a Pro plan at $19 a month, a dedicated relay at $199 a month per region, and Enterprise ([pricing](https://iroh.computer/pricing)). No revenue figures are public.
- No layoffs, pivots or other signs of distress were found; releases come every few weeks. Runway is unknown.
- If n0 stops: the code stays usable under MIT/Apache, and an app with its own relay and discovery keeps working. Development would likely stall, leaving `iroh-blobs` at 0.x.

## Conclusion

Option A already covers what iroh would add for this project: connectivity, NAT traversal and our own relay. iroh stays the fallback, considered again only if option A turns out not to work or to be inconvenient in practice: for example if selective download of chosen files and folders without downloading the rest fails, or a Syncthing change breaks `Internals`. `iroh-blobs` reaching 1.0 with Android support would make that switch cheaper. Even then iroh would be the transport only; the catalogue and change logic would follow Syncthing's design.
