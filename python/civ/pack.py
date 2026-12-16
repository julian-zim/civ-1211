"""Fingerprint top-level JARs without extracting, loading or modifying mods."""

import argparse
from collections import Counter
import hashlib
import json
import lzma
import os
from pathlib import Path
import zipfile
import zlib


def metadata(stream):
    """Keep unknown or malformed packages in the byte inventory."""
    unknown = dict(id=None, version=None, environment="unknown")
    try:
        with zipfile.ZipFile(stream) as jar:
            info = jar.getinfo("fabric.mod.json")
            if info.file_size > 2**20:
                return dict(unknown, status="descriptor-too-large")
            raw = jar.read(info).decode("utf-8-sig")
    except KeyError:
        return dict(unknown, status="no-fabric-mod-json")
    except (zipfile.BadZipFile, RuntimeError, UnicodeError, EOFError, zlib.error, lzma.LZMAError):
        return dict(unknown, status="unreadable-archive-or-descriptor")
    status = "ok"
    try:
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            # Some packs contain literal control characters in descriptions.
            data = json.loads(raw, strict=False)
            status = "relaxed-json"
    except (ValueError, RecursionError):
        return dict(unknown, status="invalid-json")
    if not isinstance(data, dict):
        return dict(unknown, status="invalid-descriptor")
    env = data.get("environment", "*")
    if data.get("schemaVersion", 0) == 0:
        env = data.get("side", env)
        if env == "universal":
            env = "*"
    if env not in ("client", "server", "*"):
        env, status = "unknown", "invalid-descriptor"
    result = dict(environment=env, status=status)
    for key in ("id", "version"):
        value = data.get(key)
        if not isinstance(value, str) or not value or not value.isprintable():
            value, result["status"] = None, "invalid-descriptor"
        result[key] = value
    return result


def fingerprint(entries):
    payload = json.dumps(entries, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
    return hashlib.sha256(payload.encode("ascii")).hexdigest()


def inventory(mods):
    entries = []
    for path in sorted(mods.iterdir(), key=lambda p: p.name):
        if path.suffix.lower() != ".jar":
            continue
        if path.is_symlink():
            raise ValueError(f"Expected a self-contained mods directory, found link {path.name}")
        if not path.is_file():
            continue
        with path.open("rb") as f:
            start = os.fstat(f.fileno())
            checksum = hashlib.file_digest(f, "sha256").hexdigest()
            f.seek(0)
            details = metadata(f)
            end = os.fstat(f.fileno())
            if (start.st_mtime_ns, start.st_size) != (end.st_mtime_ns, end.st_size):
                raise ValueError(f"{path.name} changed during scan")
        entries.append(dict(file=path.name, bytes=start.st_size, sha256=checksum, **details))
    if not entries:
        raise ValueError("No top-level JARs found. Pass the mods directory itself.")
    return dict(format=1, fingerprint=fingerprint(entries), jars=entries)


def read_manifest(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or data.get("format") != 1 or not isinstance(data.get("jars"), list):
        raise ValueError("Expected a Civ pack manifest in format 1")
    jars = data["jars"]
    if not jars or fingerprint(jars) != data.get("fingerprint"):
        raise ValueError("Manifest fingerprint mismatch")
    for item in jars:
        if (not isinstance(item, dict) or type(item.get("bytes")) is not int
                or not all(isinstance(item.get(k), str) for k in ("file", "sha256", "status", "environment"))
                or not all(k in item and (item[k] is None or isinstance(item[k], str)) for k in ("id", "version"))):
            raise ValueError("Invalid JAR record")
    return data


def describe(entry):
    return (f"{entry['file']}  {entry['id'] or '?'}@{entry['version'] or '?'} "
            f"[{entry['environment']}]  {entry['sha256'][:12]}")


def summary(data, details=False):
    jars = data["jars"]
    env = Counter(jar["environment"] for jar in jars)
    ids = Counter(jar["id"] for jar in jars if jar["id"])
    print(f"{len(jars)} JARs, {sum(j['bytes'] for j in jars):,} bytes")
    print(f"SHA-256 {data['fingerprint']}")
    print("  ".join(f"{key}={env[key]}" for key in ("*", "client", "server", "unknown")))
    for jar in jars:
        if jar["status"] != "ok" or ids[jar["id"]] > 1:
            print(f"Review ({jar['status']}{', duplicate ID' if ids[jar['id']] > 1 else ''}) {describe(jar)}")
        elif details:
            print(describe(jar))


def compare(first, second):
    before = {item["file"]: item for item in first["jars"]}
    after = {item["file"]: item for item in second["jars"]}
    if first["fingerprint"] == second["fingerprint"]:
        print(f"Identical pack {first['fingerprint']}")
        return 0
    print(f"{first['fingerprint']} -> {second['fingerprint']}")
    for name in sorted(before.keys() | after.keys()):
        if before.get(name) == after.get(name):
            continue
        if name in before:
            print("- " + describe(before[name]))
        if name in after:
            print("+ " + describe(after[name]))
    return 1


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    scan = commands.add_parser("scan")
    scan.add_argument("mods", type=Path)
    scan.add_argument("--out", type=Path, required=True)
    show = commands.add_parser("summary")
    show.add_argument("manifest", type=Path)
    show.add_argument("--details", action="store_true")
    diff = commands.add_parser("compare")
    diff.add_argument("first", type=Path)
    diff.add_argument("second", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.command == "compare":
            return compare(read_manifest(args.first), read_manifest(args.second))
        if args.command == "summary":
            summary(read_manifest(args.manifest), args.details)
        else:
            if args.out.suffix.lower() != ".json" or args.out.resolve().is_relative_to(args.mods.resolve()):
                parser.error("Choose a new .json file outside the mods directory")
            data = inventory(args.mods)
            args.out.parent.mkdir(parents=True, exist_ok=True)
            with args.out.open("x", encoding="utf-8", newline="\n") as f:
                json.dump(data, f, indent=2, sort_keys=True)
                f.write("\n")
            summary(data)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
