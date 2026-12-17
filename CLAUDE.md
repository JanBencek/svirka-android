# Svirka for Android

## Git, CI and releases

- CI is Forgejo Actions (`.forgejo/workflows/build.yml`) on the main PC runner, since 2026-12-16. GitHub only gets the
  push mirror.
- A push to master builds the signed APK and publishes it as the rolling release on git.bencit.com (since 2026-12-17).
  The app checks `api/v1/repos/jan/svirka-android/releases/latest` for updates and downloads
  `releases/download/latest/Svirka.apk`.
- A bridge part of the release step still also publishes on GitHub (secret GH_RELEASE_TOKEN) for older installs, which
  look there. Delete it after about a week (from 2026-12-17).
- Uploads over 100 MB to git.bencit.com go over Tailscale (`curl --resolve git.bencit.com:443:100.112.41.121`), because
  Cloudflare refuses them.
- The screenshot workflow stays on GitHub (`.github/workflows/screenshots.yml`), started by hand: its emulator needs KVM.
- To push to master without a release, end the commit message with `[skip ci]`.
- Measured run times on GitHub, before the move (successful runs, median, with p90 in brackets): build 6 minutes (7),
  screenshots 10 minutes (14).
