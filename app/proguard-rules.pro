# Keep JS bridge methods
-keepclassmembers class com.example.twitchkeeper.TwitchJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
