# ProGuard rules for AutoMate
-keepattributes *Annotation*
-keep class com.automate.data.db.entity.** { *; }
-keep class com.automate.domain.model.** { *; }

# sherpa-onnx ships Kotlin metadata R8 cannot parse; ignore the phantom class.
-dontwarn kotlin.Xetadata

# sherpa-onnx JNI bindings are reached via native/reflection.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclassmembers class com.k2fsa.sherpa.onnx.** { *; }
