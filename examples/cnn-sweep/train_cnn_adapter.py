#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Adapter that makes an existing training function follow Purrsist's script contract.

Copy this file next to your assignment and replace the body of `train` with a call
to your real training code. Keep the rest: it handles arguments, seeding, the --out
file and the exit codes Purrsist understands.
"""
import argparse
import json
import math
import random
import sys


def train(lr: float, seed: int, epochs: int) -> dict:
    """Replace this body with your real training call, returning the final metrics.

    It must return a dict such as {"val_acc": 0.981, "val_loss": 0.07}.
    The stand-in below only produces numbers so the adapter can be tried as-is.
    """
    random.seed(seed)
    val_loss = abs(math.log10(lr) + 3) * 0.1 + random.random() * 0.01
    return {"val_acc": round(1 - val_loss, 4), "val_loss": round(val_loss, 4)}


def set_all_seeds(seed: int) -> None:
    random.seed(seed)
    try:
        import numpy as np
        np.random.seed(seed)
    except ImportError:
        pass
    try:
        import torch
        torch.manual_seed(seed)
    except ImportError:
        pass


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--lr", type=float, required=True)
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--epochs", type=int, default=5)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    set_all_seeds(args.seed)
    metrics = train(args.lr, args.seed, args.epochs)

    if any(isinstance(v, float) and math.isnan(v) for v in metrics.values()):
        print(f"metrics contain NaN: {metrics}", flush=True)
        return 2  # a failed run that retrying will not fix

    metrics["epochs"] = args.epochs
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(metrics, f)
    return 0


if __name__ == "__main__":
    sys.exit(main())
