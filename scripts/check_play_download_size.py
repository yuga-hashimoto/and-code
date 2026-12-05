#!/usr/bin/env python3
"""Check byte-valued bundletool get-size reports against Play download limits."""
import argparse
import csv
from pathlib import Path
import re
import sys

# Policy limits use compressed download size; bytes here are decimal MB/GB.
BASE_LIMIT = 500_000_000
INITIAL_LIMIT = 4_000_000_000
MOBILE_NOTICE = 200_000_000


def maximum_download(path):
    with path.open(newline="") as report:
        reader = csv.DictReader(report)
        if not reader.fieldnames or not {"MIN", "MAX"}.issubset(reader.fieldnames):
            raise ValueError("bundletool report must include MIN and MAX in bytes")
        maximum = 0
        for row in reader:
            low, high = row["MIN"], row["MAX"]
            if None in row or any(not re.fullmatch(r"[0-9]+", value or "") for value in (low, high)):
                raise ValueError("bundletool result is malformed or not in bytes")
            if not 0 < int(low) <= int(high):
                raise ValueError("bundletool result has an invalid download range")
            maximum = max(maximum, int(high))
        if not maximum:
            raise ValueError("bundletool reported no compatible device downloads")
        return maximum


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, required=True)
    parser.add_argument("--initial", type=Path, required=True)
    args = parser.parse_args()
    try:
        base = maximum_download(args.base)
        initial = maximum_download(args.initial)
        if base > initial:
            raise ValueError("Base module maximum exceeds the initial download maximum")
        print(f"bundletool maximum compressed base download: {base:,} bytes")
        print(f"bundletool maximum compressed initial download: {initial:,} bytes")
        if base > BASE_LIMIT or initial > INITIAL_LIMIT:
            raise ValueError("Estimated download exceeds Google Play size limits")
        if initial > MOBILE_NOTICE:
            print("::warning::Estimated initial download exceeds 200 MB; Play can show a mobile data notice.")
    except (OSError, ValueError) as error:
        sys.exit(f"Play download size check failed: {error}")


if __name__ == "__main__":
    main()
