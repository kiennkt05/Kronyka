"""Fixed Phase 6 paired grid for the isolated Kaggle benchmark package."""
import os
from pathlib import Path

import calibration as cal
import kaggle_v3 as k

# First tuple warms the stack. Repeat each acceptance and overload point.
GRID = {
    "read-heavy": ((50, 150), (250, 300, 350)),
    "write-heavy": ((15,), (30, 70, 90)),
    "mixed": ((50,), (100, 200, 250)),
    "authentication": ((5,), (15, 20, 40)),
}


def paired_stream(self, group, kind, rates):
    ramp, targets = GRID[group]
    assert rates == list(ramp + targets)
    for rate in ramp:
        if cal.severe(self.point(group, kind, rate, "ramp")):
            raise RuntimeError("Unsafe ramp")
    for n in range(1, 5):
        for rate in targets:
            if cal.severe(self.point(group, kind, rate, f"repeat{n}")):
                raise RuntimeError("Overload stop")
    if group == "mixed":
        folder = self.root / "business"
        for child in ("locks", "console"):
            (folder / child).mkdir(parents=True, exist_ok=True)
        env = dict(self.env, OUTPUT_DIR=str(folder))
        env.pop("CALIBRATION", None)
        for n in range(1, 5):
            for name, scenario, params in k.matrix("v3-final", True):
                if scenario in ("dutch-race", "vickrey-lifecycle"):
                    k.measure(folder, "v3-final", f"r{n}", (name, scenario, params), env)


if __name__ == "__main__":
    cal.Sweep.run_stream = paired_stream
    cal.main()
