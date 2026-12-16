# Changelog

## 1.6

- **PLaMo pages translate segments in parallel too**
  PLaMo 3 Translate now uses the same batched generation path as Hy-MT2: up to eight page segments are prefilled in one batch and decoded together, each with its own sampler state, while tokens still stream in segment order. On the test phone a 15-line PLaMo 0.8B page dropped from 3.5–3.7 s to 2.4–2.5 s (decode 2.08 s → 1.25 s); Hy-MT2 behavior is unchanged. PLaMo segments now share the same 512-token per-sequence context as Hy-MT2.

## 1.5

- **`Ready to use` section and user `.gguf` files**
  Downloaded models move to a `Ready to use` section at the top of the list, which is hidden when nothing is ready. Any other `.gguf` files placed in `Phone storage/Translate Server/Models` appear there automatically as local chat models (no copy, no checksum); split GGUFs are listed once from their first shard. The list is rescanned when the app returns to the foreground.

- **Thinner model cards with the actions on the side**
  `Download` sits on the right side of each card and becomes `Select` (or `Selected`) once the model is ready, with `Delete`/`Remove` underneath; the extra `Downloaded` status row is gone. Built-in and local model names now state the quantization (`· Q4_K_M`, `UD-IQ2_XXS`, …), and PLaMo's badge still says `53 languages`.

- **Oversized model warning and hard safety guard**
  Selecting a model estimated to need more than 75% of the phone's RAM shows `This model is probably too big for this phone` with `Use it anyway` and `Cancel`. Starting the server refuses a file that cannot possibly fit in RAM immediately, with a clear message, instead of thrashing storage or freezing the phone.

- **A stale model name falls back to the loaded model**
  Requests that name a different model (for example Lemon MTL still holding the previous model after a switch here, or an empty model box) are translated with the model actually loaded instead of returning HTTP 404 `Model unavailable`. The response reports the loaded id.

- **Built-in models download from a pinned mirror first**
  The four built-in GGUFs are mirrored from the original repositories to `finnuen/TranslateServer-models`; downloads try the pinned mirror and fall back to the pinned original repository on network/HTTP errors or checksum mismatch. SHA-256 verification is unchanged.

## 1.4