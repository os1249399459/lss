# Stitch contract — the nine canonical keys

This file is the authoritative vocabulary for "what happened to this stitch".
Logcat and the dialog lookup emit these keys and nothing else. (`PairDiagnostic`, which
formatted them for logs, was dead code outside tests and was deleted in the v1.1.0
cleanup; the live log lines come from `EditorViewModel.recompute` via `StitchFlags.activeKeys()`.)
They are English, snake_case, and stable; user-visible copy lives in `strings.xml`
(en) and `values-zh-rCN/strings.xml` (zh).

| # | key | meaning | blocking | remedy the dialog implies |
|---|-----|---------|----------|---------------------------|
| 1 | `too_few_images` | fewer than `MIN_IMAGES` (2) selected | yes | pick at least 2 screens |
| 2 | `truncated` | more than `MAX_IMAGES` (5) offered | **no** | none needed; banner stays until re-selection |
| 3 | `match_2d` | pair aligned by the whole-frame MAE strategy | no | — |
| 4 | `fallback_1d` | pair aligned only after the row-variance fallback | no | — |
| 5 | `duplicate` | same screen twice, detected by near-zero displacement | yes | remove one screen by re-selecting |
| 6 | `no_overlap` | no shared content between the pair | yes | re-shoot with overlap between adjacent screens |
| 7 | `insufficient_overlap` | an alignment exists but leaves too little to crop | yes | re-shoot that screen with a smaller scroll |
| 8 | `unreliable` | a candidate WAS found, but neither strategy trusted it | yes | re-shoot the pair after the page fully loads |
| 9 | `low_texture` | frames carry too little structure to align | yes | re-capture; the screen was blank |

`no_overlap` / `insufficient_overlap` and `unreliable` are separated on purpose:
the first two mean content was skipped, the third means content was there but
ambiguous (still-loading page, moving GIF/video, visually repetitive region). The
user's next action differs, so collapsing them would discard the diagnostic.

## Alias table (internal → canonical)

The internal identifiers predate this contract and are used throughout the
stitcher and its tests. They are NOT renamed, because that would churn five files
for a cosmetic gain. `ContractMapping` in `core/.../ContractKeys.kt` was the single place the two
vocabularies met; it and `ContractKeysTest` were deleted in the v1.1.0 dead-code
cleanup (the remaining `ContractKeys` object still supplies `MIN_IMAGES` /
`MAX_IMAGES` and the key list).

| internal (`PairStatus`) | canonical key |
|---|---|
| `Ok` + `MatchStrategy.Primary2D` | `match_2d` |
| `Ok` + `MatchStrategy.Fallback1D` | `fallback_1d` |
| `DuplicateFrame` | `duplicate` |
| `SuspectedMissingScreen` | `no_overlap` |
| `Unreliable` | `unreliable` |
| `OverlapTooSmall` | `insufficient_overlap` |
| `LowTexture` | `low_texture` |
| `RangesLeaveNoOverlap` | `ranges_leave_no_overlap` (**internal only**) |

**Do not "fix" this mismatch by renaming.** The deviation is the contract; see
`ContractKeysTest` for the totality and no-leak assertions that enforced it
(removed with `ContractMapping`).

### Internal-only statuses and their reachability

| internal status | why it has no canonical key | when to re-promote |
|---|---|---|
| `RangesLeaveNoOverlap` | Only `TolerantStitcher` can produce it, and only when an explicit crop range removed the region the neighbouring screen needed. G-R removed `CropLineEditor`, and the shipping entry point (`PostSession.stitch`) composes via `LongComposer`, which never classifies pairs — so nothing on the release path can emit it. | Only if a manual crop surface returns by explicit ruling. Re-promote in the same change that re-adds the UI, not before. |

This is recorded because "unreachable" is a property that drifts with the code:
without a written reason, a future agent either deletes the status as dead code
(losing the internal invariant it guards) or silently re-exposes it as a tenth
canonical key. `FunctionalChecklistTest` still pins the nine-key count (`ContractKeys.ALL.size`
and `BLOCKING ⊆ ALL`); the unreachability assertions went with `ContractKeysTest`.

## Interaction surface

Exactly one blocking surface: a single `AlertDialog` that consumes the key and
looks up localized copy. The only non-dialog warning is the persistent truncation
banner, and only for `truncated`.
