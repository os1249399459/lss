# stitchsim — validate the stitcher before touching SystemUI

Two scripts. Both run on plain Python + numpy + Pillow, no Android toolchain.

| file | purpose |
|---|---|
| `stitchcheck.py` | align two frames, report shift/confidence/MAE, exit 2 when rejected |
| `stitchall.py` | stitch a folder of frames into one tall PNG (the real pipeline) |

## Verified numbers (this machine, synthetic 1080×2400 frames, 180 px sticky header)

Selftest, `python3 stitchcheck.py --selftest` → **5/5 as expected**:

```
PASS overlap ~1220px  ok=True  shift= 1000 err=0 corr=1.0  mae=0.0
PASS overlap ~2070px  ok=True  shift=  150 err=0 corr=0.91 mae=0.0
PASS usable 400px     ok=True  shift= 2000 err=0 corr=1.0  mae=0.0
PASS usable 120px     ok=False shift= 1555 err=-  corr=0.683 mae=25.08 -> peak corr too low
PASS no overlap       ok=False shift= 1956 err=-  corr=0.864 mae=22.09 -> pixel MAE too high
```

End-to-end `stitchall.py` on 7 frames with irregular scroll steps (900…1500 px):
**1080×9600 output, mean abs error 0.0 against ground truth, 0/9600 rows off by >10.**

Runtime: whole 7-frame stitch takes ~1.6 s at 1080 px wide on a desktop CPU;
the correlator alone is 65–105 ms per pair at this width — ARM will be slower,
hence `DOWNSCALE = 4` in both this script and `FrameStitcher.java`.

## Why two thresholds, not one

Correlation alone is not enough. With no real overlap the correlator still found a
peak of **0.864** — above the 0.85 gate — because row-gradient profiles of
different parts of the page look alike. The second gate is a pixel-level mean
absolute error inside the claimed overlap after applying the shift:

| case | peak corr | MAE |
|---|---|---|
| good overlap | 1.000 | 0.00 |
| small but real overlap (150 px) | 0.910 | 3.41 |
| no overlap (false peak) | 0.864 | **22.09** |
| too little overlap (120 px usable) | 0.683 | 25.08 |

So: `corr >= 0.85 AND mae <= 6.0 AND overlap >= 200 px`. Any two of those alone
produce wrong stitches.

## Usage

```bash
# check one pair
./stitchcheck.py a.png b.png --sticky 180

# stitch a folder (sorted by filename)
./stitchall.py shots/ -o long.png --sticky 180 --blend 48
```

`--sticky` must be set to the real fixed-header height in px, otherwise the
header is counted as content and the first seam lands wrong. Measure it from a
screenshot; 56 dp at 3× density ≈ 168 px.

## Coordinate convention (the part that is easy to get wrong)

- Rows `[0, sticky)` of every frame are a frozen header: excluded from matching
  **and** from compositing. Only the first frame's header is kept.
- Frame *i* source row `r` maps to output row `anchor[i] + r`, where
  `anchor[i] = anchor[i-1] + shift`.
- The redundant band is rows `[anchor[i] + sticky, anchor[i] + sticky + shift)`.
  Only the final `blend` rows of it are cross-faded; the rest is dropped.

An earlier draft anchored at `anchor + shift` without the `sticky` offset and
produced a 1180-row band of duplicated content. The ground-truth diff caught it
(mean abs error 4.4 instead of 0.0) — that check is now part of the workflow.
