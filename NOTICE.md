# Licensing and third-party notices

The project's own materials — Python and Java code, configuration, documentation,
and published benchmark results — are licensed under `LGPL-3.0-or-later` to the
extent of applicable rights. This does not relicense third-party components or the
Free Software Foundation's license texts; their terms and notices remain in effect.

The preparation step uses [1c-syntax/bsl-context v0.10.2](https://github.com/1c-syntax/bsl-context/tree/143c78492f380e69ec94b63935eeac08e8b9c8aa).
The upstream library and both patches to it, [`value.patch`](value.patch) and
[`v1b/common-model.patch`](v1b/common-model.patch), are under the GNU Lesser
General Public License, version 3 or later (`LGPL-3.0-or-later`). See the
unmodified license texts: [GNU LGPLv3](LICENSE) and [GNU GPLv3](COPYING),
which the LGPLv3 incorporates. Upstream copyright and license notices remain
in effect; upstream's unmodified `LICENSE.md` is retained in each local
preparation output.

## Modifications for this benchmark (2026-12-21)

- `value.patch` changes `PlatformContextType` from a record to a Lombok value
  class with fluent accessors; it keeps the constructor defaults and moves
  the builder to that constructor.
- `v1b/common-model.patch` splits parsing from binding in `PlatformContextGrabber`,
  adds benchmark instrumentation and adds nine package-private raw accessors.
- The local benchmark build also uses `v1b/Transform.java` to mark the fixed
  26 model classes `Serializable` with UID 1; the harness under `v1b/` drives
  the paired runs and checks.

## Extended flat stage (2026-12-22)

- The extended stage adds a third strategy for the unmodified pinned 0.10.2
  model with the original `PlatformContextType` record. `model_flat.py`
  compiles that unmodified source set, and the lab-only harness under `flat/`
  implements a flat binary snapshot codec using private reflection and Spring
  Objenesis on JDK 25.0.2. `check_flat.py`, `bench3.py` and `summarize3.py`
  drive its integrity audit, paired measurements and numeric validation. The
  `linked` and `prelink` strategies continue to use the patched V1b model from
  `value.patch` and `v1b/common-model.patch`.
- The flat codec, its audit and its measurements are laboratory instruments
  for trusted local runs, not production serialization or a format for
  untrusted input.

## Separate API benchmark for issue #12

- [`pr12/`](pr12/README.md) contains the local harness sources and the three
  reviewed numeric CSVs from the original run for
  [`bsl-context` issue #12](https://github.com/1c-syntax/bsl-context/issues/12).
  Its lock pins a `bsl-context` commit and tree, separate from the v0.10.2
  experiments above; the lock is not a source distribution or an upstream release.
- The harness uses separately supplied platform HBK and Maven JARs. Neither
  these inputs nor the generated snapshots and logs are distributed here.

The dates identify this benchmark's modification notices, not an upstream
release or change date. The upstream project is not represented as a sponsor
or endorser of this benchmark.

The repository does not ship an upstream source tree, built library, dependency
JARs, platform/HBK data or unpublished local benchmark output. The repository
does ship `results.csv`, `results3.csv`, and the three `pr12/results/*.csv`,
public numeric subsets of the
measured results; they differ from the unpublished local outputs (logs,
snapshots, process metadata and other raw run artifacts), which must not be
published as part of this repository. Any separate distribution of the modified library is
subject to its LGPL obligations, including the applicable license texts and
corresponding source. The unmodified Maven JARs fetched using `inputs.lock.json`
retain their respective licenses and embedded notices.
