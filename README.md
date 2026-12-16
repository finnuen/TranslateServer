Direct download latest

Android        :  https://github.com/finnuen/TranslateServer/releases/latest/download/TranslateServer.apk

# Translate Server

Translate Server runs a GGUF translation model on an Android phone and serves it through a local OpenAI-compatible endpoint. [Lemon MTL](https://github.com/finnuen/LemonMTL) can then translate manga pages on the same phone, or another device on the same Wi-Fi, without a cloud provider or an API key.

![Translate Server running on Android](docs/screenshot.png)

- **Models on demand** — four built-in models from Hugging Face and any direct `.gguf` link. Nothing is bundled in the APK. The built-ins download from `finnuen/TranslateServer-models` (a mirror of the original files) and fall back to the original repositories; both are pinned to exact revisions and checked against the catalog's SHA-256.
- **Ready to use, including your own GGUFs** — downloaded models and any `.gguf` files you place in `Phone storage/Translate Server/Models` are listed under `Ready to use`, with the quant in every built-in name. Split GGUFs are listed once from their first shard. Selecting a model that is probably too big for the phone's RAM warns first (`Use it anyway` / `Cancel`); a model that cannot possibly fit in RAM is refused when starting the server instead of thrashing storage.
- **Models on phone storage** — approve file access once and models live in `Phone storage/Translate Server/Models`, where any file manager can see them. Models already in the app's private folder are moved there when access is granted; until then the app keeps using its own folder.
- **Downloads that survive the app** — a foreground service keeps a download going when the app is in the background, resumes after a dropped connection, and checks the built-in models' SHA-256 before using them.
- **Streaming that stays intact** — the endpoint answers Lemon MTL's request shape with server-sent events. Each numbered segment is translated with the model's own prompt format, and the JSON array is assembled live as tokens arrive; multi-byte characters split across tokens are never corrupted.
- **Fast on the phone's big cores** — the arm64 library is built with ARMv8.2 dot-product and fp16, threads are pinned to the fastest CPU cluster, each model's shared prompt prefix stays in the KV cache, and Hy-MT2 and PLaMo translate a page's segments in parallel. A 15-segment Hy-MT2 page that took 89 s now takes about 7 s for short lines and 13–16 s for long ones; a 15-line PLaMo 0.8B page dropped from about 3.6 s to 2.4 s (see [Performance](#performance)).
- **Speed you can see** — the notification keeps one simple line: the live token speed while a request generates, then the last request's speed. The app shows a detailed speed card: live segment and tokens, the last request's tokens, generation and prefill times, token speed and total time, and time-weighted session totals since the server started.
- **A stale model choice still translates** — every request's `model` name is compared with the model actually loaded, ignoring spaces and case. A different name (for example Lemon MTL still holding the model from before you switched in Translate Server, or an empty model box sent as `gpt-4o-mini`) falls back to the loaded model instead of failing the page, and the response reports the loaded id.
- **Quiet update check** — on launch the app asks GitHub for the newest release once on a worker thread. Nothing appears unless a newer version exists; then a dialog names both versions and opens the download page. `Settings` shows the running version with `Check for updates`. The app never downloads or replaces itself, and a failed check never interrupts startup.
- **One simple screen, Blue Ocean palette** — pick a model, start or stop the server, copy the endpoint URL. The colours follow Lemon MTL's Ocean theme (Blue Ocean): blue `#1F6FEB` on white in light mode, light blue `#6EA8FE` on black in dark mode, with the same tinted title bar and accent surfaces. Port, model selection and the model list are the only settings.

## Models

| Model | Size | Languages | Notes |
|---|---|---|---|
| Hy-MT2 1.8B Manga v5 (Q4_K_M) | 1.13 GB | Japanese → English only | Fine-tune for short manga dialogue, one line at a time |
| PLaMo 3 Translate 0.8B (Q4_K_M) | 573 MB | 53 languages | Smallest and fastest; the best starting point |
| PLaMo 3 Translate 2B (Q4_K_M) | 1.81 GB | 53 languages | Better quality, more memory and time |
| PLaMo 3 Translate 8B (Q4_K_M) | 5.28 GB | 53 languages | Best quality; needs about 6 GB free storage and a 12 GB phone |

The built-in list names the exact files from `fumetodev/Hy-MT2-1.8B-JP-Manga-Finetune-v5-GGUF` and the three `pfnet/plamo-3-translate-*-GGUF` repositories, with their published sizes and SHA-256 hashes. All four files download directly from Hugging Face without an account; no token is needed. Exact copies live in `finnuen/TranslateServer-models` and are tried first, with the pinned original repository as fallback; the file is checked against the SHA-256 either way.

PLaMo 3 Translate's 53 languages cover most of Lemon MTL's targets, but not `Portuguese (Brazil)`, `Portuguese (Portugal)`, `Turkish`, `Ukrainian`, `Czech`, `Mongolian`, `Tibetan`, `Cantonese` or `Uyghur`. Choosing one of those with a PLaMo model returns a clear error on that page (the run continues with the next page when Lemon MTL's `Skip failed pages` is on); use another provider for those languages. Hy-MT2 Manga v5 answers only `Japanese → English`.

**Add model from link** accepts a direct `.gguf` URL. A Hugging Face `/blob/` page link is converted to the matching `/resolve/` download link; other pages are refused with a message. A custom GGUF is used as an ordinary chat model with the prompt template embedded in the file (ChatML if the file has no usable template), so its quality and instruction-following depend on the model. Custom downloads have no published checksum to verify.

## Connect Lemon MTL

1. Download a model, tap it to select it, then tap `Start server`.
2. In Lemon MTL open `Settings → Provider → + Local endpoint`.
3. Use one of the URLs shown on the Translate Server card:
   - Same phone: `http://127.0.0.1:8080/v1`
   - Another device on the same Wi-Fi: `http://<phone-ip>:8080/v1`
4. Leave the API key empty. In the `Model` box pick the id the server reports if you like (the server card shows it with a copy icon, for example `plamo-0.8b`, `hy-mt2-1.8b-manga-v5` or a custom model's `custom-…` id); a stale or different name still uses the loaded model.
5. Start a translation. Pages are sent and translated one segment at a time; the `Stop` button on the page cancels the request and stops generation.

**A wrong model choice falls back to the active model.** The `model` field of every chat request is checked against the loaded model id (ignoring surrounding spaces and ASCII case). If it differs — Lemon MTL kept the model from before you switched here, or its model box is empty (`gpt-4o-mini`) — the request is translated with the model actually loaded and the response reports that loaded id, so the page still works without refreshing Lemon MTL's Model box. `/v1/models` lists only the loaded model and `/health` reports it as `model`.

The server also answers `/health`, accepts the same paths without `/v1` (`/chat/completions`, `/models`, `/health`), and ignores the API key. Stop the server before changing the selected model, deleting a model, or changing the port.

The translation request formats are:

- **Lemon MTL** sends a system line and a user prompt with numbered lines after `Segments:`. For the built-in translation models the server finds the source and target language, translates each segment with the model's recommended prompt, and returns a JSON array of strings — the same shape a cloud provider returns. The JSON is streamed piece by piece, so a client reading server-sent events sees progress before the page is finished.
- **PLaMo 3 Translate** gets the PFML3 prompt format directly, with the target language code (`en`, `ja`, `zh-hans`, `zh-hant`, …), greedy sampling and the tag/bos stop tokens. A plain message without a Lemon prompt is translated too; when no target is given it uses PLaMo's Japanese ↔ English switching (kana/kanji goes to English, other text to Japanese), or `target_lang=` from a `[plamo-translate]` system message.
- **Hy-MT2 1.8B Manga v5** gets the exact prompt from its model card in the Hunyuan chat template, with the sampling values the card recommends. It is Japanese → English only: another target language returns a clear error suggesting a PLaMo model.
- **Custom models** receive the messages unchanged through the GGUF's chat template. A Lemon prompt is passed straight through, so the model itself has to answer with the JSON array; nothing is rewritten or wrapped.

Lemon MTL's `Additional instructions` and page context are not forwarded to the built-in translation models (their prompt formats do not take arbitrary instructions); every segment is translated on its own, in page order.

## Performance

- **Build for the phone's CPU.** The `arm64-v8a` llama.cpp library is compiled for ARMv8.2-A with dot-product and fp16 (`tools/build-native.ps1`). Without dot-product, llama.cpp cannot use its repacked Q4_K/Q6_K int8 GEMM kernels; token generation and especially prompt prefill run several times slower. Loading on an arm64 phone without dot-product (pre-2018) stops with a message instead of executing an unsupported instruction.
- **Fast cores only, one pool.** Decode and prefill share one thread pool, pinned through the kernel's cpufreq files to the fastest CPU cluster (the four big cores on a 4+4 phone). Twelve-core and 8-core phones pick their big cluster first. Adding little cores or running separate decode/prefill pools were both measured much slower (little cores hold up every graph barrier; an idle pool's workers poll and steal cycles).
- **Shared prefix in the KV cache.** Hy-MT2's ~50-token manga instruction block and PLaMo's PFML3 opening are identical for every segment and request. The engine evaluates that prefix once into the KV cache and keeps it there; each segment then prefills only its line and the few assistant/target tokens. The prefix survives across requests and is only re-evaluated after a server restart (cold-start first request pays about one extra prefill).
- **Hy-MT2 and PLaMo pages translate in parallel.** Up to eight segments are prefilled in one batch and decoded together, one token per active sequence per step (up to 8 working sequences plus one holding the cached prefix; 512 tokens per sequence). Tokens reach the client in segment order: segment 1 streams live while later segments finish in the background, then buffered segments are written in order. Custom models keep the serial single-sequence path.
- **Small logits buffer.** The context asks for logits only for the last token of each segment (at most one output per sequence) instead of for every token in a batch, saving over a hundred MB of RAM.

Measured on the test phone (4×Cortex-A78 big cores up to 2.2 GHz + 4×Cortex-A55, Android 16, warm prefix cache):

| Page | Before | Now |
|---|---|---|
| Hy-MT2 1.8B Manga v5 Q4_K_M, 15 short lines (111 prompt tokens, 75 generated) | - | about 7 s |
| Hy-MT2 1.8B Manga v5 Q4_K_M, 15 long lines (264 prompt tokens, 197 generated) | - | 13–16 s |
| Hy-MT2 1.8B Manga v5 Q4_K_M, user's 15-segment manga page (133 generated, 15.6 s of decode + 73 s of repeated prefill before) | 89 s | about 10–11 s expected (same mix of ~170 suffix tokens and 133 generated) |
| PLaMo 3 Translate 0.8B Q4_K_M, 15 short lines (53 generated) | 3.5–3.7 s | 2.4–2.5 s (decode 2.1 s → 1.25 s) |

The first request after starting a server adds roughly 1–1.5 s for the cold prefix prefill. Actual times depend on the phone and thermal state; on the same phone BigMoeOnEdge took about 15 s for the 15-segment page.

## Speed figures

The notification shows one line while the server runs:

- while a request generates: `18.0 tok/s · PLaMo 3 Translate 0.8B` (or `Translating…` until the second token makes a rate available);
- when idle after a request: `Last 16.4 tok/s · PLaMo 3 Translate 0.8B`;
- with no request yet: the model name alone. If a download is running at the same time its progress follows after a `·`.

The **Translation speed** card in the app (visible while the server is running) shows the details:

- **Live** (`LIVE` badge): the segment in progress (`Now · segment 2 of 3`), the current segment's decode speed, tokens generated so far in the request, and the time since the current segment's first token. The live rate uses `(tokens − 1) / time since the first token` and resets at each segment, so prompt prefill between segments does not drag it down. The previous request's summary stays underneath.
- **Last request** (when idle): the same tokens, generation time and token speed the final figures use, plus segments, total request time, prompt tokens and prompt prefill time/speed. "Total request time" is wall-clock time inside the HTTP handler and includes prompt prefill; "Generation time" and "Token speed" cover only token generation after prefill. A failed or cancelled request clears the live state and does not replace the last successful request.
- **Session**: requests completed with separate failed and cancelled counts, segments, generated tokens, total generation time, the time-weighted average token speed (`generated tokens ÷ generation time`) and prompt prefill totals, all since the server last started.

Token counts and timings come from the native decode loop in `llama_jni.cpp`: generated tokens exclude end-of-sequence and stop tokens; prefill covers the tokens actually evaluated (with prefix reuse, `Prompt tokens` is only the lines/segment markers after the first request); decode covers the generation loop. For a batched Hy-MT2 or PLaMo page, decode is the wall-clock time of the parallel loop, so `Token speed` is the aggregate rate of all sequences (for example 197 tokens in 10.1 s ≈ 19.5 tok/s), and live speed is the overall emitted-token rate. A custom model request is one request with no fixed segment count. The counters reset every time the server starts.

## Updates

On every launch (once per process, on a worker thread after the window is up) the app makes one unauthenticated request:

```
GET https://github.com/finnuen/TranslateServer/releases/latest
```

with redirects disabled. GitHub answers `302` with `Location: https://github.com/finnuen/TranslateServer/releases/tag/<tag>`; the tag is read from the last path segment, a leading `v` is stripped, and the numbers are compared part by part (`1.10` is newer than `1.9`). This redirect route needs no JSON parser, no API key and has no API rate limit.

- **Launch check** — silent unless the latest tag is newer than the running version. A network failure, a timeout, a 404 before the first release or any unexpected answer does nothing; the app starts and works normally.
- **Newer version** — a dialog says `Version 1.7 is available — this is 1.6.` with `Open download page` (opens the release page in the browser) and `Later`. Nothing is downloaded or installed automatically.
- **On demand** — `Settings` shows `Version <running>` beside `Check for updates`. A newer version opens the same dialog; if the running version is the newest, a message says so; if the request fails, it says `Could not check for updates`.
- **Installing** — download the APK from the release page and install it over the existing app. Releases are signed with the same key, so models, the selected model and settings are kept. The first release must be published on GitHub before the check can find anything; before that, the launch check stays quiet and the manual check reports that it could not check.

## Requirements

- Android 8.0 (API 26) or newer. Phone builds are `arm64-v8a` and need ARMv8.2 dot-product support (a 64-bit phone from 2018 or newer); `x86_64` is for emulators. The arm64 build uses dot-product and fp16 instructions and refuses a phone without dot-product with a message instead of crashing.
- Free storage for the chosen model plus about 100 MB of working space. Models are saved in `Phone storage/Translate Server/Models` once you grant file access (All files access on Android 11+, the storage permission on Android 8–10); until then they stay in the app's own external files folder and are removed when the app is uninstalled. Granting access moves existing models and partial downloads to `Phone storage/Translate Server/Models`, where they stay across reinstalls as long as you keep that folder. Any other `.gguf` file dropped into `Phone storage/Translate Server/Models` appears in `Ready to use` as a local chat model (split GGUFs from their first shard); it is not copied or checksum-verified.
- Memory: about 4 GB of RAM is comfortable for PLaMo 0.8B, 6 GB or more for 2B, and a 12 GB phone for 8B; Hy-MT2 1.8B is between them. Selecting a model estimated to need more than 75% of the phone's RAM shows `This model is probably too big for this phone` with `Use it anyway` and `Cancel`. Starting the server refuses outright a file that cannot possibly fit in RAM, with a clear message, so a very large model cannot stall the phone. Loading fails with a message instead of crashing when memory is short.
- On Android 13+, allow notifications so the foreground notification can show the live/last token speed, download progress and its `Stop` actions. The server and downloads still run if the permission is denied.
- Wi-Fi is strongly recommended for downloads (the built-in files are 0.57–5.28 GB).

The server is CPU-only. It holds a partial wake lock and a high-performance Wi-Fi lock while running so requests keep working with the screen off; this uses more battery than an idle phone.

## Build

Prerequisites: JDK 21, Android SDK with platform 36 and build-tools, Android NDK `28.2.13676358` (another installed NDK is used as a fallback), CMake 3.22 or newer and Ninja on `PATH`. Set `ANDROID_HOME` if the SDK is not at `%LOCALAPPDATA%\Android\Sdk`.

```powershell
.\build.bat
```

or, from PowerShell:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

`build.ps1` bumps the minor version, builds the native library from the vendored llama.cpp when it is missing or stale, runs the JVM unit tests, builds the APK and prints its path:

- `build\TranslateServer_v<version>.apk` when release signing is configured in `keystore.properties` (`storeFile`, `keyAlias`, `storePassword`, `keyPassword`; all gitignored), otherwise
- `build\TranslateServer_v<version>-debug.apk`, a debug-signed test build.

On this machine the release key is `..\_Keys\translateserver-release.jks` (alias `translateserver`). It is the app's update identity and lives outside the repository, so keep a backup of it.

Useful flags: `-KeepVersion` builds the current `version.txt` again, `-Version 1.0` sets it, `-RebuildNative` forces the C++ rebuild, and `-NativeOnly` stops after the native libraries. The version lives in `version.txt`; the APK's versionName, versionCode and the running app read the same number.

Dependencies: the Android Gradle Plugin 8.13.2, Kotlin 2.2.21, Jetpack Compose with Material 3, OkHttp 4.12.0 and kotlinx-coroutines. `third_party/llama.cpp` is vendored at commit `08c00f2becc85024ef5cb4d705e402bf9a65b0a0` (MIT); `tools/build-native.ps1` cross-compiles only its library targets with CMake and Ninja and strips the result. `app/src/main/jniLibs` is generated and not committed.

```powershell
# JVM unit tests: prompt parsing, PFML3/Hy prompts and shared prefixes, UTF-8
# decoder, JSON streamer, HTTP/SSE server, batched generation (Hy + PLaMo),
# model fallback, speed metrics, update checking, model-folder migration,
# local GGUF scanning and oversized-model checks (45 tests)
.\gradlew.bat :app:testDebugUnitTest

# Exercise a running server the way Lemon MTL does (streaming + non-streaming,
# model-name fallback check)
adb forward tcp:18080 tcp:8080
node tools\smoke_test.mjs http://127.0.0.1:18080 --kind plamo
```

`node tools\smoke_test.mjs … --kind hy` runs the same check with Japanese → English input for the Hy-MT2 model. The script reads the loaded id from `/health` and sends it as `model`, then checks that a deliberately different name still translates with the loaded model.

To time a 15-segment page on a running server (first request is cold for the prefix):

```powershell
adb forward tcp:18080 tcp:8080
node tools\bench-page.mjs http://127.0.0.1:18080 plamo-0.8b plamo
node tools\bench-page.mjs http://127.0.0.1:18080 hy-mt2-1.8b-manga-v5 hy
```

## Storage, logs and privacy

Models never leave the phone and requests go only to the endpoint on the phone. The app talks to Hugging Face (or the host of a custom link) for downloads and to GitHub for the update check — one unauthenticated `GET /releases/latest` at launch and on demand, carrying no account, identifier or version report. There is no analytics or account.

```
Translate Server/Models/   downloaded .gguf files, .part partial files and your own .gguf files (once file access is granted)
Android/data/lemon.translateserver/files/models/   the same files before access is granted (fallback)
/data/data/lemon.translateserver/files/logs/server.log   app log (rotated at 1 MB)
```

On first launch the app asks for file access to use `Phone storage/Translate Server/Models`. Choosing `Later` leaves a card under `Models` with the same `Grant file access` button. On Android 11+ the button opens the system `Allow management of all files` screen for Translate Server; on Android 8–10 it asks for the storage permission. After access is granted the app moves every `.gguf` and `.gguf.part` from its private folder into `Phone storage/Translate Server/Models` (pausing active downloads and resuming them there) and saves new downloads there. If a file with the same name exists in both folders, the larger one wins.

Downloads try `finnuen/TranslateServer-models` first and fall back to the pinned original repository on a network/HTTP error or checksum mismatch; a partial download resumes with a Range request from whichever source is tried next. Anything else ending in `.gguf` in the model folder is shown under `Ready to use` as a local chat model and is run straight from the folder, with no copy and no checksum; the list is rescanned when the app returns to the foreground. Split files named `…-00001-of-NNNNN.gguf` + `…-00002-of-NNNNN.gguf` appear once, from the first shard, and their sizes are summed.

The log is also on logcat under the `download`, `service`, `http` and `LlamaCpp` tags. `adb shell run-as lemon.translateserver cat files/logs/server.log` reads it from a debug build.

## Licence

Translate Server is Apache-2.0. Bundled libraries and the downloaded models keep their own licences; see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). Model weights are not part of the APK: the Hy-MT2 manga fine-tune is Apache-2.0, while PLaMo 3 Translate is under the PLaMo Community License (free for personal and non-commercial use; commercial use has registration or licence terms).
