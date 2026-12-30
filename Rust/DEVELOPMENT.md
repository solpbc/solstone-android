# Updating shared Rust code

The app owns the build. Rustup reads `Rust/rust-toolchain.toml` when the build script enters that directory. The first build needs network access to install missing tools and fetch locked crates. The generated libraries live under ignored build directories.

## Refresh the transcript reader

Make parser changes and run the reader tests in solpbc/solstone-journal. From this app's root, set `JOURNAL` to that checkout and `REV` to the reviewed journal commit. Use the same revision across clients.

```sh
python3 "$JOURNAL/scripts/vendor-structured-exports.py" --rev "$REV" .
python3 "$JOURNAL/scripts/vendor-structured-exports.py" --rev "$REV" --check .
git diff -- vendor/solstone-core-structured-exports*
```

Review the generated manifest alongside upstream dependencies. CI verifies checksums locally. A pin change requires reviewing the files and the checksum list together.

Keep Cargo.lock unless a dependency needs to change. For a dependency change, update only the relevant package from `Rust/`, check the lock diff, then run these from the app root. Regenerating notices requires Python 3.11 or later. Review the licenses of new crates before adding them. The generator currently handles MIT and supplemental Unicode notices.

```sh
(cd Rust && cargo fetch --locked)
python3 Rust/notices.py
cargo deny --manifest-path Rust/Cargo.toml --locked --offline check licenses bans sources
```

Use cargo-deny 0.20.2. Run the release advisory check against a fresh authenticated database separately. Commit the lock and notices together.

## Refresh the Garmin glow inbox

Change the rules and run their tests in solpbc/solstone-journal. Set `JOURNAL` and `REV` as for the transcript reader. Take both crates from the same commit. The clip check must be the one the journal itself uses.

```sh
for CRATE in solstone-core-ogg-opus solstone-core-garmin-glow; do
  python3 "$JOURNAL/scripts/vendor-structured-exports.py" --rev "$REV" --crate "$CRATE" .
  python3 "$JOURNAL/scripts/vendor-structured-exports.py" --rev "$REV" --crate "$CRATE" --check .
done
git diff -- vendor/solstone-core-ogg-opus* vendor/solstone-core-garmin-glow*
```

This is the one call that writes files. The app passes the folder and the time, and the crate keeps the watch's messages there. `GlowDelivery` sends the finished glows it puts in `sealed`. What it can't use stays in `aside` until the owner deletes it. The queue, the settings and the link to the watch stay in the app.

## Refresh the import rules

Set `LINUX` to your solpbc/solstone-linux checkout and `REV` to the reviewed commit. Run these commands from the app root.

```sh
python3 "$LINUX/scripts/vendor-import-transfer.py" --rev "$REV" .
python3 "$LINUX/scripts/vendor-import-transfer.py" --rev "$REV" --check .
git diff -- vendor/solstone-import-transfer*
```

The app checks identifiers and field types. Rust checks the reply against the request and calculates the next chunk size. Keep files, clocks and queue updates in the app.

## Add a call

Add a reviewed path dependency to `Rust/Cargo.toml`. Reuse the static library. Keep the format rules and examples upstream. Declare the entry point in `Rust/include/SolstoneRust.h`, validate lengths before borrowing memory and contain panics. The bridge receives bytes for one call. File access, settings and delivery stay in native code, except for the Garmin glow inbox above.

For structured exports, keep no match, transcript, unreadable and bridge failure distinct. Only no match can fall through to document handling. The parser runs serially. A mobile guard checks JSON structural density before the shared parser builds a tree. A refusal withholds contents even for an otherwise valid export. The budget estimates expansion and does not measure process memory.

Declare the method on `app.solstone.core.rust.PhoneRust` in `core/phone-rust`. Register the matching Kotlin method in `Rust/bridge.c` and protect its name in `platform/phone-rust/consumer-rules.pro`. Run `./gradlew :core:folders:test :core:import-client:test :platform:phone-rust:buildRust` to exercise the host library and cross-build the phone libraries. Use `make ci` and `make ci-device` for app and instrumentation tests. Check native registration again in a minified build.
