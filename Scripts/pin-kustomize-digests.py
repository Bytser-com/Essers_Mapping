#!/usr/bin/env python3
"""Pin immutable sha256 image digests into a Kustomize overlay kustomization.yaml.

Usage:
    python3 Scripts/pin-kustomize-digests.py Kubernetes/overlays/production/kustomization.yaml \
        ghcr.io/bytser-com/essers_mapping/frontend=sha256:... \
        ghcr.io/bytser-com/essers_mapping/mapping-converter=sha256:...
"""

from __future__ import annotations

from pathlib import Path
import re
import sys

DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")


def parse_assignments(args: list[str]) -> dict[str, str]:
    """Parse image=sha256:... CLI arguments into a validated mapping."""
    mapping: dict[str, str] = {}
    for arg in args:
        if "=" not in arg:
            raise ValueError(f"Expected IMAGE=sha256:..., got: {arg!r}")
        image_name, digest = arg.split("=", 1)
        image_name = image_name.strip()
        digest = digest.strip()
        if not image_name:
            raise ValueError(f"Empty image name in assignment: {arg!r}")
        if not DIGEST_RE.match(digest):
            raise ValueError(f"Invalid digest for {image_name}: {digest!r}")
        mapping[image_name] = digest
    return mapping


def pin_digests_in_text(text: str, digests: dict[str, str]) -> str:
    """Replace newTag/digest lines for matching images while preserving comments and formatting."""
    lines = text.splitlines(keepends=True)
    out: list[str] = []
    seen: set[str] = set()
    i = 0

    while i < len(lines):
        line = lines[i]
        match = re.match(r"^(\s*-\s+name:\s+)(\S+)(\s*)$", line)
        if match and match.group(2) in digests:
            image_name = match.group(2)
            digest = digests[image_name]
            seen.add(image_name)
            out.append(line)
            i += 1
            # Determine indentation for child keys under `- name:`
            child_indent = " " * (len(line) - len(line.lstrip(" ")) + 2)
            # Consume existing newTag / digest lines for this image entry
            while i < len(lines) and re.match(r"^\s+(newTag|digest):\s+", lines[i]):
                child_indent = re.match(r"^(\s+)", lines[i]).group(1)
                i += 1
            out.append(f"{child_indent}digest: {digest}\n")
            continue
        out.append(line)
        i += 1

    missing = sorted(set(digests) - seen)
    if missing:
        raise ValueError(f"Images not found in kustomization.yaml: {', '.join(missing)}")

    return "".join(out)


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) < 2:
        print("Usage: pin-kustomize-digests.py <kustomization.yaml> <image=sha256:...> [...]", file=sys.stderr)
        return 2

    kustomization_path = Path(args[0])
    digests = parse_assignments(args[1:])
    original = kustomization_path.read_text(encoding="utf-8")
    updated = pin_digests_in_text(original, digests)
    kustomization_path.write_text(updated, encoding="utf-8")
    for image_name, digest in digests.items():
        print(f"Pinned {image_name} -> {digest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
