"""Assemble verified CI packages into a complete, versioned release."""
import hashlib
import json
import shutil
from pathlib import Path

version = "0.3.83"
out = Path("out")
out.mkdir()
android = Path("artifacts/ghostly-android-release-candidate")
for abi, target in {"arm64-v8a": "Ghostly-Android.apk", "armeabi-v7a": "Ghostly-Android-armv7.apk", "x86": "Ghostly-Android-x86.apk", "x86_64": "Ghostly-Android-x86_64.apk", "universal": "Ghostly-Android-universal.apk"}.items():
    matches = list(android.glob(f"*-{abi}-release.apk"))
    if len(matches) != 1:
        raise ValueError(f"Expected one signed APK for {abi}: {matches}")
    shutil.copyfile(matches[0], out / target)
for folder in ["ghostly-windows-release-candidate", "ghostly-Linux", "ghostly-macOS-AppleSilicon", "ghostly-macOS-Intel"]:
    for path in (Path("artifacts") / folder).iterdir():
        if path.is_file():
            shutil.copyfile(path, out / path.name)
required = ["Ghostly-Android.apk", "Ghostly-Android-armv7.apk", "Ghostly-Android-universal.apk", "Ghostly-Windows.exe", "Ghostly-Windows-Portable.zip"]
for name in required + ["Ghostly-Linux.deb", "Ghostly-Linux.rpm", "Ghostly-Linux.tar.gz", "Ghostly-macOS-AppleSilicon.dmg", "Ghostly-macOS-Intel.dmg", "PKGBUILD", f"ghostly-bin-{version}.ebuild"]:
    if not (out / name).is_file() or (out / name).stat().st_size == 0:
        raise ValueError(f"Missing package: {name}")
files = {}
checksums = []
for path in sorted(out.iterdir()):
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    checksums.append(f"{digest}  {path.name}\n")
    if path.name in required:
        files[path.name] = {"size": path.stat().st_size, "sha256": digest, "version": version, "notes": ["Ghostly 0.3.83"]}
(out / "SHA256SUMS.txt").write_text("".join(checksums), encoding="ascii")
(out / "latest.json").write_text(json.dumps({"version": version, "files": files, "github": "https://github.com/Nelxi/ghostly-vpn/releases/latest"}, indent=2) + "\n", encoding="utf-8")
