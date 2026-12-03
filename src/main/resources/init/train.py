#!/usr/bin/env python3
"""Your script, as Purrsist runs it. Made by `purrsist init`.

Purrsist calls:   python3 train.py --lr 0.01 --seed 1 --out <file>

The contract:
  * read each parameter from the job file as --name value, plus --out
  * write one JSON object to --out, for example {"score": 0.93}, and exit 0
  * exit 2 if the run failed in a way retrying will not fix (loss became NaN)
  * exit with any other code for failures worth retrying (out of memory)
  * use the seed for every random source, so a rerun gives the same answer

Replace the body of train() with your real work. Everything else can stay.
"""
import argparse
import json
import random
import sys


class Diverged(Exception):
    """Raise this when retrying cannot help."""


def train(lr: float, seed: int) -> dict:
    random.seed(seed)
    if lr > 1:
        raise Diverged(f"lr={lr} is too large: loss became NaN")
    # A stand-in for real training: the best score is near lr = 0.01.
    score = 0.9 - abs(lr - 0.01) * 2 + random.uniform(-0.01, 0.01)
    return {"score": round(score, 4)}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--lr", type=float, required=True)
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    try:
        result = train(args.lr, args.seed)
    except Diverged as e:
        print(e, flush=True)
        return 2
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(result, f)
    return 0


if __name__ == "__main__":
    sys.exit(main())
