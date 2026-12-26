-keep class dev.antigravity.mobile.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @kotlinx.serialization.Serializable *;
}
-dontwarn kotlinx.serialization.**
-dontwarn io.ktor.**
-dontwarn org.eclipse.jgit.**
-dontwarn fi.iki.elonen.**
