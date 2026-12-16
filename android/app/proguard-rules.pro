# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.cth2216.voiscribe.**$$serializer { *; }
-keepclassmembers class com.cth2216.voiscribe.** {
    *** Companion;
}
-keepclasseswithmembers class com.cth2216.voiscribe.** {
    kotlinx.serialization.KSerializer serializer(...);
}
