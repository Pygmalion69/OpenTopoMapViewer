# Managed local XYZ packages — #104, Steps 2–3

Step 2 baseline: feature/local-layer at 5cdeb6a. The Step 2 validation record below is historical; Step 3 adds the display controls described here.
Settings → Local maps opens the installed catalog and its Import local map action.
The old Import offline tiles action still writes to the background cache.
Importing a managed package does not attach it to the map.

## Storage, identity and backup

Production storage is Context.noBackupFilesDir/local-xyz/:

- packages/<UUID>/tiles.zip: retained, indexed ZIP; no tile-tree extraction.
- packages/<UUID>/metadata.properties: version, ID, display name, actual zoom
  levels, count, longitude/latitude envelope and optional attribution.
- staging/<UUID>/: copy and validation in progress, on the same filesystem.
- staging/removed-<UUID>/: retired package awaiting deletion.
- store.lock: cross-process file lock.

Each import generates a new UUID, even for identical input. Names, roots and
coordinates never determine identity. LocalPackageRepository exposes import,
list, lookup, open and remove by ID; open returns a LocalXyzArchive whose sourceId
is that ID. Android document access lives in LocalMapsViewModel, storage and
validation in the repository, and indexed rendering reads in LocalXyzArchive.
All package operations run on Dispatchers.IO. The UI never resolves a URI path.

The ZIP is copied and synced, validated, and metadata written and synced before
a single directory rename publishes both files. Catalog enumeration only reads
packages/, never staging/. A process-wide mutex and store.lock serialize imports,
recovery, reader acquisition and removal. Recovery deletes staging only with both
locks held; a live import cannot be swept. A crash before publication leaves
recoverable staging; a crash after publication leaves the complete package.
Cancellation is checked while copying, between entries, and before publication.
Publication is the commit point: cancelling afterward retains the installed package.

Removal closes registered readers (synchronized against active reads), renames
only that UUID out of packages/, then deletes it. Closed readers return no tiles.
Reader references are weak; the catalog does not keep unused tile indexes alive.
The original document and other IDs are untouched.

noBackupFilesDir excludes these large, reimportable ZIPs AND their catalog metadata
from Android cloud backup and device-transfer backup. Reimport after reinstall or
moving to another device. Normal map-cache clearing does not reference this store.
The debug proof remains at files/local-layers/caperrino-proof/ and is never scanned
as a production package. No historical background-cache tiles are migrated.

## Input contract and limits

Web Mercator XYZ: z/x/y.png, optionally under exactly one common directory
(e.g. OpenTopoMap/15/17846/12351.png). Y starts at the NORTH and increases SOUTH.
TMS has the opposite Y axis; coordinate ranges cannot detect it. The importer
does not guess, convert or flip TMS data. The user must supply XYZ.

Tiles must be readable 256 × 256 PNGs, zoom 0–29, with x and y in [0, 2^z).
Zoom levels are persisted as the actual sorted set, including holes. Bounds use
the outer edges of all tiles, in geographic degrees. They are an envelope;
neither missing zooms nor sparse holes imply coverage. Antimeridian packages
may have a wide envelope.

Optional attribution is supplied explicitly as UTF-8 text in a ZIP-root file
named attribution.txt (outside any common tile root). It is preserved and shown
verbatim; folder names never supply attribution. Display name comes from the
document provider, capped at 200 characters; a localized fallback is used if absent.

Limits are independent of osmdroid cache preferences:

| Resource | Limit |
| --- | --- |
| Copied ZIP bytes | 4 GiB (4,294,967,296 bytes) |
| All ZIP entries, including directories and metadata | 250,000 |
| Central directory | 32 MiB |
| Inflated bytes per PNG tile | 2 MiB |
| Inflated bytes per non-tile entry / attribution | 64 KiB |
| Total inflated entry bytes | 8 GiB (8,589,934,592 bytes) |
| Entry path length | 1,024 characters |

A preflight checks ordinary/ZIP64 end records and the central-directory entry count
before ZipFile allocates its index, both at import and runtime reopening. Ordinary
ZIP and single-disk ZIP64 (including count-only and forced ZIP64) are supported.
Ordinary ZIPs with exactly 65,535 entries and no ZIP64 locator are accepted only
when their complete directory count and extent agree. ZIP64 size/offset fields
use checked, bounded 64-bit arithmetic. Split/encrypted archives and compression
methods other than stored/deflate remain unsupported.

Local-header, compressed-payload and required data-descriptor ranges must not
overlap, regardless of central-directory order. Two primitive range arrays use
16 bytes per entry (about 3.8 MiB at 250,000 entries); cancellable in-place sorting
adds no per-entry objects. When general-purpose bit 3 is set, a matching descriptor
is required immediately after the payload. Ordinary and ZIP64 descriptors, with
or without their optional signature, are supported. Descriptor CRC/size consistency
supplements the independent payload CRC check. The 32 MiB central-directory cap
is independent of the entry cap: unusually long names/extras can reach it first.

Import checks provider-reported OpenableColumns.SIZE before opening the document
stream. Known oversized documents are rejected without copying. For a known size,
the staging volume must have that many available bytes plus a 16 MiB reserve.
This is advisory: providers may omit or misreport size, free space may change,
and filesystem/write/sync errors still abort and clean staging. Unknown or
understated sizes cannot bypass the streaming archive limit. There is one staged
archive, retained after same-filesystem directory rename; publication does not
make a second archive copy. The original source and existing installed packages
remain additional disk consumers. Inflated tiles are never extracted to disk.

Import scans retain coordinate/name sets only while checking paths, duplicates
and bounds. Runtime directly builds sorted primitive coordinate keys aligned with
exact original ZIP names; binary search and ZipFile.getEntry provide random access.
No intermediate coordinate map or retained ZipEntry array is built. Capacity is
bounded by the validated entry count; sorting is in place and cancellable, with
adjacent-key duplicate detection. The immutable lazy coordinate view allocates
coordinates only when iterated. Closing the reader clears its arrays and drops
the index; an already-held view becomes empty. Remaining coordinate hash sets
use a mixed hash preserving data-class equality. Path safety scans avoid split
lists; the existing tile-path grammar remains unchanged.
Payload validation retains a small summary rather than a second complete index
or tile-name set.
Zooms and geographic bounds are accumulated without tile-sized intermediate lists.
A per-import PNG workspace reuses a 600,000-byte scanline buffer, inflater and
compressed-data buffer; Android bitmaps are decoded and recycled one at a time.
Copy and inflated budgets use Long counters, narrowing only individual bounded
buffer lengths. Copy progress reports actual bytes even if a provider size is
inaccurate; phase changes and final counts are always emitted, with intermediate
updates throttled to at most five per second.

Declared sizes and actual reads are bounded. Every entry's size and CRC are
checked. Empty ordinary directory entries are allowed. Harmless non-tile files
are ignored after bounded validation, except attribution.txt. PNG-looking paths
and numeric malformed tile paths are rejected rather than silently discarded.
Ancillary image thumbnails and numeric metadata directory names are unsupported.

Cancellation is checked during copy chunks, envelope walking/sorting, index
construction, payload reads, PNG chunks/inflation/scanlines and before/after
platform decoding. Platform ZipFile construction, provider reads, fsync and
BitmapFactory decoding remain blocking calls; their internal execution cannot
be interrupted cooperatively. Each is bounded by the validated resource limits.
No validation is sampled or skipped and there is no extra archive decompression pass.

Reject absolute paths, backslashes, drive/URI colons, control characters, empty,
dot or parent components, duplicate names or XYZ coordinates (including alternate
numeric spellings), mixed roots, bad coordinates, and archives without tiles.
PNG validation checks signature, chunk CRCs, critical chunks, IHDR, complete
zlib data, expected scanline lengths/filters (including Adam7), then Android
BitmapFactory decoding. Decoded bitmaps are immediately recycled. ZIP and PNG
truncation/corruption fail the entire import. One entry/tile is held at a time;
no decoded tiles accumulate. Write/space failures clean staging without publication.

## Large-package measurements (2026-12-15)

Measured on a Pixel 7a running Android 17/API 37, with the FOSS debug APK and
instrumentation runner. The on-device fixture contains 250,000 actual 256 × 256
PNG tiles at distinct XYZ coordinates. Eight deterministic, nontrivial grayscale
block-pattern images are repeated; these are synthetic rasters, not a downloaded
catalogue package. ZIP entries use STORED compression. No empty ancillary entries
substitute for tiles. Generation took 13.411 seconds and is excluded from import.

| Measurement | Result |
| --- | --- |
| Archive bytes, measured | 2,719,654,878 (2.533 GiB) |
| Entry/tile count | 250,000 |
| PNG payload bytes, calculated from STORED ZIP structure | 2,693,875,000 |
| Full import, including copy, validation, sync and publication | 464.203 s |
| Runtime reopen, including envelope and index | 17.927 s |
| Random reads checked against generated PNG bytes | 1,000 passed |
| Copy cancellation to completion/cleanup | 1 ms |
| Payload-validation cancellation to completion/cleanup | 112 ms |
| Runtime-reopen cancellation to completion | 1 ms |
| Peak sampled import Java heap used | 252.4 MiB |
| Peak sampled import native heap allocated | 255.7 MiB |
| Peak sampled import process PSS | 741.9 MiB |
| Peak sampled reopen Java heap used | 220.3 MiB |
| Peak sampled reopen native heap allocated | 239.7 MiB |
| Peak sampled reopen process PSS | 565.9 MiB |

Memory is sampled every 250 ms with Runtime/Debug APIs in the process. It includes
the app, runner, transient allocations, uncollected garbage and other process
resources; it is not incremental retained-index memory. Samples can miss brief
peaks and the sampler adds overhead. Java/native/PSS peaks need not coincide and
must not be added together. These measurements do not establish a speedup over
Step 1 or a guarantee for other PNG corpora, Android runtimes or devices.

The 16-bytes-per-entry overlap-array figure (3.8 MiB at 250,000 entries) is a
calculated allocation bound, not a measured total memory figure. The 8 GiB
inflated budget and exact 4 GiB archive boundary are exercised with Long-accounting
tests and sparse files; this run validates about 2.5 GiB of PNG payloads. Runtime
index memory remains proportional to entry count and name/extra-field sizes.
The substantial measured process memory makes API 24 and smaller-memory devices
important remaining compatibility tests; they were not available for this run.

Both JVM flavor suites passed 90 tests each. The selected Android instrumentation
run reported eight tests with no failures; manual picker/sample-dependent cases
were skipped. It covered ZIP64 variants, independent package lifecycle, rapid
layer switching, the large import, random access, removal and preservation of the
installed package after cancellation. Exact resource boundaries, size prechecks,
unknown/inaccurate size claims, insufficient storage, write-failure cleanup and
copy/envelope/index/PNG cancellation are covered by automated regression tests.

Reproduce by building/installing the FOSS app and test APK without uninstalling
user data, then running the large test explicitly:

```sh
./gradlew testFossDebugUnitTest testPlayDebugUnitTest installFossDebug installFossDebugAndroidTest
adb shell am instrument -w -e largeXyz true \
  -e class org.nitri.opentopo.util.LargeLocalPackageDeviceTest \
  org.nitri.opentopo.test/androidx.test.runner.AndroidJUnitRunner
```

The large test requires space for its generated source, installed package and a
cancelled staging copy plus a margin, and removes only its private temporary
store. It emits JSON measurements through instrumentation status and logcat.
Raw results are retained in [local-map-package-performance.json](local-map-package-performance.json).

## Step 2 reopening and memory review (2026-12-15)

This follow-up changed instrumentation only; no production reader, validation,
controller, limits, cache importer or UI code was changed. Raw snapshots and
methodological caveats are in [local-map-package-profile.json](local-map-package-profile.json).
The historical Pixel 7a measurements above remain unchanged.

### Pixel 3a measurements

The available Pixel 3a (Android 12L/API 32) reports a 256 MiB application heap
limit and memory class (512 MiB large-memory class is not the active heap limit).
Only 1.23 GiB was free on /data. The original 2.533 GiB fixture was therefore
skipped by the test's storage guard. A lower-entropy corpus of 250,000 actual
256 × 256 PNG tiles, eight repeated deterministic block patterns, produced a
255,342,378-byte STORED ZIP. This preserves index scale, not original I/O or PNG
decoding workload. Generation took 6.723 s.

| Measurement | Result |
| --- | --- |
| Full import | 672.537 s |
| Actual repository reopen | 18.650 s |
| Existing reader: 1,000 verified random reads | 171 ms |
| Separate staged run: envelope | 2.108 s |
| Separate staged run: ZipFile construction | 0.165 s |
| Separate staged run: XYZ index | 10.868 s |
| Separate staged run: reader zooms/key-view initialization | 0.00031 s |
| Compact prototype conversion plus in-place sort | 0.515 s |
| Compact prototype: 1,000 verified random reads | 133 ms |
| Copy / payload / reopen cancellation | 14 / 63 / 2 ms |

The staged run follows the actual reopen, with forced GC between stages and
warmer filesystem caches. Its 13.141 s sum cannot be subtracted from the 18.650 s
actual run to attribute the difference to initialization; repository locks,
metadata and scheduling were not independently timed. Nor can these stages
retroactively split the Pixel 7a's 17.927 s. They establish that XYZ scanning is
the dominant measured phase here, with envelope validation second. ZipFile
construction itself is relatively small.

Before fixture generation the process used 2.53 MiB Java and 174.66 MiB PSS.
This includes the instrumentation/app baseline, not a fully rendered map.
Import sampled peaks without periodic PSS sampling were 113.72 MiB Java and
185.60 MiB native. Post-import forced-GC Java was 6.82 MiB and PSS 181.42 MiB.
About 3.52 GiB of cumulative Java allocations occurred during import; this is
allocation churn, not simultaneously retained memory. Actual reopening sampled
124.93 MiB Java peak; with the reader open the collected Java total was 74.26 MiB,
about 67.43 MiB above the post-import snapshot. Its process PSS was 376.60 MiB.
These observations do not establish the peak with an active map and tile cache.

Adjacent collected staged snapshots attribute approximately 17.55 MiB Java to
ZipFile construction and another 49.87 MiB to the application XYZ index.
Index construction allocated about 224.91 MiB cumulatively; envelope traversal
about 45.54 MiB. The envelope's two primitive range arrays alone are a calculated
3.81 MiB at this entry count, with a small fixed page cache; local-header byte
arrays and record parsing add churn. The index retains coordinates, HashMap
nodes, ZipEntry objects and exact names/extras. Temporary duplicate-name sets,
path splitting, regex groups and numeric substrings add allocations. Import's
summary scan also uses a coordinate set, followed by bounded payload buffers,
PNG chunk handling and platform bitmap decode/recycle operations.

These are GC-assisted estimates, not heap-dump dominator sizes. The staged
baseline remained about 52 MiB above post-import Java after the prior reader
was closed; exact remaining GC roots were not established. Closed readers keep
their index fields until the reader becomes unreachable; test/coroutine locals
can affect collection. Use adjacent stage deltas rather than treating absolute
staged PSS as one reader's footprint. Native allocation reporting became zero
after import, inconsistent with earlier nonzero readings, so those zero values
must not be interpreted as no native memory. PSS and native/Java peaks must not
be added together. The original Pixel 7a sampled peaks likewise cannot be called
retained package memory or compared without baseline/corpus/runtime corrections.

### Focused index proposals

XyzTile's generated data-class hash is effectively (31*z+x)*31+y. For the fixture
grid it produces just 16,329 distinct hash values for 250,000 coordinates.
A separate on-device control observed 247,768 HashMap tree nodes. Building that
coordinate map took 774.7 ms and about 21.26 MiB incremental collected Java.
An experimental mixed hash produced zero tree nodes, 349.9 ms insertion and
about 13.70 MiB, saving about 7.56 MiB. This isolates map behavior; it does not
promise a comparable percentage improvement in full validation. A well-mixed
hash preserving equality is a small potential first change for both runtime
maps and import coordinate sets, with collision/adversarial tests still needed.

A test-only compact prototype uses sorted primitive 64-bit coordinate keys and
an aligned array of exact original entry names. Keys pack z/x/y within their
validated ranges; random access performs binary search, then ZipFile.getEntry
and the existing bounded payload read. Keeping exact names preserves optional
roots, Unicode and padded numeric spellings. Reconstructing canonical names
would break supported archives. Four layout fixtures, including zoom 29 and
maximum coordinates, passed exact-name lookup and payload comparisons.

The collected incremental application index dropped from 49.87 MiB to 10.54 MiB,
saving 39.32 MiB (about 79% of that application index); ZipFile's own index remains.
Primitive keys plus reference slots cost approximately 3–4 MiB at 250,000 entries,
depending on reference width, before retained name strings/headers. Reads passed
and did not show a regression in this warm single run; 133 versus 171 ms is not a
statistically established speedup. The prototype first builds the old map, so it
does not demonstrate a lower construction peak. A production candidate should
build bounded primitive arrays directly, sort cooperatively, reject duplicate
coordinates and names, retain all existing path/format checks, and expose an
immutable lazy coordinate view for viewport consumers. Avoid boxed Long maps or
another permanent coordinate set. Keep ZipFile and all envelope/CRC/PNG checks.
Test reversed directory order, sparse/multiple zooms, alternate numeric spellings,
missing tiles and cancellation throughout direct construction before adoption.

Further small candidates are reducing path-parser temporary allocations and
avoiding overlap sorting only when an explicitly checked ordered/nonoverlapping
fast path succeeds. Never assume central-directory order. Envelope page reads
may fetch substantial surrounding payload around local headers (especially with
larger tiles); that is an I/O hypothesis, not a measured byte attribution here.
Profile before changing the bounded validator. No extra decompression pass or
persistent validation cache is proposed.

### Pause/resume ownership review

MapFragment.onPause calls LocalMapLayer.pause, which retires the overlay,
detaches the provider and closes the archive; onResume opens and validates again.
LocalMapLayer.destroy also pauses and cancels its scope. ArchiveModule.detach
currently closes its reader, so simply keeping a field would retain a closed
handle. The same-selection refresh fast path assumes its overlay's reader is
still live. There is no existing controller memory-pressure callback.

Retaining at most one already validated, still-open reader during a short pause
within the same live view/controller is practical. It can eliminate a repeated
full reopen without persisting trust across fresh file opens. Separate reader
ownership from provider detach, or explicitly preserve the provider while
quiescing requests and clearing bitmap caches. Do not retain all decoded tiles.
Pending opens must still cancel and generation guards must reject stale results.

Switching, hiding, package removal, view destruction and resource-release policy
must close the retained reader. Repository removal already closes registered
readers under its lock, synchronized against reads; resume must detect a closed
reader rather than use the same-selection fast path blindly. Do not retain a
reader through activity destruction or revive it after removal. Close/drop all
strong index/key-view references on release. Once released, reopening runs the
entire current validation again.

For pressure handling, use an explicit short retention policy, foreground/UI
visibility and destruction cleanup as well as appropriate trim notifications.
Do not rely only on legacy running-low/onLowMemory callbacks: modern Android
no longer delivers several of these. See the official
[ComponentCallbacks2 contract](https://developer.android.com/reference/android/content/ComponentCallbacks2).
A callback must not leak the activity/controller. Compact indexing should precede
longer retention on small heaps. Tests should cover rapid pause/resume, timeout,
background/trim, switching, removal during pause/read, destruction and cancelled
opens, and verify exactly-once close with no stale overlay adoption.

### Follow-up verification and limits

The reduced large import/reopen/random-access/removal/cancellation test passed
on Pixel 3a (745.949 s runner total), preserving the existing installed-package
checks. The isolated hash and four compact-layout controls passed (5.034 s).
FOSS test APK build/install and git diff --check passed. Installation used
install-in-place and direct am instrument; no uninstall or app-data clear.
No OOM or validation failure occurred in the reduced corpus run. No Pixel 7a was
available for a matching repeat; API 24 and a full-size corpus on the Pixel 3a
remain untested. JVM suites were not rerun for these instrumentation-only probes.

Reproduce the diagnostic profile with the existing large test and runner flags
largeXyz=true, profileXyz=true, profileSmallTiles=true. Omit profileSmallTiles for
the original multi-GiB corpus when sufficient test storage is available.
Run LocalIndexHashProbeTest separately for hash/layout controls. Forced-GC stage
probes perturb execution and are intentionally absent from production code.

## Step 2a — direct compact indexing (2026-12-15)

Runtime XyzZipIndex now builds a LongArray of packed z/x/y keys and an aligned
array of exact original ZIP names directly from the bounded entry traversal.
There is no intermediate HashMap<XyzTile, ZipEntry>. The validated entry count
bounds capacity (including unused ancillary-entry slots). In-place heap sorting
checks cancellation at every heap operation; an adjacent-key pass checks both
cancellation and duplicate coordinates. The key packs five zoom bits and 29 bits
per axis into 63 nonnegative bits, preserving the complete zoom 0–29 range.

LocalXyzArchive.read binary-searches the key then calls ZipFile.getEntry using
the exact name and the existing bounded payload reader. Missing or out-of-range
coordinates return no tile. No canonical name is reconstructed. The lazy
immutable coordinate set supports logarithmic membership and generates XyzTile
objects on iteration, without a second retained collection. Iteration therefore
allocates coordinates transiently, unlike the former retained-key set. Close
clears both arrays and nulls the reader's index; an external view/iterator does
not keep the backing arrays alive. Membership and iteration steps synchronize
against release. No pause/resume ownership change was made.

Remaining coordinate hash sets use mixed hashing with unchanged equality. The
250,000-coordinate distribution regression checks distinct hashes and bucket
occupancy. Path safety now scans characters/component boundaries without a
split list; the tile-path regex and ancillary-path classification remain intact.
Duplicate entry names are still checked, independently of coordinate duplicates.
Envelope validation still precedes ZipFile on every import/open. No ZIP64,
CRC, PNG, byte/entry/directory/path limits, storage or publication checks changed.
No persistent index, cache importer or UI changes were made.

CompactXyzIndexTest and its Android counterpart cover exact padded/Unicode/root
names, sparse multiple zooms, zoom-29 maxima, ordinary/count-only/forced ZIP64,
reversed directories, duplicate numeric spellings, missing/out-of-range tiles,
path safety, immutable/released views, coordinate hashing, and cancellation in
scan, heap construction/extraction and duplicate traversal. Existing envelope
and repository suites continue to cover malformed ZIP structures, duplicate
names, resource limits, payload validation and atomic failure cleanup.

Both JVM flavors passed 97 tests each, zero failures/errors/skips. FOSS and Play
debug builds and the FOSS instrumentation APK build passed. Direct Android
instrumentation on Pixel 3a reported 14 tests with no failures in 19.688 seconds
(compact regressions, ZIP64, package lifecycle and layer switching/removal).
Two optional supplied-package tests were skipped by assumptions; runner totals
include these. Installation was in place, without uninstall or clearing app data.
Only the Pixel 3a was connected; the Pixel 7a was unavailable.

The matching Pixel 3a corpus (250,000 actual PNG tiles, 255,342,378-byte STORED ZIP,
block64/levels2/eight deterministic seeds) completed successfully. Payload generation
is unchanged; ZIP timestamps need not be byte-identical. Full import, reopening,
random reads, rendering, cancellation cleanup, preservation checks and removal passed.
Raw data is in [local-map-package-compact-performance.json](local-map-package-compact-performance.json).

| Pixel 3a measurement | Before | Direct compact index |
| --- | --- | --- |
| Full import | 672.537 s | 661.473 s |
| Actual repository reopen | 18.650 s | 15.196 s |
| Staged XYZ construction, including sort/duplicate checks | 10.868 s | 7.099 s |
| Collected incremental application index Java | 49.87 MiB | 10.54 MiB |
| Cumulative Java allocation during staged index construction | 224.91 MiB | 139.50 MiB |
| Sampled reopening Java peak | 124.93 MiB | 81.42 MiB |
| Sampled import Java peak | 113.72 MiB | 95.54 MiB |
| Verified 1,000 random reads through production reader | 171.2 ms | 75.5 ms |
| Copy / payload / reopening cancellation | 14 / 63 / 2 ms | 3 / 59 / 1 ms |

The collected application-index reduction is about 39.33 MiB (79%); the staged
construction time was about 35% lower in these runs. This demonstrates direct
construction rather than conversion from the old map. The staged direct-index
sampled total Java peak was 90.99 MiB; no identically sampled phase-only baseline
exists. After closing the actual reader, collected process Java returned to
6.87 MiB, close to the 6.86 MiB post-import snapshot, despite retained test locals.
This supports the explicit array-release behavior without claiming a heap-dump
root analysis or proving the cause of the historical post-close retention.

New staged envelope time was 2.121 s, ZipFile construction 0.168 s and remaining
reader initialization 0.00020 s. Staging uses GC between phases and a later warm
run, so its sum does not explain the complete 15.196-second actual open. No
persistent validation shortcut was introduced. The ZipFile platform index still
costs about 17.55 MiB incremental collected Java in this run.

An additional real LocalMapLayer/provider/MapView was created with isolated
preferences and the same test repository, network access disabled, and a
1000 × 1000 offscreen bitmap. It waited for a known fixture tile from the local
provider and drew the map. Opening plus first tile/draw took 18.278 s; collected
process Java was 33.14 MiB and PSS 266.01 MiB while the view/provider were live.
This is offscreen rendering, not a fully displayed activity or long-running
panning benchmark, and there is no equivalent before measurement. Destruction
closed the reader and detached the view without changing the existing lifecycle.

Measurements are individual observations, not statistical guarantees; cache state,
GC and thermal scheduling were not controlled. Sampling can miss peaks. Java
deltas are GC-assisted estimates, not retained heap-dump sizes, and the historical
stage baseline contained extra objects, so comparison uses adjacent deltas.
Native reporting again became zero after import and is unreliable; no native
memory reduction is claimed. PSS varies independently and is not additive with
Java/native counters. Timed cancellation covers whole import/reopen phases;
deterministic JVM/Android regressions separately exercise scan, heap construction,
extraction and duplicate-walk cancellation checkpoints.

Pixel 3a's active Java heap limit remains 256 MiB. No OOM occurred. Only the
reduced matching corpus fits the available device storage; the original 2.533 GiB
Pixel 7a corpus was not repeated here. Pixel 7a and API 24 were unavailable.
The sorted arrays remain bounded by all-entry count, so ancillary-heavy archives
can leave unused slots (at most about 3–4 MiB of arrays at 250,000 entries).
Lazy viewport iteration creates transient coordinate objects; ZipFile metadata
and PNG decode/native allocations remain. These are remaining costs, not reasons
to weaken validation. All changes remain uncommitted.

## Step 2b — bounded pause/resume retention (2026-12-15)

LocalMapLayer owns the reader separately from provider attachment. ArchiveModule
detach now disables new reads and waits for its bounded in-flight tile read/decode
before shutting down its queue; it never closes the reader. Pause removes the
overlay/attribution, clears callbacks and provider bitmap caches, drops the
provider, cancels asynchronous opens, and retains only one matching live archive
and small metadata. An already-finishing module callback can temporarily retain
its retired provider until completion; it cannot start another archive read.

MapFragment.onResume calls LocalMapLayer.resume. A retained reader is reused
only for the current visible UUID, while open, within the same controller/view
and within the 30-second elapsed-time deadline. No repository lookup/index cache
or persistent validation result is introduced. Every fresh open still executes
the complete existing envelope/ZipFile/XYZ validation. View destruction always
closes; rotation that destroys the view therefore still requires a fresh open.

The coroutine timeout checks paused state, lifecycle generation and reader
identity. Resume cancels it, and also checks the monotonic deadline itself so a
delayed Main callback cannot extend retention. Repeated pause does not reset
the deadline. Selection/visibility listeners release switched/hidden readers
even while paused; they are unregistered at destroy. Repository removal already
closes registered readers synchronously against reads; LocalXyzArchive exposes
its volatile closed state so resume cannot adopt a removed reader. Closed
readers release compact index arrays as before.

Application ComponentCallbacks2 notifications for running moderate/low/critical,
background pressure or onLowMemory release readers and cancel pending opens.
UI_HIDDEN alone represents visibility rather than pressure and keeps only the
short bounded lease. Callback registration uses application context and is
removed at destruction; queued callbacks are ignored after destruction. Modern
Android does not deliver all legacy pressure callbacks, so the timeout,
deadline check and destruction cleanup remain necessary. An active pressure
release does not immediately reopen the reader; a subsequent refresh/resume
performs the normal open.

Main-thread generation/cancellation guards remain in place. Small injected
open/close functions and a retention duration capped at 30 seconds allow
deterministic device regressions without altering production validation.
Controller release skips readers already closed by the repository. Archive
close remains idempotent and synchronized; provider detach is not an owner.

Both JVM flavors passed 97 tests each; FOSS/Play debug and instrumentation builds
passed. The first selected Android run reported 21 tests with zero failures
(22.416 s), including seven new retention cases and the existing package,
ZIP64, compact-index and layer cases; two optional supplied-package cases were
skipped. A subsequent run passed all eight final retention cases (3.184 s).
These cover rapid/repeated pause-resume, no duplicate opens, timeout and delayed
Main callbacks, expired fresh opens, hidden/switched paused selections, removal
while paused, legacy pressure callbacks, destruction/unregistration, pending
non-cooperative opens after pause/destruction/switching, stale adoption rejection
and exactly-once controller close. Tests use isolated stores/preferences and
install-in-place; no uninstall or app-data clearing was used.

### Pixel 3a retention measurements

The matching Step 2a reduced corpus was regenerated and fully imported: 250,000
actual PNG tiles, 255,342,378-byte STORED ZIP, eight block64/levels2 patterns.
Full import took 658.972 s; generation took 6.201 s. The complete large test passed
in 800.662 s, including random reads, lifecycle rendering, cancellation cleanup,
preservation of the installed package and removal. Raw results are in
[local-map-package-retention-performance.json](local-map-package-retention-performance.json).

| Same live controller | Measured result |
| --- | --- |
| Initial open and first rendered tile | 18.533 s |
| Within-period resume, provider attachment | 3.98 ms |
| Within-period resume, first rendered tile | 301.8 ms |
| Ten further pause/resume cycles, first rendered tile | 209.6–308.4 ms |
| Opens before expiry, including all cycles | 1 |
| Resume after actual 30-second retention expiry | 18.048 s |
| Total opens after expired resume | 2 |
| Closed readers after expiry and pressure release | 2, each exactly once |

The expiry wait was 30.250 seconds, using the production 30-second duration.
Every warm cycle retained the same open reader; after expiry the reader was closed
and a distinct reader was fully validated. The normal provider was detached and
its cache cleared on every pause, so first-tile rendering still includes provider
startup, asynchronous tile reads/decoding and a fresh draw rather than only
reattachment. All cycles verified no extra reader was opened.

| Collected process memory | Java used | PSS |
| --- | --- | --- |
| Initial rendered map | 33.146 MiB | 269.10 MiB |
| Paused, reader retained | 33.134 MiB | 269.11 MiB |
| Resumed | 33.149 MiB | 268.98 MiB |
| Expired, reader released | 5.075 MiB | 216.08 MiB |
| Rendered after expired resume | 33.179 MiB | 374.95 MiB |
| Paused and explicitly pressure-released | 5.079 MiB | 346.75 MiB |

Reader release removes roughly 28 MiB of live Java in this process. Pausing alone
keeps the compact and ZipFile indexes, so it does not materially reduce Java heap.
Clearing provider caches drops their ownership; bitmap-pool/native allocator
retention is outside that cache and these samples do not prove all bitmap memory
was returned to the OS. PSS is noisy: the pre-view snapshot was 354.88 MiB despite
only 6.61 MiB Java, and it fell during later phases. Do not equate PSS movement with
reader retained size or add PSS/Java/native counters. Native reporting again became
zero after import and is unreliable.

Across cycles 1–10, collected resumed Java ranged from 33.151 to 33.174 MiB,
an increase of approximately 23 KiB. The probe intentionally retains each cycle's
JSON timing/runtime/memory snapshots; this small increase is consistent with that
diagnostic accumulation. Reader count stayed one throughout, with no accumulated
archive indexes. This is a ten-cycle bounded regression, not a long-running heap
leak proof. Paused Java ranged from 33.136 to 33.160 MiB.

The MapView used real local tile requests and 1000 × 1000 offscreen bitmap draws,
network disabled, with isolated store/preferences. It was not a displayed Activity
or a manual Home/Settings flow, and configuration recreation intentionally closes
the reader. Collected samples force GC and perturb execution; these are process
snapshots, not heap-dump dominators or measured peak memory. No real system memory
pressure was induced; callback paths were exercised by regression calls and the
large test explicitly invoked the same release path. Pixel 3a's application heap
limit was 256 MiB and no OOM occurred.

Callback delivery can be delayed when Main or the process is suspended; the
elapsed-time resume check prevents expired reuse. Legacy memory callbacks are not
universally delivered on newer Android, so timeout/deadline/destruction cleanup
do not depend on them. Pixel 7a and API 24 were unavailable. The original multi-GiB
corpus did not fit the Pixel 3a's test storage, so this run uses the matching
250,000-entry reduced corpus. No cache importer, UI, resource limit, persistent
index or validation-cache changes were made. Step 2b remains uncommitted.

## Step 3 — import guidance and typed failures (2026-12-15)

Local import uses LocalImportFailure/LocalRejection at resource and unsupported
feature/layout checks. LocalImportMessages maps these types, InvalidLocalPackage,
DocumentUnavailable, LocalStorageFull and filesystem errno causes to resources.
No exception message is parsed. Limit messages receive the actual Long limit
from the failing check, including injected limits; byte units are explicit.
ZIP/PNG corruption is separate from document access and storage failures.
ENOSPC has a specific free-space message; other filesystem failures retain the
storage message. Cancellation continues to propagate, with staging cleanup and
atomic publication unchanged. All structural ZIP checks remain in place; only
their rejection reporting changes.

Archive/entry/directory/inflated limits and unsupported layouts/features append
conditional guidance using the localized Settings → Import offline tiles labels.
They do not identify a package as a cache package. Rootless z/x/y.png and
OpenTopoMap/z/x/y.png can satisfy both importers. Local XYZ also permits a single
arbitrary/Unicode root and padded numbers, with strict coordinate and PNG rules.
Cache path parsing keeps its existing case-insensitive OpenTopoMap prefix,
integer parsing and case-sensitive numeric .png suffix behavior; it does not
adopt local XYZ coordinate/PNG restrictions. Filename, root, size and zoom never
determine package identity. Catalogue instructions remain authoritative about
the intended workflow.

TileImporter preparation reuses cacheTileCoordinates, extracted from insertion.
It still counts all PNG-looking entries for existing progress/cache estimates,
but requires at least one path that insertion can parse before configuring cache
limits or saving tiles. It retains the existing preparation decompression pass
and insertion pass, cache lock/generation guards, writer verification, skipped
entries and partial counts. Header preflight distinguishes non-ZIP input from
a valid ZIP with no compatible paths. Document opening/reading failures remain
distinct from ZIP stream corruption and cache/storage errors.

All new resources and all tile_import_* resources are present in values, de, es,
fr, it and nl. The three workflow summaries distinguish OpenTopoMap cache tiles
from independent XYZ layers (historical maps, aerial imagery and QGIS exports).
Navigation guidance uses actual localized labels; the cache incompatibility
dialog formats Settings → Local maps → Import local map from resources.
The translation test now checks the expanded local/import key set and positional
placeholder types rather than a hard-coded historical key count.

Both JVM flavor suites passed 100 tests each (zero failures/skips), including
typed-message mapping, known/streamed limits, corruption versus unsupported
layouts, overlap and expanded localization checks. Existing suites retain
insufficient-storage, inaccurate sizes, cancellation, cleanup, CRC and publication
regressions. Both debug builds and the FOSS test APK build passed.
Pixel 3a/API 32 selected instrumentation reported 21 tests with no failures in
23.835 s (one optional supplied-package case skipped). The final cache-specific
run passed two tests in 0.780 s: incompatible/corrupt/missing documents leave
settings, limits and a sentinel row unchanged, and existing mixed/skipped and
rejected-write regressions preserve their counts. Tests use isolated cache files
and restore preferences/configuration; install was in place without uninstall.

Remaining limits: cache streaming validation retains its prior inability to
authenticate the entire central directory, and cache imports remain non-atomic
with partial counts on insertion failure. They do not gain local-package
resource/PNG restrictions. Some incompatible layouts are discovered only after
the selected document is staged for random access; known size is still checked
before copying. No attempt is made to identify an ambiguous package. Manual
picker/error-dialog checks across all locales and real ENOSPC were not performed.
No MBTiles support, package manifest requirement, limit increase, index
representation or reader lifecycle changes are included. Changes are uncommitted.

## UI and lifecycle

The ViewModel owns one import job across rotation; busy state prevents resubmission.
Copy progress reports KiB, validation reports entries. Cancel cleans staging before
re-enabling Import local map. Returning from the picker without a document is safe.
Document-open errors explain pending downloads/unavailable documents and offer retry
through the same action. Validation and storage errors are localized; exceptions
and stack traces stay in logs. The picker’s temporary read grant survives configuration changes; the importer
neither acquires nor releases persistent grants owned by other features. Leaving the management activity cancels its ViewModel job. Process
death interrupts rather than automatically retries an import; the next catalog
load recovers abandoned staging.

Packages list their name, full ID (to distinguish identical names), actual zooms,
tile count and supplied attribution. Removal confirms name and ID.
Step 3 adds visibility, selection, opacity and Show on map (see below).

All 16 new string keys are present in values plus values-de, -es, -fr, -it and -nl.
Cancel uses Android's localized system string. Existing translations are unchanged.

## Validation record

On 2026-11-17, final JVM/build validation passed:

```sh
LOCAL_XYZ_SAMPLE=/home/helfrich/Downloads/Caperrino_15_18.zip ./gradlew testFossDebugUnitTest assembleFossDebug testPlayDebugUnitTest assemblePlayDebug --console=plain --no-daemon
git diff --check
```

Final build: BUILD SUCCESSFUL in 26s. Both flavor suites passed. The optional sample
test actually ran with the environment variable above and verified 1,692 tiles,
actual zooms 15,16,17,18 and reopening via the local reader. No sample is tracked.

LocalPackageRepositoryTest covers two same-name/same-root overlapping packages
with different PNG contents, independent reads by ID, source deletion, a new
repository instance, metadata/attribution, live-reader removal, unsafe/mixed/bad
paths, duplicate coordinates, bad dimensions, bad/truncated PNGs, empty/invalid
ZIPs, archive/entry/tile/metadata/total-read limits, document-open failure,
cancellation in both phases, metadata-write failure, abandoned staging recovery,
and recovery waiting for a live import. LocalMapTranslationsTest checks all 16
keys and formatting arguments across every maintained strings.xml locale.
LocalXyzArchiveTest covers generic roots, exact reads, missing tiles and close/reopen.

Pixel 3a (016AY1RYD7), Android 12, FOSS debug observations:

- Installed over the existing APK with adb install -r; no initial uninstall.
- Opened Settings → Local maps → Import local map. Copied the workstation sample
  to the uniquely named device file Download/OpenTopo-Step2-Caperrino.zip,
  scanned it and selected it through DocumentsUI.
- Observed validating progress (1458 / 1747 entries), then a successful catalog
  row: 1692 tiles, zooms 15,16,17,18, ID
  d83f06cf-5cb6-441b-9a8a-38bfdbd13b53. Import did not add a map overlay.
- Rotated to landscape and observed the same one-row catalog. This establishes
  completed-catalog rotation, NOT a proven in-flight import rotation.
- Moved only the new device source to .zip.unavailable, force-stopped and
  relaunched the app. The targeted reader instrumentation below successfully
  listed/looked up that ID and decoded its managed tile at 15/17846/12351.
- Targeted LocalPackageDeviceTest ran two tests, zero failures/errors/skips.
  Its second test imported Android-generated red and blue PNG packages with
  identical name/root/coordinate, verified pixels through each ID, removed one
  with readers open, and verified the blue package remained readable.
- After reinstall (see incident below), manually selected the sample and tapped
  Cancel during import. Observed “Import cancelled” and “No local maps installed.”
- Original rotation settings were restored (accelerometer_rotation=1,
  user_rotation=0). The new device source was moved back to its original
  OpenTopo-Step2-Caperrino.zip test filename. Workstation sources were untouched.

Instrumentation command actually run:

```sh
./gradlew connectedFossDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.nitri.opentopo.util.LocalPackageDeviceTest -Pandroid.testInstrumentationRunnerArguments.localPackageId=d83f06cf-5cb6-441b-9a8a-38bfdbd13b53 --console=plain --no-daemon
```

**Device-test incident:** the Gradle connected-test cleanup uninstalled the app
after the two successful tests. This was an agent workflow mistake. Reinstalled
the FOSS APK; the managed sample ZIP was confirmed absent afterward. Prior private
data may also have been erased; recovery of it is not claimed. This uninstall is
not evidence about restart or cache clearing. Do not repeat connected-test cleanup
on a device containing user data. Install app/test APKs without uninstalling and
run am instrument directly, or use a disposable emulator.

The last tiny production change (reject an unexpectedly occupied UUID destination
instead of allowing rename replacement) passed the final JVM/build run after the
instrumentation run. Instrumentation was not rerun for that guard.

Remaining device checks: in-flight rotation, removal confirmation UI, pending
Downloads/open-error UI, actual process death during import, real ENOSPC,
Clear map cache with subsequent managed reader verification, and the legacy
background import smoke test. These are NOT claimed as device-tested. Cache
isolation is established by storage layout/code inspection and JVM store tests,
not by this Step 2 device run. UI state inspection intermittently failed inside
Android's uiautomator dumper; later the foreground app changed independently of
the test actions, so further device interaction stopped. No release builds,
full instrumentation suite, Step 3 rendering or map-control tests were run.

## Step 3 user flow and rendering

Settings → Local maps → Import local map installs a package without changing the
map. Each installed row includes **Show on map**. This selects its UUID, shows it,
returns directly to the map, and suspends follow using the same behavior as
explicit GPX navigation. The viewport fits the coverage at a zoom actually present
in the ZIP. If no tile at that zoom intersects the resulting viewport, it centers
a known tile. A hole at the center does not cause recentering when edge tiles are visible.

On the map, open the existing layers menu → **Local map**. Choose one package
(name and full UUID distinguish identical names), toggle **Visible**, or move the
**Opacity** slider from 0% to 100%. Initial opacity is 65%. Selection here keeps
the viewport in place, except when switching to a lower maximum requires a zoom
clamp. Hiding retains the UUID. Importing another package never selects it.

UUID, visibility and opacity persist in preferences across rotation and restart.
A missing/unopenable active package is detached and its selection cleared, with
localized feedback. Removing the selection never chooses a replacement. A
separately installed package remains selectable.

The controller opens through LocalPackageRepository.open on IO, with a generation
guard and cancellation cleanup before attachment. Each attached ZIP has one
local-only module and memory cache, no MapCache, downloader or base identity.
Changing opacity redraws that same provider without reopening. Switching, hiding
and destroying the view close the reader and release the provider. Pause cancels
pending opens, detaches the provider and clears bitmap caches, but retains at most
one validated open reader for 30 seconds in the same live controller. Resume
reuses it only for the same visible selection while it remains open and unexpired;
otherwise the normal fully validated open runs. Pending dialogs are cancelled
on pause. Removal closes registered readers, including paused readers. Memory
pressure releases the reader; UI_HIDDEN alone leaves the short timeout in place.

Raster order is base → local → hiking/cycling → GPX/routes/markers/location.
PNG alpha is multiplied by the slider value. Absent tiles, absent zoom levels and
outside coverage draw transparently. Base-source/provider resets and the normal
cache revision replace only their own providers; the local overlay remains attached.
The package attribution joins the existing map attribution while attached, including
at 0% opacity, and disappears on hide/removal.

The effective maximum is max(configured maximum, active package maximum), capped
at renderer zoom 29. Hide/removal/open failure restores and clamps to the configured
maximum. Pausing releases resources without clamping the viewport being saved for
rotation. No maximum preference is rewritten.

Clear map cache now explains that it removes background-cache tiles, including
legacy **Import offline tiles** data, and keeps managed local maps. To move an old
historical background import to the independent layer: import its original ZIP
as a local map, then clear the normal cache if desired. This also removes ordinary
cached background tiles. The legacy importer remains available and unchanged.

The hardcoded enabled-marker/debug staging activation is retired. The old
DebugLocalLayer.kt implementation file now contains LocalMapLayer with no debug
activation path. The historic proof instructions describe Step 1 only; production
display uses the managed catalog. Native WMS, GeoTIFF and multiple simultaneous
local rasters remain outside this change.

## Step 3 validation record

Initial run passed both flavor unit suites and debug builds:
`LOCAL_XYZ_SAMPLE=/home/helfrich/Downloads/Caperrino_15_18.zip ./gradlew testFossDebugUnitTest assembleFossDebug testPlayDebugUnitTest assemblePlayDebug --console=plain --no-daemon`
(47 seconds). This includes the optional supplied ZIP repository test, sparse
viewport regressions and all 21 local-map translation keys across values, de, es,
fr, it and nl. The changed cache-clear text is translated in all six locales.

LocalMapLayerDeviceTest adds isolated-store/prefs coverage for rapid overlapping
same-name selection, opacity without reopen, hide/zoom clamp, removal/unavailable
selection, attribution, route-overlay attachment, reader closure and teardown.
Final verification through Android Studio's Gradle tool passed:
`testFossDebugUnitTest assembleFossDebug testPlayDebugUnitTest assemblePlayDebug assembleFossDebugAndroidTest --console=plain`.
Both flavor suites reported **65 passed, 0 skipped, 0 failed**. The instrumentation
APK compiled. The IDE Gradle tool rejects --no-daemon, so that option was used
only in the initial wrapper run. `git diff --check` passed.

Device validation used a fresh disposable **OpenTopoStep3 API 34** AVD
(`emulator-5580`, stored under /tmp/opentopo-step3-avds), using the installed
system image without copying the existing AVD's user data. The connected Pixel
3a was not changed. Initial IDE terminal calls timed out at the tool transport
(300 seconds); explicit-directory/background retries eventually worked.

Manual UI observations:
- Settings → Local maps → Import local map imported Caperrino_15_18.zip via
  DocumentsUI: 1,692 tiles, zooms 15,16,17,18, UUID
  288f9079-3dab-4c14-b4ae-75ababe821bf.
- Show on map returned directly to Caperrino and displayed the historical raster
  at zoom 15, without debug staging.
- The map layer dialog showed that UUID selected, Visible checked and Opacity 65%.
- Imported crocetta_caperrino.gpx through the GPX picker. Its initial fit uses zoom
  14, where the raster correctly does not draw. GPX-above-historical compositing
  at a shared zoom was not established by that screenshot.
- Fresh preferences displayed maximum 15. Explicitly changed it to **17** for
  the requested 18-versus-17 maximum test; do not describe this as a default-17 run.

Installed app and test APKs with `adb -s emulator-5580 install -r`, then invoked:
`adb -s emulator-5580 shell am instrument -w -e class org.nitri.opentopo.overlay.LocalMapLayerDeviceTest -e localPackageId 288f9079-3dab-4c14-b4ae-75ababe821bf org.nitri.opentopo.test/androidx.test.runner.AndroidJUnitRunner`.
**Two tests passed** (6.198 seconds). This establishes rapid same-name switching,
reader cleanup on hide/switch/removal/teardown, no ZIP reopen for opacity changes,
provider/base-source reset retention, package attribution, maximum extension to
18 and restoration/clamping to 17, actual sample tile requests at 18, pixel
differences between 0/65/100%, and selection/visibility/opacity after activity
recreation. Recreation is not a physical rotation or a process-death test.

The optional sample test writes map bitmaps to the disposable app's external
files directory. The additional `clearMapCache=true` runner argument is explicitly
emulator-only: it smoke-tests the legacy importer with a generated tile and
confirms Settings → Clear map cache removes that tile before testing managed
rendering again. Offline run: Android reported airplane mode **enabled** and **Wifi is disabled**
after `cmd connectivity airplane-mode enable` and `svc wifi disable`, both
targeting emulator-5580. Reinstalled the final test APK, then ran the same
instrumentation command with `-e clearMapCache true`. **Two tests passed**
(9.062 seconds). The generated legacy tile was verified in the normal cache,
removed through the Settings confirmation, and verified absent afterward.
The managed package still contained 1,692 tiles and rendered at zoom 18; pixel
comparisons at 0/65/100% passed again. Pulled and visually inspected the three
map bitmaps in /tmp/opentopo-step3-pixels. At 0% only the empty background grid
shows; 65% and 100% show the historical raster at different opacity.

Still offline, force-stopped and relaunched the app: the managed raster rendered
again (zoom 17 after normal startup clamping). Forced landscape with
`wm user-rotation lock 1`: the raster remained visible. The layer dialog then
showed the same full UUID selected, Visible checked, and Opacity 100%, confirming
state after restart and landscape configuration change. Screenshots are under
/tmp/opentopo-step3-*.png, outside Git. The disposable emulator was stopped;
its AVD remains under /tmp for inspection. No user-device settings or data changed.

Remaining visual/manual checks: the supplied GPX above the historical raster at
a common zoom; panning across a coverage edge with cached modern background;
manual base plus both hiking/cycling switches; and the legacy document-picker UI.
Provider switching and legacy cache writes were instrumented as described above,
but those are distinct from these manual checks. No Play instrumentation or
release builds were run. No Step 1 or Step 2 device results above should be read
as Step 3 results.

Step 3 changes: LocalMapsActivity.kt, MapFragment.kt, overlay/DebugLocalLayer.kt
(now the managed controller), OverlayHelper.kt, LocalXyzArchive.kt,
util/LocalMapPreferences.kt, util/LocalMapViewport.kt, menu_tile_sources.xml,
all six strings.xml files, LocalMapTranslationsTest.kt, LocalMapViewportTest.kt,
androidTest/overlay/LocalMapLayerDeviceTest.kt and both local-map documents.
Pre-existing untracked artifacts remain untouched. No sample files were added,
and no changes were staged or committed.

## Pixel 3a follow-up acceptance

The subsequent physical-device run is recorded in
[Step 3 acceptance — Pixel 3a](local-layer-pixel-step3-acceptance.md).
All five acceptance groups passed using the FOSS debug app installed in place.
That run includes the normal import/Show on map/offline Settings cache-clear
flow, GPX over raster, opacity controls, coverage-edge transparency, base and
both route-overlay switches, rotation/restart, active-package removal, and the
legacy document picker. Direct instrumentation passed two tests on the Pixel;
fresh Play and FOSS debug builds and both 65-test unit suites also passed.
These physical-device results complete the manual checks left pending in the
historical emulator record above. No uninstall or all-app-data clear was used.

## Changed files (Step 2 historical inventory)

Modified:

- app/src/main/AndroidManifest.xml
- app/src/main/java/org/nitri/opentopo/SettingsActivity.kt
- app/src/main/java/org/nitri/opentopo/util/LocalXyzArchive.kt
- app/src/main/res/xml/preferences.xml
- app/src/main/res/values/strings.xml
- app/src/main/res/values-de/strings.xml
- app/src/main/res/values-es/strings.xml
- app/src/main/res/values-fr/strings.xml
- app/src/main/res/values-it/strings.xml
- app/src/main/res/values-nl/strings.xml
- app/src/test/java/org/nitri/opentopo/util/LocalXyzArchiveTest.kt
- docs/local-layer-rendering-proof.md

New (untracked until explicitly committed):

- app/src/main/java/org/nitri/opentopo/LocalMapsActivity.kt
- app/src/main/java/org/nitri/opentopo/util/LocalPackageRepository.kt
- app/src/main/java/org/nitri/opentopo/util/LocalPackageValidation.kt
- app/src/main/java/org/nitri/opentopo/util/XyzZipIndex.kt
- app/src/main/java/org/nitri/opentopo/util/ZipEnvelope.kt
- app/src/test/java/org/nitri/opentopo/util/LocalPackageRepositoryTest.kt
- app/src/test/java/org/nitri/opentopo/util/LocalMapTranslationsTest.kt
- app/src/androidTest/java/org/nitri/opentopo/util/LocalPackageDeviceTest.kt
- docs/local-map-packages.md

Pre-existing untracked files/directories were left untouched: .artifacts/, .kotlin/,
the Screenshot_*.png and device-* images/video, app/foss/, app/play/, app/release/,
app/src/play/google-services.json.b64, build_output.txt, cache_settings.png,
diff_nearby.txt, diff_nearby_complete.txt, docs/settings_activity_compose_migration_clean.md,
docs/startup-viewport-investigation.md, keystore, location_detail.png and
location_detail.xcf. Build/test outputs remain ignored. No files were staged or committed.
