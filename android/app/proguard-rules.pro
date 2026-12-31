# kotlinx.serialization, coroutines and OkHttp ship their own consumer rules.

# Readable crash reports.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Enum names are stored in jobs.db and active_job.json, shared with the CLI.
-keepclassmembernames enum io.github.smartm13.wabackup.engine.api.** { *; }

# Serializable models of :core:format, :core:engine and :app. The library's own rules cover most of this;
# these also keep the generated serializers whole, for the reified decodeFromString<T>() lookups.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,EnclosingMethod,Signature
-keep,includedescriptorclasses class io.github.smartm13.wabackup.**$$serializer { *; }
-keepclassmembers class io.github.smartm13.wabackup.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.smartm13.wabackup.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers @kotlinx.serialization.Serializable class io.github.smartm13.wabackup.** {
    static **$* *;
}

# Same as the rules inside the OkHttp jar: it finds this file by the name of its package.
-adaptresourcefilenames okhttp3/internal/publicsuffix/PublicSuffixDatabase.gz

# commons-compress ships no rules. Only its TAR classes are used, and they are called directly.
-keep class org.apache.commons.compress.archivers.tar.** { *; }

# Optional codecs of commons-compress.
-dontwarn org.apache.commons.compress.**
-dontwarn org.brotli.dec.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.tukaani.xz.**
-dontwarn org.objectweb.asm.**

# Optional TLS providers probed by OkHttp.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
