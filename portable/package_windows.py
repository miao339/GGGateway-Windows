"""Assemble the public Windows x64 archive from the built app and an official JRE."""
import argparse
import re
import hashlib
from pathlib import Path, PurePosixPath
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parents[1]
JRE_SHA256 = "e15ee1e54a5a3b38027a09cedfa87bc3348d7dd3ce50866dd3d9671d7fffc6c1"
# 预置签名器，让用户解压即用；MIT 允许再分发，署名与来源见 licenses/WAA-SIGNER.md。
SIGNER_SHA256 = "fd8e11274445ed2bf8572f3c3764d35bf9ccd97898dfe9ef758960dd61c82fae"
ARCHIVE_NAME = "GGGateway-2333-windows-x64.zip"
APP_JAR = "gggateway-windows-candidate.jar"
LICENSE_FILES = (
    "Apache-2.0.txt", "kotlin-COPYRIGHT.txt", "kotlin-NOTICE.txt",
    "kotlinx-coroutines-NOTICE.txt", "kotlinx-io-NOTICE.txt",
    "kotlinx-serialization-NOTICE.txt", "MPL-2.0.txt", "okhttp-publicsuffix-NOTICE.txt",
    "SillyTavern-AGPL-3.0.txt", "SLF4J-MIT.txt", "THIRD-PARTY.md",
    "AIStudio2API-MIT.txt", "WAA-SIGNER.md",
)

def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def add_bytes(archive, name, data):
    info = ZipInfo("GGGateway-2333/" + name)
    info.create_system = 0
    info.external_attr = 0x20
    archive.writestr(info, data, compress_type=ZIP_DEFLATED, compresslevel=6)

def add_runtime(archive, runtime):
    if sha256(runtime) != JRE_SHA256:
        raise ValueError("The runtime does not match the pinned official Windows x64 JRE")
    with ZipFile(runtime) as source:
        files = [entry for entry in source.infolist() if not entry.is_dir()]
        roots = {PurePosixPath(entry.filename).parts[0] for entry in files}
        if len(roots) != 1:
            raise ValueError("Unexpected JRE directory structure")
        names = set()
        for entry in sorted(files, key=lambda item: item.filename):
            path = PurePosixPath(entry.filename)
            if path.is_absolute() or ".." in path.parts or len(path.parts) < 2 or "\\" in entry.filename:
                raise ValueError("Unsafe JRE archive entry")
            name = path.relative_to(path.parts[0]).as_posix()
            if name.lower() in names:
                raise ValueError("Duplicate JRE archive entry")
            names.add(name.lower())
            add_bytes(archive, "runtime/" + name, source.read(entry))
        if not {"bin/java.exe", "legal/java.base/license", "release"}.issubset(names):
            raise ValueError("Incomplete JRE or missing terms")

def add_libraries(archive):
    lib = ROOT / "build/install/gggateway-windows-candidate/lib"
    manifest = (ROOT / "portable/dependencies.sha256").read_text(encoding="ascii")
    expected = {}
    for line in manifest.splitlines():
        digest, name = line.split("  ")
        expected[name] = digest
    actual = {jar.name for jar in lib.iterdir() if jar.is_file()}
    if actual != set(expected) | {APP_JAR}:
        raise ValueError("The compiled library set differs from the release dependency manifest")
    for name in sorted(actual):
        path = lib / name
        if name in expected and sha256(path) != expected[name]:
            raise ValueError("Dependency hash mismatch: " + name)
        add_bytes(archive, "lib/" + name, path.read_bytes())

def add_signer(archive, signer):
    """预置 waa-signer.exe 到 bin/，让用户解压即用。

    这是可选的第三方组件（MIT），预置它只是省掉用户手动下载的一步；
    删掉它程序仍能启动并回放记录。哈希固定，避免打包到错误或被篡改的文件。
    """
    if sha256(signer) != SIGNER_SHA256:
        raise ValueError("The signing component does not match the pinned waa-signer binary")
    data = signer.read_bytes()
    info = ZipInfo("GGGateway-2333/bin/waa-signer.exe")
    info.create_system = 0
    # 0o644：普通文件，可执行位对 Windows 无意义，但要保持确定性。
    info.external_attr = 0o100644 << 16
    archive.writestr(info, data, compress_type=ZIP_DEFLATED, compresslevel=6)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True, help="Release tag, for example v0.4.4")
    parser.add_argument("--jre-zip", required=True, type=Path)
    parser.add_argument(
        "--signer",
        required=True,
        type=Path,
        help="Path to the waa-signer.exe to bundle (see licenses/WAA-SIGNER.md).",
    )
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"v(?:0|[1-9][0-9]{0,7})(?:\.(?:0|[1-9][0-9]{0,7})){2}", args.version):
        raise ValueError("Expected a stable vMAJOR.MINOR.PATCH tag")
    if not args.signer.is_file():
        raise ValueError(f"Signing component not found: {args.signer}")
    args.out.mkdir(parents=True, exist_ok=True)
    target = args.out / ARCHIVE_NAME
    partial = target.with_suffix(".zip.part")
    try:
        with ZipFile(partial, "w") as archive:
            launcher = (ROOT / "portable/Start.bat").read_bytes().replace(b"\r\n", b"\n")
            add_bytes(archive, "Start.bat", launcher.replace(b"\n", b"\r\n"))
            for name in ("LICENSE", "NOTICE.md", "README.md"):
                data = (ROOT / name).read_bytes()
                if name in {"NOTICE.md", "README.md"}:
                    # Keep package links to the corresponding source current on later automated releases.
                    tag = args.version.encode("ascii")
                    data = re.sub(rb"(https://github\.com/miao339/GGGateway-Windows/(?:blob|tree)/)v\d+\.\d+\.\d+",
                                  lambda m: m[1] + tag, data)
                    data = re.sub(rb"\[v\d+\.\d+\.\d+\]\(https://github\.com/miao339/GGGateway-Windows/tree/",
                                  b"[" + tag + b"](https://github.com/miao339/GGGateway-Windows/tree/", data)
                add_bytes(archive, name, data)
            add_bytes(archive, "使用说明.txt", (ROOT / "portable/使用说明.txt").read_bytes())
            for name in ("index.js", "manifest.json"):
                add_bytes(archive, "gggateway-monitor/" + name, (ROOT / "integrations/gggateway-monitor" / name).read_bytes())
            for name in LICENSE_FILES:
                add_bytes(archive, "licenses/" + name, (ROOT / "licenses" / name).read_bytes())
            add_bytes(archive, "vendor/GGGateway/LICENSE", (ROOT / "vendor/GGGateway/LICENSE").read_bytes())
            add_signer(archive, args.signer)
            add_libraries(archive)
            add_runtime(archive, args.jre_zip)
            add_bytes(archive, "VERSION", (args.version + "\n").encode("ascii"))
            # Only these files belong to the updater. Never enumerate the user's installation.
            rows = [hashlib.sha256(archive.read(name)).hexdigest() + "  " + name.split("/", 1)[1]
                    for name in sorted(archive.namelist())]
            add_bytes(archive, "portable-files.sha256", ("\n".join(rows) + "\n").encode("utf-8"))
        partial.replace(target)
    finally:
        partial.unlink(missing_ok=True)
    (args.out / "SHA256SUMS.txt").write_text(
        sha256(target) + "  " + target.name + "\n", encoding="ascii", newline="\n"
    )
    print("Created", target.name)

if __name__ == "__main__":
    main()
