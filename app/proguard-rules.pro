# Keep attributes needed by Gson and Kotlin reflection
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes SourceFile,LineNumberTable

# Keep all Veto serialized data models (Settings, Allowlist, LogEntry, Location, etc.)
-keep class com.neubofy.veto.data.** { *; }
-keepclassmembers class com.neubofy.veto.data.** { *; }

# Keep Gson TypeToken subclasses
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

-keep class com.neubofy.veto.family.** { *; }
-keep class fi.iki.elonen.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-keep class org.json.** { *; }
-keepattributes Signature, *Annotation*, EnclosingMethod
-dontwarn fi.iki.elonen.**
-dontwarn net.i2p.crypto.eddsa.**
# Please add these rules to your existing keep rules in order to suppress warnings.
# This is generated automatically by the Android Gradle plugin.
-dontwarn sun.security.x509.X509Key
-dontwarn sun.security.**
