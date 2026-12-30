"""Runs the rebuilt Flip Calls bench: python3 -I tools/bench/run.py <adb-serial> [scenario|row …] [--out DIR] [--car] [--list]

--car: also the car scenarios, with Android Auto's car emulator on this computer (car.py)."""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # python3 -I leaves the script's folder out
import bench
import scenarios  # noqa: F401  (registers the scenarios)
from phone import Phone


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__); return 2
    serial, rest = argv[0], argv[1:]
    out = os.path.expanduser(f"~/Library/Logs/flipcheck/{time.strftime('%Y%m%d-%H%M%S')}")
    if "--out" in rest:
        i = rest.index("--out"); out = rest[i + 1]; del rest[i:i + 2]
    car = "--car" in rest
    rest = [a for a in rest if a != "--car"]
    chosen = bench.choose(rest)
    if "--list" in rest or (serial == "--list"):
        for sid, _, meta in bench.SCENARIOS:
            print(f"{sid:40s} {' '.join(meta['rows'])}  {meta['doc'].splitlines()[0] if meta['doc'] else ''}")
        return 0
    print(f"{len(chosen)} scenarios, results in {out}")
    return bench.Run(Phone(serial), out, car=car).all(chosen)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
