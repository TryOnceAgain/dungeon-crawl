# Upload note (sanitized copy)

Private source mirror of the Android game 《地牢探险》 (dungeon-crawl),
version see `VERSION`. Refreshed by `sync-dungeon.sh` in the
maintainer's local `github-upload/` folder (not part of this repo)
after each release.

Excluded: `debug.keystore` (signing key, reused locally for upgrade
installs), built APKs, `build-manual/`, local screenshots/captures,
and any credential files. The only network endpoint in the source is
the public update site `https://dixia-tanxian.pages.dev`.

To build: place `debug.keystore` in the project root, then run
`./build.sh` (needs the local Android SDK paths it references).
