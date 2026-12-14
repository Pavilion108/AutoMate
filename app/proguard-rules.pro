# ProGuard rules for AutoMate
-keepattributes *Annotation*
-keep class com.automate.data.db.entity.** { *; }
-keep class com.automate.domain.model.** { *; }
-dontwarn kotlin.Xetadata
-dontwarn kotlin.metadata.**
-keep class kotlin.Xetadata { *; }
