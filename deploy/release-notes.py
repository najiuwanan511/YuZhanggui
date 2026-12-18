"""Extract only this release's notes from CHANGELOG.md; fail closed if missing."""
import re
import sys
from pathlib import Path


def release_notes(changelog, tag):
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
        raise ValueError("invalid release tag")
    for section in re.split(r"(?m)^## +", changelog)[1:]:
        header, _, body = section.partition("\n")
        if re.fullmatch(re.escape(tag.upper()) + r"(?:（[^）]+）)?", header.strip()) and body.strip():
            return body.strip()
    raise ValueError("missing changelog entry for " + tag)


if __name__ == "__main__":
    root = Path(__file__).resolve().parents[1]
    print(release_notes((root / "CHANGELOG.md").read_text(encoding="utf-8"), sys.argv[1]))
