# TranslateServer does not enable minification (isMinifyEnabled = false), so no
# keep rules are needed. The JNI method names in NativeLlama.kt must stay in
# step with llama_jni.cpp; if minification is ever turned on, add:
#   -keep class lemon.translateserver.llm.NativeLlama { *; }
#   -keep interface lemon.translateserver.llm.TokenListener { *; }
