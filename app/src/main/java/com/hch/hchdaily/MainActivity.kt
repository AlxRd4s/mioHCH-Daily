package com.hch.hchdaily

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : ComponentActivity() {

    private companion object {
        const val STREAM_URL = "https://hch.tv/#en-vivo"
        const val MAX_RECONNECT_ATTEMPTS = 6
        const val SPINNER_TIMEOUT_MS = 20_000L
    }

    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var loadingIndicator: ProgressBar

    private val mainHandler = Handler(Looper.getMainLooper())

    private var reconnectAttempts = 0
    private var reconnectScheduled = false
    private var currentLoadFailed = false

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val reloadRunnable = Runnable {
        reconnectScheduled = false
        if (!isFinishing && !isDestroyed) {
            webView.stopLoading()
            webView.loadUrl(STREAM_URL)
        }
    }

    private val hideSpinnerRunnable = Runnable { hideLoading() }

    /**
     * Ajustes que se inyectan en la página.
     *
     * Importante: SOLO se añade una hoja de estilos propia y se pulsa el botón de
     * "Señal en vivo" del sitio. No se toca ningún `style` inline ni se reemplaza
     * el CSS del reproductor, porque el propio reproductor de hch.tv depende de
     * sus estilos y de su `IntersectionObserver` para funcionar.
     */
    private val playerSetupJs = """
        (function () {
          'use strict';

          var CSS_ID = 'hch-app-css';
          var CSS = `
            html, body {
              background: #000 !important;
              margin: 0 !important;
              padding: 0 !important;
              width: 100% !important;
              height: 100% !important;
              overflow: hidden !important;
            }
            :root {
              --alto-encabezado: 0px !important;
              --alto-chrome: 0px !important;
              --alto-barra: 0px !important;
              --alto-cinta: 0px !important;
              --alto-cinta-activa: 0px !important;
            }
            body { visibility: hidden !important; }
            [data-hueco-vivo] {
              position: fixed !important;
              top: 0 !important;
              right: 0 !important;
              bottom: 0 !important;
              left: 0 !important;
              width: 100vw !important;
              height: 100vh !important;
              max-width: none !important;
              max-height: none !important;
              aspect-ratio: auto !important;
              margin: 0 !important;
              padding: 0 !important;
              border-radius: 0 !important;
              z-index: 2147483000 !important;
              visibility: visible !important;
            }
            [data-hueco-vivo] * { visibility: visible !important; }
            [data-hueco-vivo] .reproductor {
              position: absolute !important;
              top: 0 !important;
              right: 0 !important;
              bottom: 0 !important;
              left: 0 !important;
              border-radius: 0 !important;
            }
            [data-hueco-vivo] .aviso-esquina { display: none !important; }
          `;

          function ensureCss() {
            var head = document.head || document.documentElement;
            if (!head || document.getElementById(CSS_ID)) return;
            var style = document.createElement('style');
            style.id = CSS_ID;
            style.textContent = CSS;
            head.appendChild(style);
          }

          function removeCss() {
            var el = document.getElementById(CSS_ID);
            if (el && el.parentNode) el.parentNode.removeChild(el);
          }

          // ¿El reproductor del sitio ya arrancó? (iframe de Dailymotion o video HLS)
          function playerStarted() {
            var player = document.querySelector('.reproductor[data-modo]');
            if (player && player.hasAttribute('data-sonando')) return true;
            var frame = document.querySelector('iframe[data-tv-dm]');
            if (frame && frame.getAttribute('src')) return true;
            var video = document.getElementById('video-vivo');
            if (video && video.getAttribute('src')) return true;
            return false;
          }

          // Pulsa el botón "Señal en vivo" del sitio, nunca a ciegas:
          // si ya está oculto es que el reproductor ya arrancó y no se toca.
          function pressStartButton() {
            var tapa = document.getElementById('iniciar-vivo');
            if (!tapa || tapa.hasAttribute('hidden')) return false;
            tapa.click();
            return true;
          }

          window.hchStartPlayback = pressStartButton;

          // Vigila la página hasta que el reproductor arranca (máx. 30 s).
          // Se detiene sola: no deja un timer eterno consumiendo batería.
          function startWatching() {
            if (window.__hchWatchTimer) return;

            var ticks = 0;
            var clicks = 0;

            window.__hchWatchTimer = window.setInterval(function () {
              ticks = ticks + 1;

              var hasPlayer = !!document.querySelector('[data-hueco-vivo]');

              if (hasPlayer) {
                ensureCss();
                if (clicks < 12 && !playerStarted()) {
                  if (pressStartButton()) clicks = clicks + 1;
                }
              } else {
                // Otra página del sitio (una nota, por ejemplo): no la tapamos.
                removeCss();
              }

              if (ticks >= 120 || (hasPlayer && playerStarted())) {
                window.clearInterval(window.__hchWatchTimer);
                window.__hchWatchTimer = null;
              }
            }, 250);
          }

          if (!window.__hchAppReady) {
            window.__hchAppReady = true;

            // La navegación interna del sitio (Astro) reemplaza el <body>.
            // El <style> vive en el <head> y sobrevive, pero re-aseguramos.
            document.addEventListener('astro:after-swap', function () {
              ensureCss();
              startWatching();
            });
          }

          startWatching();
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Mantener la pantalla encendida (ideal para Smart TV y smartphones)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Modo pantalla completa inmersiva ocultando barras de sistema
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF000000.toInt())
        }

        loadingIndicator = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(webView)
            addView(loadingIndicator)
        }
        setContentView(rootLayout)

        setupBackNavigation()
        configureWebView()
        loadStream()
        webView.requestFocus()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    hideFullscreenView()
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        // Cookies de terceros requeridas por reproductores incrustados (Dailymotion/HCH)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowContentAccess = true
            allowFileAccess = true

            // Clave para que el reproductor pueda arrancar solo (autoplay con audio)
            mediaPlaybackRequiresUserGesture = false

            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            textZoom = 100

            // Evitar que los anuncios abran ventanas nuevas
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false

            // Quitar el identificador "; wv" para que los reproductores web
            // no detecten el WebView y sirvan la versión completa.
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.webViewClient = object : WebViewClient() {

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                currentLoadFailed = false
                injectPlayerSetup()
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                hideLoading()
                injectPlayerSetup()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!currentLoadFailed && url?.startsWith("http") == true) {
                    // Carga buena: reiniciamos el contador de reconexión
                    reconnectAttempts = 0
                }
                injectPlayerSetup()
                hideLoading()
            }

            /**
             * Solo se decide sobre la navegación principal.
             *
             * Antes se devolvía `true` también para los iframes, lo que abortaba
             * cargas internas del reproductor de Dailymotion (y de sus anuncios)
             * y dejaba el player a medias: de ahí el "no se pudo encontrar" y el
             * estado de "pensando" indefinido.
             */
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                if (!request.isForMainFrame) return false

                val scheme = url.scheme?.lowercase() ?: return true
                if (scheme != "http" && scheme != "https") return true

                val host = url.host?.lowercase() ?: return true
                val allowed = host == "hch.tv" ||
                    host.endsWith(".hch.tv") ||
                    host.endsWith("dailymotion.com") ||
                    host.endsWith("dmcdn.net")

                return !allowed
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return

                // ERROR_UNKNOWN suele ser una carga cancelada por nosotros mismos
                // (stopLoading / nueva navegación). Reintentar ahí provocaba un
                // bucle infinito de recargas.
                if (isRetriable(error?.errorCode)) {
                    currentLoadFailed = true
                    scheduleReconnect()
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: return
                if (code >= 500 || code == 429) {
                    currentLoadFailed = true
                    scheduleReconnect()
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Continuar en caso de advertencias SSL leves en transmisiones en vivo
                handler?.proceed()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Soporte para reproductor en pantalla completa nativa HTML5 si la web lo solicita
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                rootLayout.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                webView.visibility = View.GONE
            }

            override fun onHideCustomView() {
                hideFullscreenView()
            }
        }
    }

    private fun hideFullscreenView() {
        val view = customView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.visibility = View.VISIBLE
    }

    private fun isRetriable(code: Int?): Boolean = when (code) {
        WebViewClient.ERROR_HOST_LOOKUP,
        WebViewClient.ERROR_CONNECT,
        WebViewClient.ERROR_TIMEOUT,
        WebViewClient.ERROR_IO,
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
        WebViewClient.ERROR_PROXY_AUTHENTICATION,
        WebViewClient.ERROR_REDIRECT_LOOP -> true

        else -> false
    }

    private fun loadStream() {
        reconnectScheduled = false
        currentLoadFailed = false
        mainHandler.removeCallbacks(reloadRunnable)
        showLoading()
        webView.stopLoading()
        webView.loadUrl(STREAM_URL)
    }

    /**
     * Reconexión con espera progresiva (2s, 4s, 8s, 16s, 30s...).
     * Antes se recargaba siempre a los 5 segundos y sin límite, así que un fallo
     * puntual se convertía en un bucle de recargas y la app parecía "colgada".
     */
    private fun scheduleReconnect() {
        if (reconnectScheduled) return
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            hideLoading()
            return
        }
        reconnectScheduled = true
        val delayMs = (2_000L shl reconnectAttempts.coerceAtMost(4)).coerceAtMost(30_000L)
        reconnectAttempts++
        showLoading()
        mainHandler.postDelayed(reloadRunnable, delayMs)
    }

    private fun showLoading() {
        loadingIndicator.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideSpinnerRunnable)
        mainHandler.postDelayed(hideSpinnerRunnable, SPINNER_TIMEOUT_MS)
    }

    private fun hideLoading() {
        mainHandler.removeCallbacks(hideSpinnerRunnable)
        loadingIndicator.visibility = View.GONE
    }

    private fun injectPlayerSetup() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(playerSetupJs, null)
    }

    // Control remoto / teclado Android TV: Play arranca la señal si aún no ha empezado.
    // D-pad y OK se dejan al WebView para que la navegación y el foco funcionen igual
    // que en un navegador (antes se simulaba un toque en el centro y se acababa
    // pulsando anuncios).
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                webView.evaluateJavascript(
                    "if (window.hchStartPlayback) { window.hchStartPlayback(); }",
                    null
                )
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }
}
