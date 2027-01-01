# Release helpers

## Small APK updates (delta patches)

Starting with v1.17.13 the app checks the latest GitHub release for `update-manifest.json`.
If the manifest has a patch whose `from_version` matches the installed app, the app downloads
only the `.patch` asset, rebuilds the new APK from the installed base APK on-device
(`BSDIFF40` via `ApkPatch`), verifies the SHA-256 and signing certificate, and opens Android's
installer. When no matching patch exists (or anything fails), it automatically falls back to
downloading the full APK.

Generate patches and the manifest before publishing a release:

```bash
pip install bsdiff4   # one-time, on the release machine
python3 scripts/make_update_patch.py \
  --new-version 1.17.14 \
  --new-version-code 42 \
  --new-apk ~/storage/downloads/TanaKosam-v1.17.14.apk \
  --old 1.17.13:41:$HOME/storage/downloads/TanaKosam-v1.17.13.apk \
  --out-dir /tmp/tanakosam-v1.17.14-update \
  --verify
```

Upload the generated `TanaKosam-v*-to-v*.patch` files and `update-manifest.json` to the same
GitHub release as the APK. Keep patches for at least the previous few versions so users who
skip a release can still use a small update.
