#!/usr/bin/env python3
"""Create small APK update patches + update-manifest.json for Tana Kosam releases.

Requires the Python package `bsdiff4` (pip install bsdiff4).

Example (release v1.17.13 with patches from v1.17.12 and v1.17.11):
  python3 scripts/make_update_patch.py \
    --new-version 1.17.13 --new-version-code 41 \
    --new-apk /path/to/TanaKosam-v1.17.13.apk \
    --old 1.17.12:40:/path/to/TanaKosam-v1.17.12.apk \
    --old 1.17.11:39:/path/to/TanaKosam-v1.17.11.apk \
    --out-dir /path/to/update-assets

Upload the generated .patch files and update-manifest.json to the GitHub release
alongside the new APK.
"""
import argparse
import hashlib
import json
import os
import sys

try:
    import bsdiff4
except ImportError:
    sys.exit("bsdiff4 is required: pip install bsdiff4")


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_old(spec: str):
    parts = spec.split(":", 2)
    if len(parts) != 3:
        raise argparse.ArgumentTypeError("--old must be VERSION:VERSION_CODE:PATH")
    version, code, path = parts
    try:
        version_code = int(code)
    except ValueError:
        raise argparse.ArgumentTypeError("--old version code must be an integer")
    if not os.path.isfile(path):
        raise argparse.ArgumentTypeError(f"--old APK not found: {path}")
    return version.lstrip("vV"), version_code, path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--new-version", required=True)
    parser.add_argument("--new-version-code", required=True, type=int)
    parser.add_argument("--new-apk", required=True)
    parser.add_argument("--old", action="append", required=True, type=parse_old,
                        metavar="VERSION:CODE:PATH", help="old APK to build a patch from (repeatable)")
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--verify", action="store_true", help="apply each patch and verify it rebuilds the new APK")
    args = parser.parse_args()

    version = args.new_version.lstrip("vV")
    if not os.path.isfile(args.new_apk):
        sys.exit(f"New APK not found: {args.new_apk}")
    os.makedirs(args.out_dir, exist_ok=True)

    new_sha = sha256_file(args.new_apk)
    new_size = os.path.getsize(args.new_apk)
    apk_name = f"TanaKosam-v{version}.apk"
    manifest = {
        "version": version,
        "version_code": args.new_version_code,
        "apk": {
            "name": apk_name,
            "sha256": new_sha,
            "size": new_size,
        },
        "patches": [],
    }

    for old_version, old_code, old_path in args.old:
        old_version = old_version.lstrip("vV")
        if old_version == version:
            sys.exit(f"Old version {old_version} is the same as the new version")
        patch_name = f"TanaKosam-v{old_version}-to-v{version}.patch"
        patch_path = os.path.join(args.out_dir, patch_name)
        print(f"Creating {patch_name} from {old_path} ({os.path.getsize(old_path)} bytes) ...", flush=True)
        bsdiff4.file_diff(old_path, args.new_apk, patch_path)
        patch_sha = sha256_file(patch_path)
        patch_size = os.path.getsize(patch_path)
        if args.verify:
            check_path = patch_path + ".verify.apk"
            try:
                bsdiff4.file_patch(old_path, check_path, patch_path)
                if sha256_file(check_path) != new_sha:
                    sys.exit(f"Verification failed for {patch_name}")
            finally:
                try:
                    os.remove(check_path)
                except FileNotFoundError:
                    pass
        manifest["patches"].append({
            "from_version": old_version,
            "from_version_code": old_code,
            "from_apk_sha256": sha256_file(old_path),
            "name": patch_name,
            "size": patch_size,
            "sha256": patch_sha,
        })
        print(f"  {patch_size} bytes, sha256={patch_sha}", flush=True)

    manifest_path = os.path.join(args.out_dir, "update-manifest.json")
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
        f.write("\n")
    print(f"Wrote {manifest_path}")
    print(json.dumps(manifest, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
