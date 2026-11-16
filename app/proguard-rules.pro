# Retrofit/Moshi read generic signatures and annotations at runtime.
-keepattributes Signature,*Annotation*

# Network response models currently use Moshi's reflective Kotlin adapter.
# Keep only this small model package; the remainder of the app is still optimized
# and obfuscated by R8.
-keep class com.hendo.hendomusic.network.** { *; }

# jaudiotagger contains an optional desktop-only artwork decoder. Android uses
# the byte-array artwork APIs instead, so these unavailable Java SE types are
# safe to ignore during R8 analysis.
-dontwarn java.awt.image.BufferedImage
-dontwarn javax.imageio.ImageIO
-dontwarn javax.imageio.stream.ImageInputStream
