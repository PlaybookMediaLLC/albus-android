# Preserve WebView JavaScript bridge methods against R8/ProGuard shrinking
-keepclassmembers class app.usealbus.android.AlbusJavascriptInterface {
    @android.webkit.JavascriptInterface <methods>;
}
