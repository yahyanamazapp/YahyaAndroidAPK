package com.adam.android

import android.annotation.SuppressLint
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.view.View
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

private const val COMMUNITY_URL = "https://yahyanamazapp.github.io/YahyaWeb/social.html"
private const val COMMUNITY_HOST = "yahyanamazapp.github.io"
private const val COMMUNITY_PATH = "/YahyaWeb/"

// MARK: - Сообщество (лента, репосты, сообщения, профиль)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CommunityScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingPermissionRequest by remember { mutableStateOf<PermissionRequest?>(null) }
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingPermissionRequest
        pendingPermissionRequest = null
        if (pending != null) {
            if (granted) pending.grant(pending.resources) else pending.deny()
        }
    }

    var backHandling by remember { mutableStateOf(false) }
    BackHandler {
        val view = webView
        if (view == null) {
            onClose()
            return@BackHandler
        }
        if (backHandling) return@BackHandler
        backHandling = true
        view.evaluateJavascript(
            "(function(){try{return !!(window.yahyaSocialBack && window.yahyaSocialBack());}catch(e){return false;}})()"
        ) { result ->
            backHandling = false
            if (result != "true") {
                if (view.canGoBack()) view.goBack() else onClose()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AdamBackground)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val view = WebView(ctx)
                view.setBackgroundColor(AndroidColor.parseColor("#05150F"))
                view.overScrollMode = View.OVER_SCROLL_NEVER
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                }
                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val uri = request?.url ?: return false
                        if (uri.host == COMMUNITY_HOST) {
                            val path = uri.path ?: ""
                            if (path == COMMUNITY_PATH || path == COMMUNITY_PATH + "index.html" ||
                                path == COMMUNITY_PATH.removeSuffix("/")
                            ) {
                                onClose()
                                return true
                            }
                            return false
                        }
                        if (uri.scheme == "http" || uri.scheme == "https") {
                            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                            return true
                        }
                        return false
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        loading = false
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            failed = true
                            loading = false
                        }
                    }
                }
                view.webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest?) {
                        if (request == null) return
                        val wantsAudio = request.resources?.any { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE } == true
                        if (!wantsAudio) {
                            request.deny()
                            return
                        }
                        pendingPermissionRequest?.deny()
                        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                            pendingPermissionRequest = null
                            request.grant(request.resources)
                        } else {
                            pendingPermissionRequest = request
                            try {
                                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } catch (e: Exception) {
                                pendingPermissionRequest = null
                                request.deny()
                            }
                        }
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        pendingFileCallback?.onReceiveValue(null)
                        pendingFileCallback = filePathCallback
                        val accept = fileChooserParams?.acceptTypes?.joinToString(" ") ?: ""
                        val wantsVideo = accept.contains("video", ignoreCase = true)
                        val wantsImage = accept.contains("image", ignoreCase = true)
                        val mime = if (wantsVideo && !wantsImage) "video/*" else if (wantsImage && !wantsVideo) "image/*" else "*/*"
                        return try {
                            fileLauncher.launch(mime)
                            true
                        } catch (e: Exception) {
                            pendingFileCallback = null
                            false
                        }
                    }
                }
                view.loadUrl(COMMUNITY_URL)
                webView = view
                view
            },
            update = { view ->
                webView = view
            }
        )

        if (loading && !failed) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = Gold)
            }
        }

        if (failed) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(AdamBackground)
                    .padding(28.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Сообщество недоступно",
                    color = AdamText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Проверьте интернет и попробуйте ещё раз",
                    color = AdamText.copy(alpha = 0.6f),
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(18.dp))
                Text(
                    "Повторить",
                    color = Gold,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(AdamPanel)
                        .clickable {
                            failed = false
                            loading = true
                            webView?.reload()
                        }
                        .padding(horizontal = 22.dp, vertical = 12.dp)
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "‹ Назад",
                    color = Gold,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable { onClose() }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webView?.destroy()
            webView = null
        }
    }
}
