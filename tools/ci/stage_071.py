"""One reviewed R2 only. No release creation, publication, tag operations or asset replacement."""
import concurrent.futures, hashlib, http.client, io, json, os, re, stat, subprocess, tempfile, zipfile
from pathlib import Path
from urllib import error, parse, request

REPO = "Nelxi/ghostly-vpn"
REF = "refs/heads/ci/stage-desktop-0.3.71-r2"
TARGET = "967dfa10d3ebd458032c2211d2c87f86b8b67654"
DESKTOP = "060280afa3d4571ac2694dbeaf520804f9d9f776"
TAG = "v0.3.71"
TOKEN = ""
RUNS = {48928351541: TARGET, 48928362610: DESKTOP}
WIN = ("Ghostly-Windows.exe", "Ghostly-Windows-Portable.zip")
LINUX = ("Ghostly-Linux.deb", "Ghostly-Linux.rpm", "Ghostly-Linux.tar.gz",
         "PKGBUILD", "ghostly-bin-0.3.71.ebuild", "SHA256-Linux.txt")
ARM = ("Ghostly-macOS-AppleSilicon.dmg", "SHA256-macOS-AppleSilicon.txt")
INTEL = ("Ghostly-macOS-Intel.dmg", "SHA256-macOS-Intel.txt")
NAMES = set(WIN + LINUX + ARM + INTEL)
DRAFT_ID = "479147568"
PINS = [
    (48928351541, 16597285750, "ghostly-windows-release-candidate", 287185120,
     "sha256:8b3087637de28db36705e48e8b2a2598512e82b682c26431704a5b2e2d6f6d1d", WIN),
    (48928362610, 16597186049, "ghostly-candidate-macOS-Intel", 178332854,
     "sha256:34a1f4a1cc00cc3ad1bf93b0ec1c6a4b5b182af2979b4b63e90a363d51e4e6bb", INTEL),
    (48928362610, 16596303739, "ghostly-candidate-Linux", 473611383,
     "sha256:b01df6ac8fea5254d50a208940ba1f06681b91777cad8df30c4c36d2232433a6", LINUX),
    (48928362610, 16596294363, "ghostly-candidate-macOS-AppleSilicon", 173516355,
     "sha256:b19fe0d59dd2dc537c9ed59f39e410fe1edb7714ed927c436b44bf86cefe0ede", ARM),
]
BLOCK = 512 * 1024

def require(test, reason):
    if not test:
        raise ValueError(reason)

def headers():
    return {"Authorization": "Bearer " + TOKEN, "User-Agent": "Ghostly-R2-stage",
            "Accept": "application/vnd.github+json", "Cache-Control": "no-cache"}

class NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None

def api(path):
    url = "https://api.github.com/repos/" + REPO + path
    return request.build_opener(NoRedirect).open(request.Request(url, headers=headers()), timeout=45)

def get(path):
    with api(path) as r:
        return json.load(r)

def copy_hash(src, write=None, limit=256 << 20):
    n, h = 0, hashlib.sha256()
    while data := src.read(BLOCK):
        n += len(data)
        require(n <= limit, "oversize file")
        h.update(data)
        if write:
            write(data)
    return n, "sha256:" + h.hexdigest()

def unpack(path, folder, names):
    out = {}
    with zipfile.ZipFile(path) as z:
        require(len(z.infolist()) == len(names) and set(z.namelist()) == set(names), "ZIP names")
        for i in z.infolist():
            require(i.orig_filename == i.filename and not (i.flag_bits & 1)
                    and stat.S_IFMT(i.external_attr >> 16) in (0, stat.S_IFREG), "ZIP entry")
            limit = (1 if i.filename.endswith((".txt", ".ebuild")) or i.filename == "PKGBUILD" else 256) << 20
            require(0 < i.file_size <= limit, "ZIP size")
            with z.open(i) as src, (folder / i.filename).open("xb") as dst:
                fp = copy_hash(src, dst.write, limit)  # ZipExtFile checks CRC at EOF
            require(fp[0] == i.file_size, "short ZIP member")
            out[i.filename] = fp
    return out

def download(folder, pin):
    run, aid, name, size, digest, names = pin
    route = f"/actions/artifacts/{aid}"
    a = get(route)
    w = a["workflow_run"]
    require((a["id"], a["name"], a["size_in_bytes"], a["digest"], a["expired"]) ==
            (aid, name, size, digest, False) and w["id"] == run and w["head_sha"] == RUNS[run]
            and w["head_repository_id"] == w["repository_id"] == 1388949750, "artifact drift")
    try:
        with api(route + "/zip"):
            raise ValueError("missing artifact redirect")
    except error.HTTPError as e:
        require(e.code == 302, "artifact redirect status")
        location = e.headers["Location"]
        e.close()
    url = parse.urlsplit(location)
    require(url.scheme == "https" and not url.username and url.port in (None, 443) and
            (url.hostname or "").endswith((".blob.core.windows.net", ".githubusercontent.com")), "artifact host")
    raw = folder / f"{aid}.zip"
    # Anonymous signed URL only; never forward repository credentials.
    with request.build_opener(NoRedirect).open(location, timeout=90) as src, raw.open("xb") as dst:
        require(copy_hash(src, dst.write, size) == (size, digest), "artifact digest")
    out = unpack(raw, folder, names)
    print("verified", name, size, digest, flush=True)
    return out

def checksums(folder, expected):
    require(set(expected) == NAMES, "incomplete asset set")
    for group in (LINUX, ARM, INTEL):
        rows = (folder / group[-1]).read_text("ascii").splitlines()
        want = {expected[n][1][7:] + "  " + n for n in group[:-1]}
        require(len(rows) == len(want) and set(rows) == want, "checksum contents")
    packaging = Path(__file__).resolve().parents[2] / "packaging"
    pkg = (packaging / "arch/PKGBUILD.in").read_text("utf-8")
    pkg = pkg.replace("@VERSION@", TAG[1:]).replace("@SHA256@", expected[LINUX[2]][1][7:])
    require((folder / "PKGBUILD").read_text("utf-8") == pkg, "Arch metadata")
    gentoo = (packaging / "gentoo/net-vpn/ghostly-bin/ghostly-bin.ebuild.in").read_text("utf-8")
    require((folder / LINUX[4]).read_text("utf-8") == gentoo, "Gentoo metadata")
    for n, magic in [(LINUX[0], b"!<arch>\n"), (LINUX[1], bytes.fromhex("edabeedb")), (LINUX[2], b"\x1f\x8b"), (WIN[0], b"MZ")]:
        with (folder / n).open("rb") as f:
            require(f.read(len(magic)) == magic, "file header")

def windows(folder):
    cmd = "[Diagnostics.FileVersionInfo]::GetVersionInfo($env:INSTALLER_PATH).ProductVersion"
    version = subprocess.check_output(["pwsh", "-NoProfile", "-NonInteractive", "-Command", cmd],
        env=dict(os.environ, INSTALLER_PATH=str(folder / WIN[0])), text=True, timeout=20).strip()
    require(version in ("0.3.71", "0.3.71.0"), "installer ProductVersion")
    classes = ("MainKt", "TrayTarget", "WindowsTray")
    package = "app.ghostly.desktop."
    prefix = "Ghostly/app/"
    jar = folder / "inspect.jar"
    hits = 0
    with zipfile.ZipFile(folder / WIN[1]) as z:
        paths = set()
        for i in z.infolist():
            parts = i.filename.removesuffix("/").split("/")
            key = "/".join(parts).casefold()
            require(i.orig_filename == i.filename and parts[0] == "Ghostly" and
                    all(p and p == p.rstrip(". ") and ":" not in p and chr(92) not in p for p in parts)
                    and key not in paths and not (i.flag_bits & 1)
                    and stat.S_IFMT(i.external_attr >> 16) in (0, stat.S_IFDIR if i.is_dir() else stat.S_IFREG),
                    "unsafe portable entry")
            paths.add(key)
        require(sum(i.file_size for i in z.infolist()) <= 2 << 30 and z.testzip() is None, "portable CRC")
        require(z.read("Ghostly/portable").strip() == b"Ghostly portable 0.3.71", "portable marker")
        cfg = z.read(prefix + "Ghostly.cfg").decode("utf-8-sig").splitlines()
        require([v for v in cfg if v.startswith("java-options=-Djpackage.app-version=")] ==
                ["java-options=-Djpackage.app-version=0.3.71"], "portable cfg")
        for i in z.infolist():
            if not (i.filename.startswith(prefix) and i.filename.endswith(".jar")):
                continue
            require(i.file_size <= 192 << 20, "oversized JAR")
            data = z.read(i)
            with zipfile.ZipFile(io.BytesIO(data)) as app:
                if "app/ghostly/desktop/MainKt.class" not in app.namelist():
                    continue
                require(all((package + c).replace(".", "/") + ".class" in app.namelist() for c in classes), "tray classes")
                jar.write_bytes(data)
                hits += 1
    require(hits == 1, "app JAR count")
    javap = Path(os.environ["JAVA_HOME_21_X64"]) / "bin" / "javap.exe"
    output = subprocess.check_output([javap, "-classpath", jar, "-public", *[package+c for c in classes]],
                                     text=True, timeout=45)
    require("void main(java.lang.String[])" in output, "desktop entry point")
    print("Windows 0.3.71 metadata + javap OK; no application execution")

def match(asset, name, fp):
    require(asset["name"] == name and asset["state"] == "uploaded" and type(asset["size"]) is int and
            (asset["size"], asset["digest"]) == fp and type(asset["id"]) is int and asset["id"] > 0,
            "remote asset mismatch")
    return asset["id"], *fp

def release(rid, expected):
    require(str(rid) == DRAFT_ID, "release ID")
    route = f"/releases/{rid}"
    r = get(route)
    require(type(r["id"]) is int and r["id"] == int(rid) and r["draft"] is True and r["published_at"] is None
            and r["tag_name"] == TAG and r["target_commitish"] == TARGET, "wrong draft")
    assets = get(route + "/assets?per_page=100")
    require(len(assets) == len({v["id"] for v in assets}) == len({v["name"] for v in assets})
            and len(assets) <= len(NAMES), "duplicate assets")
    seen = {}
    for a in assets:
        n = a["name"]
        require(n in NAMES and type(a["size"]) is int and a["size"] > 0
                and re.fullmatch("sha256:[0-9a-f]{64}", a["digest"] or ""), "unknown or incomplete asset")
        fp = expected[n] if n in NAMES and expected is not None else (a["size"], a["digest"])
        seen[n] = match(a, n, fp)
    return seen

def upload(rid, name, path, fp):
    require(name in NAMES and str(rid) == DRAFT_ID, "upload target")
    client = http.client.HTTPSConnection("uploads.github.com", timeout=120)
    try:
        client.putrequest("POST", f"/repos/{REPO}/releases/{rid}/assets?name={parse.quote(name)}")
        for k, v in headers().items():
            client.putheader(k, v)
        client.putheader("Content-Type", "application/octet-stream")
        client.putheader("Content-Length", str(fp[0]))
        client.endheaders()
        with path.open("rb") as f:
            require(copy_hash(f, client.send, fp[0]) == fp, "local stream changed")
        resp = client.getresponse()
        require(resp.status == 201, "upload unconfirmed; inspect draft before rerun")
        return json.load(resp)
    finally:
        client.close()

def stage(rid, folder, expected, initial=None):
    require(set(expected) == NAMES, "incomplete set")
    seen = release(rid, expected)
    require(initial is None or initial == seen, "draft changed during download")
    for name in sorted(NAMES):
        fp = expected[name]
        with (folder / name).open("rb") as f:
            require(copy_hash(f) == fp, "changed local bytes")
        current = release(rid, expected)
        require(current == seen, "concurrent change")
        if name not in seen:
            seen[name] = match(upload(rid, name, folder / name, fp), name, fp)
            require(release(rid, expected) == seen, "unconfirmed asset")
        print("confirmed", name, *fp, flush=True)
    require(NAMES <= set(seen) and release(rid, expected) == seen, "incomplete draft")

def main():
    global TOKEN
    require(os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch" and os.environ["GITHUB_REF"] == REF
            and os.environ["GITHUB_REPOSITORY"] == REPO and os.environ["RUNNER_OS"] == "Windows", "wrong context")
    TOKEN = os.environ.pop("STAGE_TOKEN")
    rid = os.environ["RELEASE_ID"]
    initial = release(rid, None)
    commit = get("/commits/" + os.environ["GITHUB_SHA"])
    require([p["sha"] for p in commit["parents"]] == [TARGET] and
            {f["filename"] for f in commit["files"]} ==
            {".github/workflows/release-desktop.yml", "tools/ci/stage_071.py"}, "CI-only commit required")
    for run, sha in RUNS.items():
        r = get(f"/actions/runs/{run}")
        require(r["id"] == run and r["head_sha"] == sha and r["repository"]["full_name"] == REPO and
                r["event"] == "workflow_dispatch" and r["run_attempt"] == 1 and
                r["status"] == "completed" and r["conclusion"] == "success", "wrong R2 run")
    with tempfile.TemporaryDirectory() as td:
        folder = Path(td)
        expected = {}
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            for produced in pool.map(lambda p: download(folder, p), PINS):
                expected.update(produced)
        checksums(folder, expected)
        windows(folder)
        stage(rid, folder, expected, initial)
    print("Twelve verified desktop assets. Draft only.")

if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        # Never log signed URLs, credentials or response bodies.
        raise SystemExit(str(exc) if type(exc) is ValueError else "Stopped: " + type(exc).__name__)
