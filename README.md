# Sawari: car rental, native Android + FastAPI

Browse cars in a city, pick a time slot, book, and see/cancel your bookings. A native Android app (Kotlin, Jetpack Compose) talking to a real FastAPI + PostgreSQL backend. Double-booking is prevented **inside the database**, not in app code.

| | |
|---|---|
| Live API docs | https://sawari-api-1krd.onrender.com/docs (Render free tier: the first request after idle can take ~30 s) |
| Debug APK | built by CI on every push, attached to the GitHub release on `v*` tags |
| Tests | 54 app JVM tests + 25 app emulator tests + 15 backend tests + image module: 24 C++ GoogleTest, 12 JVM, 16 emulator JNI tests (146) |

<p>
<img src="docs/screenshots/01_login.png" width="150"> <img src="docs/screenshots/03_car_list.png" width="150"> <img src="docs/screenshots/05_booking.png" width="150"> <img src="docs/screenshots/07_conflict.png" width="150"> <img src="docs/screenshots/06_my_bookings.png" width="150"> <img src="docs/screenshots/10_offline_cars.png" width="150">
</p>

_Left to right: sign in, car list, booking, double-book conflict, my bookings, offline with cached data. Taken from the Android emulator (API 34)._

## Architecture

```mermaid
flowchart LR
  subgraph UI["ui (Compose, single Activity)"]
    S[Screens] --> VM[ViewModels<br/>StateFlow state]
  end
  subgraph Domain["domain (pure Kotlin)"]
    UC[Use cases] --> RI[Repository interfaces]
    M[Models, AppResult / AppError]
  end
  subgraph Data["data"]
    RP[Repository impls]
    API[Retrofit + OkHttp<br/>auth + GET-only retry]
    DB[(Room<br/>single source of truth)]
  end
  VM --> UC
  RP -. implements .-> RI
  RP --> API
  RP --> DB
  DB -- Flow --> RP
  API --> BE[(FastAPI + PostgreSQL)]
  RP --> IMG
  subgraph IMG[":imgproc (Android library)"]
    BD[BlurDetector] --> NIO[NativeImageOps<br/>Kotlin API + checks]
    BD -. fallback .-> KIO[KotlinImageOps<br/>same formulas]
    NIO -- JNI --> JB[jni_bridge.cpp<br/>Bitmap lock / direct ByteBuffer]
    JB --> CORE[imgproc.cpp<br/>plain C++17, no OpenCV]
  end
```

- **Unidirectional data flow.** The UI observes `StateFlow<State>`; user actions call ViewModel functions (or, on the booking screen, send `Intent`s). Nothing in the UI mutates state directly.
- **Room is the single source of truth.** Screens never read the network: repositories expose `Flow`s from Room, and `refresh()` fetches and swaps the table in one transaction. Offline, the app opens with the last data and shows a banner ("You're offline. Showing saved cars."). A failed refresh never clears the cache (there is a test for exactly that).
- **Errors are values.** `AppResult<T>` / sealed `AppError` (`Network`, `Unauthorized`, `Conflict` (409), `Validation`, `NotFound`, `Server`). Every screen renders loading, empty, error and content (`UiState`).
- **Networking.** Retrofit + OkHttp + kotlinx.serialization. Timeouts 10s connect / 20s read. An interceptor retries **only GETs** (IO errors, 502/503/504, exponential backoff, max 2). POSTs (login, book, cancel) are never retried. A 401 on an authenticated call clears the session and the UI returns to login.
- **Image processing in C++ (`:imgproc`).** Pickup photos are resized and checked for blur by a small C++17 library called through JNI, with a Kotlin implementation of the same kernels as fallback and as the benchmark baseline. See [Image processing module](#image-processing-module-c-ndk-jni).
- **DI:** Hilt. **Reactive:** Coroutines/Flow. **Images:** Coil with explicit size limits, bounded memory/disk caches, RGB_565 on low-RAM devices.

### Booking screen is MVI; the rest are MVVM
1. MVVM screens expose several observable values and many ViewModel methods; MVI collapses that into **one immutable `BookingState`**.
2. The UI never calls ViewModel methods for each action; it sends **`BookingIntent`s** (`PickDate`, `ChangeDuration`, `Submit`) into a single `onIntent` reducer.
3. State is only ever produced by that reducer, so every screen state is reproducible and unit-testable by replaying intents.
4. **One-shot `BookingEffect`s** (`Booked`, `ShowMessage`) go through a `Channel`, so a snackbar or navigation never replays on rotation or recomposition, which `StateFlow` state would do.
5. Cost: more ceremony (contract file, reducer) than a plain ViewModel, so it is only used where there are real races (a booking conflict) and one-shot outcomes.

## The double-booking guarantee
`bookings` has a PostgreSQL **exclusion constraint** (`btree_gist`):

```sql
EXCLUDE USING gist (car_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&) WHERE (status = 'confirmed')
```

The API just `INSERT`s and maps the constraint violation to HTTP 409. There is no check-then-insert window to race through. Back-to-back bookings (end == next start) are allowed; cancelling frees the slot. The test suite fires **20 concurrent requests for the same car and slot and asserts exactly one `201` and nineteen `409`s**.

## Run it
**Backend** (needs Docker for Postgres):
```bash
docker run -d --name sawari-pg -e POSTGRES_USER=sawari -e POSTGRES_PASSWORD=sawari -e POSTGRES_DB=sawari -p 25432:5432 postgres:16-alpine
cd backend && python -m venv .venv && .venv/Scripts/pip install -r requirements-dev.txt   # Linux/macOS: .venv/bin/pip
DATABASE_URL=postgresql+psycopg://sawari:sawari@localhost:25432/sawari .venv/Scripts/python -m uvicorn app.main:app --host 0.0.0.0 --port 8000
# interactive docs: http://localhost:8000/docs
```
Tests: `docker exec sawari-pg createdb -U sawari sawari_test` once, then `cd backend && pytest`. 24 cars across Bengaluru, Mumbai and Delhi are seeded on first start.

**Android** (JDK 17+, Android SDK 35):
```bash
./gradlew :app:assembleLiteDebug          # app/build/outputs/apk/lite/debug/app-lite-debug.apk
./gradlew :app:testLiteDebugUnitTest      # 54 unit tests (JVM + Robolectric)
./gradlew :app:connectedLiteDebugAndroidTest   # 25 emulator tests (Compose UI, accessibility, pickup photo)
./gradlew :app:lintLiteDebug
```
The app now includes native code, so the build also needs **NDK 27.2.12479018 and CMake 3.22.1** (`sdkmanager "ndk;27.2.12479018" "cmake;3.22.1"`). Commands for the image module are [below](#build-and-test-it).

### API base URL setting
The app reads `sawari.baseUrl` at build time (`BuildConfig.BASE_URL`), in this order: `-Psawari.baseUrl=...`, `local.properties`, then `gradle.properties` (default `http://10.0.2.2:8000/`, the emulator's alias for your machine). Release builds use `sawari.releaseBaseUrl` (falls back to `sawari.baseUrl`).
```bash
./gradlew :app:assembleLiteDebug -Psawari.baseUrl=https://YOUR-SERVICE.onrender.com/
```
Cleartext HTTP is allowed only for `10.0.2.2` and `localhost` (`network_security_config.xml`).

### Build flavours
- `lite`: no Firebase at all. What CI builds. Works with no extra files.
- `firebase`: Crashlytics + Analytics. Supply your own `app/google-services.json` (from your Firebase console; **never committed**, listed in `.gitignore`). Without the file the flavour still builds and runs; the analytics wrapper detects that Firebase did not initialise and logs to Logcat instead.

Events sent: `search`, `booking_created`, `booking_conflict`, `booking_cancelled`, `pickup_photo_uploaded` (with the sharpness score, the engine used and whether a blur warning was overridden). Debug builds add a menu on *My bookings* (⋮) with **Debug: record non-fatal** and **Debug: crash app** to prove reports arrive in the console.

## Tests (real counts)
| Suite | Count | Notes |
|---|---|---|
| Backend pytest | 10 | auth, filters, overlap rules, cancel/ownership, validation, **20-way concurrent booking** |
| ViewModel unit tests | 22 | Turbine + hand-written fake repositories; includes the MVI booking conflict path |
| Repository / network tests | 17 | real Retrofit against `MockWebServer`; real Room (Robolectric); retry rules, error mapping, 401 handling |
| Room DAO tests | 5 | filters, atomic `replaceAll`, ordering, embedded car |
| Compose UI tests | 21 | run on the emulator (`androidTest`): screens, automated accessibility checks, 200% font scale, reading order |
| Pickup photo (JVM) | 10 | 8 ViewModel (checking, blurry warning, upload anyway, discard, errors) + 2 repository (multipart body, 401/413/415) |
| Pickup photo (emulator) | 4 | real JPEG decode + native blur check, button visibility, blurry dialog actions with accessibility checks |
| Backend pickup photos | 4 | upload/list/download, owner-only, size/type/limit checks |
| Backend start-up | 1 | 4 workers bootstrap an empty database at the same moment: no errors, schema and constraint created once, 24 cars |
| `:imgproc` C++ (GoogleTest) | 24 | golden values for every kernel; also run under ASan + UBSan |
| `:imgproc` Kotlin (JVM) | 12 | the same golden values against the Kotlin implementation |
| `:imgproc` JNI (emulator) | 16 | native and Kotlin bit-exact; bad-input rejection; no native-heap growth |

(The original JVM rows add up to 44: 22 ViewModel + 17 network/repository + 5 DAO; with pickup photo, 54. Backend: 10 + 4 + 1 = 15. Emulator: 21 + 4 for the app, 16 for imgproc.)

### Mutation checks (done once each, both caught)
- **Overlap check:** removed the exclusion-constraint DDL: `test_overlap_rejected_but_adjacent_and_other_car_allowed` and `test_concurrent_double_booking_only_one_wins` failed (2 failed, 8 passed). Restored.
- **Cache fallback:** made `CarRepositoryImpl.refresh()` wipe the table before calling the network: `cache fallback - a failed refresh leaves the cached cars untouched` failed (1 failed of 44). Restored.

## Performance, measured
**Where:** Android Emulator AVD "sawari_lowend": Pixel 2 profile, Android 14 (API 34) x86_64 Google APIs, **1.5 GB RAM, 2 vCPUs, 720x1280 @ 240 dpi**, SwiftShader (software) GPU, running on a Windows 11 laptop with 15.7 GB RAM. I first tried 1 GB, but Android 14 itself thrashed (the low-memory killer killed system apps and the instrumentation process) and the run crashed, so 1.5 GB is the lowest that gave a valid run. Tools: Macrobenchmark (`:benchmark`) with a release-like build (R8 + resource shrinking), Perfetto trace sections, `MemoryUsageMetric`. Raw output: [`docs/bench/`](docs/bench).

**Naive vs optimised car list** (same data, same device; naive is a deliberately bad implementation kept in `NaiveCarList.kt`: non-lazy Column, no keys, unstable model rebuilt per composition, fresh lambdas and `ImageRequest`s, original-size software bitmaps; select it with `am start --ez naive_list true`):

| Metric (median) | Naive | Optimised | Change |
|---|---|---|---|
| Card bodies run during a 4-step city-filter toggle ("recompositions") | 48 | 7 | **-85%** |
| Time inside card composition for that scenario | 58.6 ms | 19.4 ms | -67% |
| App anonymous RSS after scrolling the list | 89.0 MB | 54.4 MB | **-39%** |
| Frame time P50 / P90 / P99 while scrolling (`frameDurationCpuMs`) | 40.7 / 56.7 / 258.7 ms | 40.5 / 56.5 / 187.7 ms | P99 better, P50 no change |
| Frames over 16.7 ms | 95.9% | 96.8% | **no improvement** |

What the optimised list does: `LazyColumn` with `key = { it.id }` and `contentType`, `@Immutable` models so cards are skippable, `remember`ed image requests, Coil `size(540x340)` decoding instead of the original bitmap, bounded Coil caches.

**Honest reading:** the list optimisations clearly cut recomposition work and memory, but **they did not reduce jank on this emulator**: both versions miss the 16.7 ms frame budget on ~96% of frames because the emulated 2-vCPU, software-rendered device is slow at everything. I re-ran the scroll test with the host GPU (naive: P50 32.1 ms, 92.5% janky; optimised after one more tweak, removing a redundant clip and shrinking the decode size: P50 36.3 ms, 95.3% janky) and got the same picture. So: the "jank percentage" here is a property of the emulator, not a verdict on real hardware, and I can't claim a frame-time win. This needs a physical low-end phone.

**Cold start** (6 iterations each, medians; ranges shown because they overlap):

| | No profile | With baseline profile |
|---|---|---|
| Time to initial display | 3186 ms (3025-4120) | 3393 ms (2371-4896) |
| Time to full display (cars on screen) | 5254 ms (4884-6412) | 4531 ms (3600-6086) |

The baseline profile (generated by `BaselineProfileGenerator`, committed as `app/src/main/baseline-prof.txt`) gave a **~14% better median time-to-full-display, but the ranges overlap and initial display was not better**, so treat it as "probably helps a little", not proven. I did not benchmark the unminified debug build against this one, so I have no "R8 before/after" start-up number; the size effect is measurable: **debug APK 19.7 MB vs R8-shrunk release APK 2.0 MB**.

**LeakCanary** is in debug builds. I drove the debug app through login, list, detail, booking, rotation (6 Activity destroys watched), bookings, sign-out and sign-in: **LeakCanary reported no leaks** (0 retained objects). That only covers the paths I exercised.

## Usability
[`docs/usability/heuristic-evaluation.md`](docs/usability/heuristic-evaluation.md) is an expert review of three screens against Nielsen's heuristics (the developer's own review, **not** user research), and [`docs/usability/usability-test-kit.md`](docs/usability/usability-test-kit.md) is a ready-to-run 5-person test plan with a SUS form. **No user sessions have been run yet and the findings are not implemented.**

## Image processing module (C++, NDK, JNI)

`:imgproc` is an Android library with a small image-processing core in **plain C++17 (no OpenCV)**, called from Kotlin through JNI, plus a **Kotlin implementation of the same kernels**. The app uses it to check pickup photos for blur before uploading them.

| Kernel | How |
|---|---|
| Bilinear resize | 16.16 fixed-point source coordinates (pixel centres aligned), 8-bit weights |
| Grayscale | integer BT.601 luma, `(77R + 150G + 29B + 128) >> 8` |
| Gaussian blur | separable, 14-bit integer kernel that sums to exactly 16384, edges clamped, sigma 0.1-10 |
| Sobel | `min(255, (|gx| + |gy|) >> 2)` |
| Blur score | variance of the 3x3 Laplacian over interior pixels (int64 sums), after scaling the longer side to 1024 px |

Everything is integer arithmetic (C++ is also built with `-ffp-contract=off`), so the C++ and Kotlin versions give **bit-identical output**. The emulator tests check this on many sizes and sigmas, not just "close enough".

```mermaid
flowchart LR
  PICK[System photo picker] --> DEC[Decode<br/>ImageDecoder / BitmapFactory + inSampleSize]
  DEC --> RS[Native resize<br/>longer side to 1600 px max]
  RS --> BD{BlurDetector<br/>score < 60?}
  BD -- sharp --> UP[JPEG q85, multipart upload<br/>POST /bookings/id/photos]
  BD -- blurry --> DLG[Dialog: Choose another / Upload anyway]
  DLG -- upload anyway --> UP
  UP --> PG[(Postgres: booking_photos)]
```

### JNI memory handling
- **Bitmaps:** `AndroidBitmap_getInfo` checks the format (RGBA_8888 only; `BlurDetector` converts other configs first and recycles the copy), then an RAII guard holds `AndroidBitmap_lockPixels` and always unlocks, including on error paths. Java exceptions are thrown only **after** unlocking. A recycled bitmap gives a Java exception, not a native crash (tested, both through the Kotlin checks and straight into C++).
- **Gray buffers** are **direct** `ByteBuffer`s (`GrayImage`). Native code uses `GetDirectBufferAddress` and checks `GetDirectBufferCapacity` against `width * height` before touching memory. Heap buffers, buffers that are too small and overlapping input/output buffers are all rejected.
- **No per-call native allocations escape:** temporary rows use `std::vector`; the only allocation failure path returns `OutOfMemoryError` to Java. A test runs 2,000 mixed calls and asserts native heap growth under 4 MB.
- Natives are bound with `RegisterNatives` in `JNI_OnLoad`, and `consumer-rules.pro` keeps them through R8. The instrumented tests ran under CheckJNI (enabled automatically for debuggable apps on the emulator) with no JNI errors in logcat.
- Arguments are validated twice: in Kotlin (`require`, clear messages) and again in C++ (so a caller that skips the Kotlin layer still gets an exception, not memory corruption). A test hook calls the raw natives to prove the C++ checks on their own.

### Pickup photo flow (new)
The app had **no photo upload before**. This adds one, additively: on *My bookings*, upcoming confirmed bookings get an **Add pickup photo** button. The photo is decoded, resized natively, scored, and if the score is below the threshold the user sees **"This photo looks blurry"** with **Choose another** or **Upload anyway** (the check never blocks an upload). The backend stores up to 10 photos (5 MB each, JPEG/PNG/WebP checked by magic bytes) per booking, owner-only, with the sharpness score.

### Benchmark: native vs Kotlin
Jetpack Microbenchmark (`:imgproc-benchmark`, release build, 50 measured runs each), on the same **sawari_lowend** emulator described under [Performance](#performance-measured) (Android 14 x86_64, 2 vCPUs). Input: a 1280x960 synthetic photo-like image. Both sides start from data already in their own form; `blurCheck` is the full cost the app pays starting from a `Bitmap` (the Kotlin side includes `Bitmap.getPixels`). Raw JSON: [`docs/bench/imgproc-emulator-benchmarkData.json`](docs/bench/imgproc-emulator-benchmarkData.json).

| Operation (1280x960) | C++ via JNI, median | Kotlin on ART, median | Speed-up |
|---|---|---|---|
| Resize to 640x480 | 3.84 ms | 9.14 ms | 2.4x |
| Grayscale | 0.60 ms | 3.75 ms | 6.3x |
| Gaussian blur, sigma 1.5 | 17.81 ms | 63.93 ms | 3.6x |
| Sobel magnitude | 6.82 ms | 12.74 ms | 1.9x |
| Laplacian variance | 2.59 ms | 4.16 ms | 1.6x |
| **Blur check, end to end from a Bitmap** | **13.85 ms** | **46.15 ms** | **3.3x** |

The same benchmark on CI (GitHub `ubuntu-latest`, API 34 x86_64 emulator with KVM, 2 vCPUs; run [50277159871](https://github.com/HxrshRaj/Sawari/actions/runs/50277159871), raw JSON in [`docs/bench/imgproc-ci-benchmarkData.json`](docs/bench/imgproc-ci-benchmarkData.json)) was about 3x faster in absolute terms, with similar ratios: resize 1.29 vs 2.54 ms (2.0x), grayscale 0.17 vs 1.33 ms (7.8x), Gaussian 3.54 vs 15.51 ms (4.4x), Sobel 2.03 vs 4.07 ms (2.0x), Laplacian variance 0.80 vs 1.27 ms (1.6x), **blur check 4.70 vs 12.29 ms (2.6x)**. Each CI run gets a different shared machine, so these will move between runs.

Allocations per run (median): native 0-1, Kotlin 0-11.5 (the Kotlin blur check copies pixels out of the bitmap and allocates intermediate arrays).

**APK size:** the universal release APK grew from 2,067,783 to 3,024,518 bytes (+0.91 MiB). Almost all of that is `libsawari_imgproc.so` for three ABIs, stored uncompressed: 353 KB (arm64-v8a), 214 KB (armeabi-v7a), 340 KB (x86_64). A per-ABI download (App Bundle) would add about one of those. While measuring this I found AGP had been packaging the library **unstripped** (855 KB on arm64) because the app module did not name an NDK version; pinning it fixed that.

### Blur threshold
`BlurDetector` flags a photo as blurry when its score is below **60**. On the synthetic 640x480 test scene the score falls fast as blur grows: sharp 221.1, sigma 0.8 23.8, sigma 1.5 4.8, sigma 2.5 1.7, sigma 4 1.0 (printed by the C++ tests). The emulator test runs a sharp and a sigma-6-blurred 2400x1800 JPEG through the real decode, resize and native check, and they land on the correct sides of 60. **60 is a heuristic picked from these synthetic images, not calibrated on real phone photos.** That is why it only warns.

### Build and test it
```bash
# C++ kernels on the host (Linux/WSL/macOS; needs CMake and a C++17 compiler; fetches GoogleTest if not installed)
cmake -S imgproc/src/test/cpp -B build/host && cmake --build build/host -j && ctest --test-dir build/host --output-on-failure
cmake -S imgproc/src/test/cpp -B build/host-asan -DSANITIZE=ON && cmake --build build/host-asan -j && ./build/host-asan/imgproc_tests

./gradlew :imgproc:testDebugUnitTest            # 12 JVM tests for the Kotlin kernels
./gradlew :imgproc:connectedDebugAndroidTest    # 16 JNI tests, needs an emulator/device
./gradlew :imgproc-benchmark:connectedReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR   # drop the flag on a real device
```
NDK **27.2.12479018**, CMake **3.22.1**, ABIs arm64-v8a, armeabi-v7a, x86_64, 16 KB page-size aligned. On Windows, deep checkout paths break CMake/Ninja: set `sawari.buildRoot=C:/short/dir` in `~/.gradle/gradle.properties` (it moves build outputs and the CMake staging folder there; unset on CI).

CI runs all of it: the C++ tests (plain and ASan/UBSan) on Ubuntu, the JVM tests and lint, and an API 34 emulator job with the imgproc JNI tests, the app's emulator tests and the benchmark. Benchmark results from CI are uploaded as an artifact; they come from a different, shared machine, so compare them with each other, not with the table above.

### Known limitations (image module)
- **The blur threshold (60) is not calibrated on real photos**, only on synthetic scenes. It warns rather than blocks for that reason.
- **All benchmark numbers come from an x86_64 emulator** on a laptop, not an ARM phone. The arm64 build compiles but I have **not run it on a physical device**, so ARM speed-ups are unmeasured.
- The C++ kernels are scalar (no NEON/SSE intrinsics, no threads). Whatever vectorising the compiler does at `-O2` is all there is.
- No 32-bit x86 library: on such a device `BlurDetector` falls back to the Kotlin version (`Engine.KOTLIN`).
- The Kotlin fallback reads the whole bitmap with `getPixels` before scaling, which costs more memory than the native path on large images (the app keeps photos at 1600 px or less, which bounds this).
- On API 26-27 photos are decoded with `BitmapFactory`, which **does not apply EXIF rotation**, so a portrait photo can upload sideways on those versions. API 28+ uses `ImageDecoder`, which does.
- Photos are stored in Postgres (`bytea`). That works for a demo; a real service would use object storage. **Live deployment:** Render's free Postgres had expired (deploy logs: `Name or service not known` for the database host), so every deploy from 2026-12-18 failed its health check and the API stopped answering. On 2026-12-22 I created a new free database, pointed `DATABASE_URL` at it and redeployed. Against `https://sawari-api-1krd.onrender.com` I then checked: register, book (and `409` for the same slot again), photo upload, list, a byte-identical download, `415` for a non-image, `401` without a token, and cancel. **The new free database expires on 2027-01-21** and will need recreating after that. Building the same Docker image locally first also exposed a start-up race on an *empty* database (two workers both running `CREATE EXTENSION`, one crashing), now fixed and covered by a test.

## Release build and Play Store (not published)
Signing config comes from `keystore.properties` (git-ignored), e.g.:
```properties
storeFile=sawari-upload.jks
storePassword=...
keyAlias=sawari
keyPassword=...
```
Then `./gradlew :app:bundleFirebaseRelease -Psawari.releaseBaseUrl=https://YOUR-SERVICE.onrender.com/`. Without a keystore the release APK builds unsigned (`app-lite-release-unsigned.apk`, verified). Listing text, data-safety answers and the privacy policy are in [`store/`](store). **Publishing needs the owner's Google Play developer account (one-time fee), so I stopped before that step.**

## Deploying the backend (Render)
`render.yaml` is a Blueprint: a Docker web service (`backend/Dockerfile`) plus a free Postgres, with `DATABASE_URL` wired in and a generated `JWT_SECRET`. In Render: *New → Blueprint → pick this repo*. The public docs URL will be `https://<service>.onrender.com/docs`. Deployed at https://sawari-api-1krd.onrender.com. I curl-tested the live service: `/health`, 24 cars in 3 cities, register, book, the same booking again (`409`), cancel. On 2026-12-22, after recreating the expired free database, I repeated that and also uploaded, listed and downloaded a pickup photo.

## Quality
| Area | Status | Where |
|---|---|---|
| Accessibility | **Done and run**: automated Compose accessibility checks and 48dp touch-target assertions on all 5 screens, 200% font-scale fixes, contrast fixes, screen-reader focus order. TalkBack by ear **not run** | [docs/ACCESSIBILITY.md](docs/ACCESSIBILITY.md) |
| Crash analysis with Crashlytics | **Not run.** Needs a real Firebase project and `google-services.json` | n/a |
| Figma to Compose | **Not done** | n/a |
| Device / OS-version matrix | **Not run.** Only an Android 14 emulator has been used | n/a |

## Future scope
- **iOS (SwiftUI) client**, not started. The architecture was kept portable on purpose: the FastAPI backend is client-agnostic, the domain layer (models, `AppResult`/`AppError`, use cases) has no Android types, and the unidirectional-state ViewModels map onto SwiftUI view models (`@Observable`, `async/await` in place of `Flow`, SwiftData/Core Data in place of Room as the offline source of truth). Needs a Mac to build.
- Crashlytics end-to-end verification against a real Firebase project, a Figma-to-Compose design pass, and a real-device / multi-OS-version test matrix (see the Quality table above).
- Encrypted token storage, pagination, and real payments.

## Honest limits
- **Free-tier hosting:** the Render service sleeps when idle (slow first request) and the free Postgres is time-limited (the current one expires on 2027-01-21; the first one already expired once). The emulator walkthrough, offline test and benchmarks were run against a local backend, not the Render one.
- **No real payments**, no real fleet. Prices are illustrative INR; total = hours x hourly rate.
- **Car photos are stock images reused across the catalogue** (9 photos, 24 cars) and do not match the car names.
- **Firebase Crashlytics/Analytics are integrated and compile, but I never saw an event or crash in a Firebase console** (no Firebase project is available to me). The `firebase` flavour is therefore unverified end to end.
- **All performance numbers are from an emulator**, not a physical device, and the frame-time results are inconclusive (see above). Start-up numbers are noisy (6 iterations).
- Auth token is stored in plain DataStore (not encrypted); fine for a demo, not for production.
- No push notifications, no pagination (24 cars), no payment/ID verification, English only.
- **Image module and pickup photos:** see their own [Known limitations](#known-limitations-image-module).
- Play Store: listing assets prepared, **not published**; feature graphic and 512x512 store icon still to make.
