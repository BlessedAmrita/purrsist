# Using Purrsist with your own training script

This turns an existing training script (for example a PyTorch CNN) into
a sweep that survives the laptop sleeping, Colab disconnecting or a crash.

## 1. Make the script follow the contract

Purrsist runs your script as:

```
python3 train_cnn.py --lr 0.001 --seed 1 --out /path/to/result.json.out
```

Your script must:

| Do this | Why |
|---|---|
| Accept each parameter as `--name value`, plus `--out PATH` | Purrsist only passes parameters declared in the job file |
| Write one JSON object to `--out`, e.g. `{"val_acc": 0.981, "epochs": 5}` | This is the result the agent ranks |
| Exit `0` on success | |
| Exit `2` if the run failed in a way retrying will not fix (NaN loss, diverged) | Shown as FAILED and never retried |
| Exit with any other code for crashes that might work next time (out of memory) | Retried up to `maxRetriesPerTool` |
| Include `"empty": true` if it ran fine but produced nothing useful | Shown as OK_EMPTY, kept apart from failures |
| Use the seed for every random source | Makes results repeatable |

`train_cnn_adapter.py` in this folder is a wrapper you can copy. It shows where your
existing training function plugs in.

## 2. Write the job file

`cnn-sweep.yaml` in this folder is a template. Change `command` to point at your script
and the grid to the values you want.

## 3. Run it

```
java -jar target/purrsist.jar run examples/cnn-sweep/cnn-sweep.yaml
java -jar target/purrsist.jar serve      # watch it from your phone (see README)
```

If anything stops it, run `java -jar target/purrsist.jar resume --all`. Finished training
runs are reused, not repeated.
