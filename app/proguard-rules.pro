# LiteRT-LM calls into its native library by name.
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn com.google.ai.edge.litertlm.**

# sherpa-onnx (offline voice) calls into its native library and reads its config classes from JNI.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Custom views inflated from XML are only created by the framework through (Context, AttributeSet).
# Without this, R8 (debug builds are minified) drops that constructor and the app crashes on launch (0.3.14 bug).
-keepclasseswithmembers class * extends android.view.View {
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
# Manifest components (activities, services, receivers, providers such as UpdateFileProvider) are created by name.
-keep class * extends android.app.Activity { public <init>(); }
-keep class * extends android.app.Service { public <init>(); }
-keep class * extends android.service.quicksettings.TileService { public <init>(); }
-keep class * extends android.content.BroadcastReceiver { public <init>(); }
-keep class * extends android.content.ContentProvider { public <init>(); }

# Rust swype-core native library (libswype_core.so) calls JNI exports on SwypeCore by exact name.
-keep class com.draven.phonecontroller.SwypeCore { *; }
