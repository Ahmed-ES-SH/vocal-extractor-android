# Minify is off by default (see build.gradle.kts). If you turn it on, keep these:

# NewPipeExtractor runs YouTube's player JavaScript with Rhino, which uses reflection.
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
-dontwarn java.beans.**
-dontwarn javax.script.**

# NewPipeExtractor
-keep class org.schabi.newpipe.extractor.** { *; }
-dontwarn org.schabi.newpipe.extractor.**

# ONNX Runtime JNI
-keep class ai.onnxruntime.** { *; }

# jump3r (LAME) refers to javax.sound, which Android lacks; the app never calls those parts.
-dontwarn javax.sound.**
-keep class de.sciss.jump3r.** { *; }
