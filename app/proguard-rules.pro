# LiteRT-LM calls into its native library by name.
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn com.google.ai.edge.litertlm.**

# sherpa-onnx (offline voice) calls into its native library and reads its config classes from JNI.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
