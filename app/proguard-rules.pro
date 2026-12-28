# Keep youtubedl-android / python integration classes (loaded from bundled python/ffmpeg/aria2c)
-keep class com.yausername.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class org.apache.commons.compress.archivers.** { *; }
-keep class org.apache.commons.compress.compressors.** { *; }
-dontwarn org.apache.commons.**
-dontwarn com.yausername.**

# Keep model classes used for JSON mapping in yt-dlp responses
-keepclassmembers class com.yausername.youtubedl_android.mapper.** {
    <fields>;
}
-keep class com.yausername.youtubedl_android.mapper.** { *; }

# Room generated classes
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep class * extends androidx.room.RoomDatabase_Impl { *; }
