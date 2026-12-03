#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A fake training run that follows Purrsist's script contract.

Used for the demo (no GPU, no dataset needed) and for crash tests. It is
deterministic: the same --lr and --seed always give the same val_acc, so
reports from crashed and uncrashed runs can be compared byte for byte.

Contract (your real training script should do the same):
  * take each parameter as --name value, plus --out PATH
  * write a JSON object to PATH and exit 0
  * exit 2 when the run failed in a way retrying will not fix (e.g. NaN loss)
"""
import argparse
import json
import math
import os
import sys
import time


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--lr", type=float, required=True)
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    # The crash benchmark counts real executions through this file.
    counter = os.environ.get("PURRSIST_BENCH_EXEC_COUNTER")
    if counter:
        with open(counter, "a", encoding="utf-8") as f:
            f.write(json.dumps({"lr": args.lr, "seed": args.seed}) + "\n")
            f.flush()
            os.fsync(f.fileno())

    print(f"training lr={args.lr} seed={args.seed}", flush=True)
    time.sleep(float(os.environ.get("PURRSIST_TOY_SLEEP", "0.2")))

    if args.lr >= 0.5:
        print("loss became NaN at epoch 3", flush=True)
        return 2

    # A smooth made-up curve: best around lr = 0.003, small effect from the seed.
    val_acc = 0.95 - 0.04 * abs(math.log10(args.lr) + 2.5) - 0.002 * args.seed
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump({"val_acc": round(val_acc, 4), "epochs": 5}, f)
    return 0


if __name__ == "__main__":
    sys.exit(main())
