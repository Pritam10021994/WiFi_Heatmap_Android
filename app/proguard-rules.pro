# Minification is disabled for the internal build. Rules kept for when it is turned on.
-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class com.marquis.wifiheatmap.**$$serializer { *; }
-keepclassmembers class com.marquis.wifiheatmap.** { *** Companion; }
-keepclasseswithmembers class com.marquis.wifiheatmap.** { kotlinx.serialization.KSerializer serializer(...); }
