package com.raretango.aicompanion.avatar

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File

/** Talks to avatar.js inside the WebView. */
class AvatarController {
    internal var webView: WebView? = null
    private var ready = false
    private val pending = ArrayList<String>()

    internal fun onReady() {
        ready = true
        pending.forEach { run(it) }
        pending.clear()
    }

    private fun run(js: String) {
        val wv = webView ?: return
        if (!ready) { pending.add(js); return }
        wv.post { wv.evaluateJavascript(js, null) }
    }

    fun load(type: String, path: String) {
        val url = if (type == "builtin" || path.isBlank()) "" else "/models/$path"
        run("Avatar.load(" + JSONObject().put("type", if (url.isEmpty()) "builtin" else type).put("url", url) + ")")
    }

    fun setExpression(name: String) = run("Avatar.setExpression(" + JSONObject.quote(name) + ")")
    fun setSpeaking(on: Boolean) = run("Avatar.setSpeaking($on)")
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AvatarView(
    controller: AvatarController,
    avatarType: String,
    avatarPath: String,
    modelsDir: File,
    onEvent: (type: String, message: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val assetLoader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
                .addPathHandler("/models/", WebViewAssetLoader.InternalStoragePathHandler(ctx, modelsDir))
                .build()
            WebView(ctx).apply {
                setBackgroundColor(Color.TRANSPARENT)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        assetLoader.shouldInterceptRequest(request.url)
                }
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onEvent(json: String) {
                        val o = try { JSONObject(json) } catch (e: Exception) { return }
                        val type = o.optString("type")
                        post {
                            if (type == "ready") controller.onReady()
                            onEvent(type, o.optString("message").ifBlank { null })
                        }
                    }
                }, "AndroidAvatar")
                controller.webView = this
                loadUrl("https://appassets.androidplatform.net/assets/avatar/index.html")
            }
        },
    )
    LaunchedEffect(avatarType, avatarPath) {
        controller.load(avatarType, avatarPath)
    }
}
