# Third-party licences

Translate Server itself is licensed under Apache-2.0 (see `LICENSE`). The
following components are used by or offered through the app.

## Libraries included in the APK

| Component | Version | Licence |
|---|---|---|
| llama.cpp (vendored in `third_party/llama.cpp`, commit `08c00f2becc85024ef5cb4d705e402bf9a65b0a0`) | master at that commit | MIT — full text in `third_party/llama.cpp/LICENSE` |
| Android Gradle Plugin / AndroidX (Activity Compose, Lifecycle, Compose UI, Material 3, Material Icons) | as pinned in `app/build.gradle.kts` | Apache-2.0 |
| Kotlin standard library and kotlinx-coroutines | 2.2.21 / 1.10.2 | Apache-2.0 |
| OkHttp | 4.12.0 | Apache-2.0 |
| org.json | 20240303 (unit tests only; Android's bundled copy at runtime) | JSON licence ("good, not evil") for the test artifact; Android runtime copy is Apache-2.0 |

The AndroidX, Kotlin and OkHttp artefacts are fetched from Maven repositories at
build time. Their licence texts ship inside the corresponding POM/JAR files and
at their upstream repositories.

## Model weights (downloaded on request, never bundled)

No model weights are included in the APK. The built-in entries download files
published on Hugging Face by their authors:

| Model | Repository | Licence |
|---|---|---|
| Hy-MT2 1.8B Manga v5 (fine-tune of `tencent/Hy-MT2-1.8B`) | `fumetodev/Hy-MT2-1.8B-JP-Manga-Finetune-v5-GGUF` | Apache-2.0 (base model: Apache-2.0) |
| PLaMo 3 Translate 0.8B, 2B, 8B (GGUF Q4_K_M) | `pfnet/plamo-3-translate-0.8b-GGUF`, `pfnet/plamo-3-translate-2b-GGUF`, `pfnet/plamo-3-translate-8b-GGUF` | PLaMo Community License (Preferred Networks, Inc.) |

The PLaMo Community License permits personal and non-commercial use free of
charge; commercial use depends on revenue and may require registration or a
separate agreement with PFN. The licence text is in each PLaMo repository and
in the model card. The app only downloads the files a user asks for; it does
not grant any additional rights to the weights.

Custom links added by the user point at files the user chooses; their licence
is whatever the publisher states.
