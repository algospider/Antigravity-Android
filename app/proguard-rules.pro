-keep class dev.algospider.agent.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @kotlinx.serialization.Serializable *;
}
-dontwarn kotlinx.serialization.**
-dontwarn io.ktor.**
-dontwarn org.eclipse.jgit.**
-dontwarn fi.iki.elonen.**
