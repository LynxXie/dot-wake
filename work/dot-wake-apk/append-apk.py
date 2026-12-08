import stat
import sys
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile, ZipInfo


def append_file(apk, source, name, compression):
    entry = ZipInfo(name)
    entry.create_system = 3
    entry.external_attr = (stat.S_IFREG | 0o644) << 16
    apk.writestr(entry, source.read_bytes(), compress_type=compression)


def main():
    apk_path, dex_dir, native_dir = map(Path, sys.argv[1:])
    dex_files = sorted(dex_dir.glob("classes*.dex"))
    if not dex_files:
        raise SystemExit("D8 produced no DEX files")
    # Preserve AAPT2's packed resource entries and existing local headers.
    with ZipFile(apk_path, "a", allowZip64=False) as apk:
        for entry in apk.infolist():
            if entry.filename.startswith("assets/kws/") and not entry.is_dir():
                entry.create_system = 3
                entry.external_attr = (stat.S_IFREG | 0o644) << 16
        for source in dex_files:
            append_file(apk, source, source.name, ZIP_DEFLATED)
        for source in sorted(native_dir.glob("*/*.so")):
            append_file(apk, source, "lib/" + source.relative_to(native_dir).as_posix(), ZIP_STORED)


if __name__ == "__main__":
    main()
