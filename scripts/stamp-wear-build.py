#!/usr/bin/env python3
"""Set the Wear identity to match its phone before building; do not commit the stamp."""

import argparse
import re
from pathlib import Path


def stamp(module: Path, name: str, code: str, flavor: str, channel: str) -> None:
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.+-]+)?", name):
        raise ValueError("invalid version name")
    if not re.fullmatch(r"[1-9][0-9]*", code):
        raise ValueError("invalid version code")
    if flavor not in ("foss", "google") or channel not in ("dev", "snapshot", "release"):
        raise ValueError("invalid flavor or channel")
    application_id = "com.geeksville.mesh" if channel == "release" else f"com.geeksville.mesh.{flavor}.debug"
    values = {
        "applicationId": application_id,
        "versionCode": code,
        "versionName": f"{name} ({code}) {flavor}",
    }
    text = module.read_text(encoding="utf-8")
    for key, value in values.items():
        text, count = re.subn(rf"(?m)^(    {key}: )[^\r\n]+", lambda m: m.group(1) + value, text)
        if count != 1:
            raise ValueError(f"expected one Wear {key}, found {count}")
    module.write_text(text, encoding="utf-8", newline="")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name")
    parser.add_argument("code")
    parser.add_argument("flavor", choices=("foss", "google"))
    parser.add_argument("channel", choices=("dev", "snapshot", "release"))
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent)
    args = parser.parse_args()
    stamp(args.root / "wear" / "module.yaml", args.name, args.code, args.flavor, args.channel)


if __name__ == "__main__":
    main()
