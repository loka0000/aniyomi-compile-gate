# A CloudStream extension is loaded at runtime by the class names in its own manifest, so nothing
# under CloudStream's packages may be renamed or stripped: the plugin's classes resolve against them
# by name, and a stripped one is a plugin that installs and then fails to start.
-keep class com.lagradost.** { *; }
-keep interface com.lagradost.** { *; }
-keepclassmembers class com.lagradost.** { *; }
-dontwarn com.lagradost.**
