# Preserve WebView JavaScript bridge class, methods, and @JavascriptInterface annotations under R8 Full Mode
-keepattributes RuntimeVisibleAnnotations
-keep class app.usealbus.android.AlbusJavascriptInterface {
    @android.webkit.JavascriptInterface <methods>;
}
