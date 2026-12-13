"""Check actual packages before attachment; do not install or run the VPN."""
import argparse
import hashlib
import os
import platform
import plistlib
import re
import stat
import subprocess
import tarfile
import tempfile
from pathlib import Path

MODES = {"xray": 0o755, "prizrak-core": 0o755, "geoip.dat": 0o644, "geosite.dat": 0o644}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def verify_entries(entries, prefix, label):
    found = {}
    for raw, mode, regular in entries:
        name = raw.removeprefix("./").removeprefix("/")
        head, _, base = name.rpartition("/")
        if head != prefix or base not in MODES:
            continue
        require(regular and base not in found, f"{label}: unexpected or duplicate {base}")
        found[base] = mode & 0o7777
    require(found == MODES, f"{label}: expected {MODES}, found {found}")
    print(f"{label}: both cores 0755, both geodata files 0644")


def linux_files(prefix):
    base = prefix.removesuffix("/lib/app/resources")
    return {f"{prefix}/{name}": name for name in MODES} | {
        f"{base}/bin/Ghostly": "launcher",
        f"{base}/lib/app/Ghostly.cfg": "config",
    }


def verify_linux_files(files, label):
    require(set(files) == set(MODES) | {"launcher", "config"}, f"{label}: missing payload")
    for key, (mode, size, sha) in files.items():
        require(size > 0 and re.fullmatch(r"[a-fA-F0-9]{64}", sha), f"{label}: invalid {key}")
        if key != "config":
            require(mode == MODES.get(key, 0o755), f"{label}: wrong permissions for {key}")
    return {k: (size, sha.lower()) for k, (_, size, sha) in files.items() if k in MODES}


def verify_tar(archive, prefix, label, version):
    wanted = linux_files(prefix)
    files = {}
    for entry in archive:
        key = wanted.get(entry.name.removeprefix("./").removeprefix("/"))
        if key is None:
            continue
        require(entry.isfile() and key not in files and entry.size > 0, f"{label}: invalid {key}")
        digest = hashlib.sha256()
        with archive.extractfile(entry) as stream:
            if key == "config":
                require(entry.size < 1048576, f"{label}: invalid config size")
                body = stream.read()
                versions = [line for line in body.splitlines() if line.startswith(b"java-options=-Djpackage.app-version=")]
                require(versions == [f"java-options=-Djpackage.app-version={version}".encode()], f"{label}: wrong app version")
                digest.update(body)
            else:
                first = stream.read(20)
                if key in ("launcher", "xray", "prizrak-core"):
                    require(first[:6] == b"\x7fELF\x02\x01" and first[18:20] == b"\x3e\x00", f"{label}: wrong ELF for {key}")
                digest.update(first)
                for chunk in iter(lambda: stream.read(65536), b""):
                    digest.update(chunk)
        files[key] = (entry.mode & 0o7777, entry.size, digest.hexdigest())
    return verify_linux_files(files, label)


def verify_rpm_rows(rows, prefix):
    wanted = linux_files(prefix)
    files = {}
    for line in rows.splitlines():
        path, raw, digest, size = line.rsplit("\t", 3)
        key = wanted.get(path.removeprefix("./").removeprefix("/"))
        if key is None:
            continue
        mode = int(raw, 8)
        require(stat.S_ISREG(mode) and key not in files, f"RPM: invalid {key}")
        files[key] = (mode & 0o7777, int(size), digest)
    return verify_linux_files(files, "RPM")


def query(*args):
    return subprocess.check_output(args, text=True).strip()


def verify_linux(out, version):
    deb = out / "Ghostly-Linux.deb"
    rpm = out / "Ghostly-Linux.rpm"
    prefix = "opt/ghostly/lib/app/resources"
    require(query("dpkg-deb", "-f", deb, "Version").split("-")[0] == version, "DEB version")
    require(query("rpm", "-qp", "--qf", "%{VERSION}", rpm) == version, "RPM version")
    with subprocess.Popen(["dpkg-deb", "--fsys-tarfile", deb], stdout=subprocess.PIPE) as proc:
        try:
            with tarfile.open(fileobj=proc.stdout, mode="r|") as archive:
                deb_payload = verify_tar(archive, prefix, "DEB", version)
            while proc.stdout.read(65536):
                pass
        finally:
            proc.stdout.close()
        require(proc.wait() == 0, "DEB payload failed")
    require(query("rpm", "-qp", "--qf", "%{ARCH}:%{FILEDIGESTALGO}", rpm) == "x86_64:8", "RPM CPU or digest type")
    rows = query("rpm", "-qp", "--qf", "[%{FILENAMES}\\t%{FILEMODES:octal}\\t%{FILEDIGESTS}\\t%{FILESIZES}\\n]", rpm)
    rpm_payload = verify_rpm_rows(rows, prefix)
    with tarfile.open(out / "Ghostly-Linux.tar.gz", mode="r|gz") as archive:
        tar_payload = verify_tar(archive, "Ghostly/lib/app/resources", "tar.gz", version)
    require(deb_payload == rpm_payload == tar_payload, "Linux packages: resource size or SHA-256 mismatch")


def verify_mac(out, version, suffix):
    cpu = {"macOS-AppleSilicon": "arm64", "macOS-Intel": "x86_64"}[suffix]
    require(platform.machine() == cpu, "runner CPU mismatch")
    dmg = out / f"Ghostly-{suffix}.dmg"
    # Never recursively clean up a mount point if hdiutil detach fails.
    mount = Path(tempfile.mkdtemp(prefix="ghostly-verify-"))
    try:
        subprocess.run(["hdiutil", "attach", "-readonly", "-nobrowse", "-noautoopen",
                        "-mountpoint", mount, dmg], check=True)
        try:
            root = mount / "Ghostly.app/Contents"
            info = plistlib.loads((root / "Info.plist").read_bytes())
            expected = "1." + version.split(".", 1)[1]
            require(info["CFBundleIdentifier"] == "app.ghostly.desktop", "bundle ID")
            require(info["CFBundleShortVersionString"] == expected and
                    info["CFBundleVersion"] == expected, "bundle version")
            directory = root / "app/resources"
            rows = []
            for name in MODES:
                path = directory / name
                mode = path.lstat().st_mode
                rows.append((name, mode, stat.S_ISREG(mode)))
            verify_entries(rows, "", suffix)
            for name in ["MacOS/Ghostly", "runtime/Contents/Home/lib/server/libjvm.dylib",
                         "app/resources/xray", "app/resources/prizrak-core"]:
                path = root / name
                require(query("lipo", "-archs", path).split() == [cpu], f"wrong CPU: {name}")
            launcher = (root / "MacOS/Ghostly").lstat()
            require(stat.S_ISREG(launcher.st_mode) and stat.S_IMODE(launcher.st_mode) == 0o755, "launcher not executable")
        finally:
            subprocess.run(["hdiutil", "detach", mount], check=True)
    finally:
        if mount.is_dir() and not os.path.ismount(mount):
            mount.rmdir()


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("suffix", choices=("Linux", "macOS-AppleSilicon", "macOS-Intel"))
    cli.add_argument("--out", type=Path, default=Path("out"))
    args = cli.parse_args()
    gradle = Path("desktopApp/build.gradle.kts").read_text(encoding="utf-8-sig")
    matches = re.findall(r'^val ghostlyVersion = "([0-9]+\.[0-9]+\.[0-9]+)"$', gradle, re.M)
    require(len(matches) == 1, "unknown package version")
    if args.suffix == "Linux":
        verify_linux(args.out, matches[0])
    else:
        verify_mac(args.out, matches[0], args.suffix)
