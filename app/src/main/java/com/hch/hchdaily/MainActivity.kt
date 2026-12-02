package com.hch.hchdaily

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.ByteArrayInputStream

/**
 * Reproductor de la señal en vivo de HCH para Android TV.
 *
 * Estrategia de carga (de más rápida a más pesada):
 *
 *  1. PLAYER_URL: el reproductor de Dailymotion que usa hch.tv, cargado solo.
 *     Es una página mínima: no trae la portada, las noticias, AdSense ni
 *     Google Tag Manager. Arranca en segundos y gasta mucha menos RAM.
 *  2. SITE_URL: la web completa de hch.tv. Se usa como respaldo automático si
 *     el reproductor directo falla, y también se puede abrir a mano con el
 *     botón MENU del control remoto.
 *
 * En ambos casos hay vigilancia activa: si el WebView se cuelga, el proceso de
 * render muere, se cae la red o el video deja de descargar segmentos, la app se
 * recupera sola sin cerrarse. Nunca deja de reintentar mientras esté en primer
 * plano; solo espacia los intentos para no castigar la TV.
 */
class MainActivity : ComponentActivity() {

    private companion object {
        const val TAG = "HCHDaily"

        // Reproductor directo (el mismo embed que usa hch.tv). Se carga sin la
        // página completa: es la ruta rápida y ligera.
        const val PLAYER_URL =
            "https://geo.dailymotion.com/player/x1ns6i.html" +
                "?video=x81za5c&autoplay=1&ui-logo=0&ui-start-screen-info=0" +
                "&sharing-enable=0&queue-enable=0"

        // Página completa, como respaldo y para navegar el sitio con MENU.
        const val SITE_URL = "https://hch.tv/#en-vivo"
        const val REFERER = "https://hch.tv/"

        // Si el reproductor directo falla esta cantidad de veces, se pasa a la
        // web completa (que es la fuente de verdad del embed actual).
        const val MAX_PLAYER_FAILURES = 2

        // Cada cuánto se revisa el estado. Es un chequeo baratísimo.
        const val WATCHDOG_INTERVAL_MS = 15_000L

        // Tiempo de gracia desde que empieza la carga antes de juzgar el video.
        const val MEDIA_WARMUP_MS = 25_000L

        // Sin segmentos de video durante este tiempo: la señal se congeló.
        const val MEDIA_STALL_TIMEOUT_MS = 45_000L

        // Hay reproductor montado pero nunca llegó tráfico de video.
        const val NO_MEDIA_TIMEOUT_MS = 55_000L

        // El <video> propio de la página (ruta HLS directa) no avanza.
        const val VIDEO_STALL_TIMEOUT_MS = 25_000L

        // El <video> del reproductor directo dice estar reproduciendo pero su
        // currentTime no avanza.
        const val PLAYER_VIDEO_STALL_MS = 30_000L

        const val PAGE_HEALTH_GRACE_MS = 8_000L
        const val START_OVERLAY_TIMEOUT_MS = 60_000L
        const val NO_PLAYER_TIMEOUT_MS = 60_000L

        // Si la página no termina de cargar, el renderer puede estar colgado.
        const val LOAD_TIMEOUT_MS = 60_000L

        // Tras reiniciar solo el reproductor, espera antes de recargar todo.
        const val SOFT_RESTART_GRACE_MS = 30_000L

        // Freno anti-bucle: mínimo entre recuperaciones y límite por ventana.
        // Al cumplirse la ventana se vuelve a intentar, nunca se rinde.
        const val RECOVERY_MIN_INTERVAL_MS = 20_000L
        const val RECOVERY_WINDOW_MS = 5 * 60_000L
        const val MAX_AUTO_RECOVERIES = 6

        // Tras mucho tiempo en segundo plano el iframe del vivo caduca.
        const val LONG_BACKGROUND_MS = 60_000L

        const val RENDERER_CRASH_WINDOW_MS = 60_000L
        const val PLAYER_PROBE_INTERVAL_MS = 30_000L
    }

    private enum class Mode { PLAYER, SITE }

    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var loadingBox: LinearLayout
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var statusText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectivityManager: ConnectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // --- Modo de carga -------------------------------------------------------
    private var mode = Mode.PLAYER

    // --- Estado de reconexión por error de carga ----------------------------
    private var reconnectAttempts = 0
    private var reconnectScheduled = false
    private var currentLoadFailed = false
    private var loadRequestedAt = 0L
    private var loadTimeoutCount = 0
    private var playerLoadFailures = 0

    // --- Estado de la vigilancia --------------------------------------------
    @Volatile
    private var mediaSeen = false

    @Volatile
    private var lastMediaRequestAt = 0L

    @Volatile
    private var mediaInterceptLogCount = 0

    private var lastMediaAckAt = 0L
    private var lastProbeAt = 0L
    private var pageLoadStartedAt = 0L
    private var pageLoadedAt = 0L
    private var pageStarted = false

    private var lastVideoTime = -1.0
    private var lastVideoProgressAt = 0L
    private var hasPlayablePlayer = false

    // Última vez que el DOM confirmó que hay un video reproduciéndose y
    // avanzando. Es la señal más fiable: el tráfico de red puede escaparse del
    // interceptor (MSE, caché, etc.) y provocar recargas falsas.
    private var lastPlaybackConfirmedAt = 0L
    private var lastPlayerProbeTime = -1.0
    private var lastPlayerProbeProgressAt = 0L

    private var watchdogActive = false
    private var pageVisible = false
    private var pendingHardReload = false

    private var recoveryCount = 0
    private var lastRecoveryAt = 0L
    private var playerStallRecoveries = 0
    private var lastPlayerStallAt = 0L

    private var pausedAt = 0L

    // --- Estado del proceso de WebView --------------------------------------
    private var rendererCrashes = 0
    private var lastRendererCrashAt = 0L
    private var recreatingWebView = false

    @Volatile
    private var networkLost = false

    // --- Pantalla completa HTML5 --------------------------------------------
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var errorOverlayVisible = false

    private val isDebuggable: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        if (!canLoad()) return@Runnable
        if (mode == Mode.PLAYER && playerLoadFailures >= MAX_PLAYER_FAILURES) {
            switchToSite("el reproductor directo no cargó")
            return@Runnable
        }
        Log.i(TAG, "Reintentando carga (intento ${reconnectAttempts})")
        loadPage()
    }

    /**
     * Si se reinició el reproductor (iframe) y en 30 s no vuelve el tráfico de
     * video, se recarga la página completa. Red de seguridad para cuando el
     * iframe queda congelado pero la página principal sigue viva.
     */
    private val hardReloadRunnable = Runnable {
        if (!pendingHardReload) return@Runnable
        pendingHardReload = false
        if (!canLoad() || !pageVisible) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (now - lastMediaRequestAt > MEDIA_STALL_TIMEOUT_MS / 2) {
            Log.w(TAG, "El reproductor no volvió tras el reinicio suave; recarga completa")
            fullReload()
        }
    }

    /**
     * Corazón de la vigilancia. Se ejecuta cada 15 s mientras la app está en
     * primer plano. Solo lee contadores y, de vez en cuando, pide un estado
     * pequeño a la página. No hace polling de red ni descargas.
     */
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!watchdogActive) return
            if (isAlive()) {
                val now = SystemClock.elapsedRealtime()
                if (checkLoadWatchdog(now)) {
                    // Se recreó/reprogramó la carga; el siguiente ciclo reevalúa.
                } else {
                    checkMediaTraffic(now)
                    checkPageHealth(now)
                }
            }
            if (watchdogActive) {
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /**
     * Ajustes que se inyectan en la web completa.
     *
     * Importante: SOLO se añade una hoja de estilos propia y se pulsa el botón
     * de "Señal en vivo" del sitio. No se toca ningún `style` inline ni se
     * reemplaza el CSS del reproductor, porque el propio reproductor de hch.tv
     * depende de sus estilos y de su `IntersectionObserver` para funcionar.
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
            [data-hueco-vivo] :is(.barra, .acciones, .aviso-esquina, .pantalla-radio, .tapa, .estado) {
              display: none !important;
            }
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
          // Se detiene sola: no deja un timer eterno consumiendo CPU.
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

    /**
     * Sonda pequeñísima que solo devuelve una cadena corta con el estado del
     * reproductor de la web completa. No descarga nada ni recorre el DOM.
     */
    private val healthProbeJs = """
        (function () {
          try {
            var start = document.getElementById('iniciar-vivo');
            var startVisible = (start && !start.hasAttribute('hidden')) ? 1 : 0;

            // Si la tapa "Señal en vivo" reapareció, intentamos arrancar otra vez.
            if (startVisible && window.hchStartPlayback) {
              try { window.hchStartPlayback(); } catch (e) {}
            }

            var video = document.getElementById('video-vivo');
            if (video && video.getAttribute('src')) {
              return 'v|' + (video.paused ? 1 : 0) +
                     '|' + (video.ended ? 1 : 0) +
                     '|' + (video.readyState || 0) +
                     '|' + (Math.round((video.currentTime || 0) * 10) / 10);
            }

            var frame = document.querySelector('iframe[data-tv-dm]');
            if (frame && frame.getAttribute('src')) return 'f|' + startVisible;

            var player = document.querySelector('.reproductor[data-modo]');
            if (player) return 'p|' + startVisible;

            return 'n|' + startVisible;
          } catch (e) {
            return 'e|0';
          }
        })();
    """.trimIndent()

    /**
     * Reinicio ligero de la web completa: recarga solo el iframe o el <video>,
     * sin recargar toda la página ni volver a descargar el sitio.
     */
    private val softRestartJs = """
        (function () {
          try {
            var frame = document.querySelector('iframe[data-tv-dm]');
            if (frame) {
              var src = frame.getAttribute('src');
              if (src) {
                frame.setAttribute('src', src);
                return 'true';
              }
            }

            var video = document.getElementById('video-vivo');
            if (video && video.getAttribute('src')) {
              video.load();
              var p = video.play();
              if (p && p.catch) p.catch(function () {});
              return 'true';
            }

            if (window.hchStartPlayback && window.hchStartPlayback()) return 'true';
            return 'false';
          } catch (e) {
            return 'false';
          }
        })();
    """.trimIndent()

    /**
     * Ayuda para el reproductor directo de Dailymotion: si el `<video>` quedó
     * pausado (autoplay bloqueado, cambio de fuente, vuelta de publicidad), lo
     * empuja a reproducir. No pulsa botones a ciegas para no tocar anuncios.
     */
    private val playerAssistJs = """
        (function () {
          try {
            window.__hchTryPlay = function () {
              try {
                var videos = document.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  if (v && v.paused && !v.ended) {
                    var p = v.play();
                    if (p && p.catch) p.catch(function () {});
                  }
                }
              } catch (e) {}
            };

            window.__hchTryPlay();

            if (!window.__hchAssistTimer) {
              var ticks = 0;
              window.__hchAssistTimer = window.setInterval(function () {
                ticks = ticks + 1;
                if (window.__hchTryPlay) window.__hchTryPlay();
                if (ticks >= 20) {
                  window.clearInterval(window.__hchAssistTimer);
                  window.__hchAssistTimer = null;
                }
              }, 2000);
            }
          } catch (e) {}
        })();
    """.trimIndent()

    private val playerHealthProbeJs = """
        (function () {
          try {
            var videos = document.querySelectorAll('video');
            if (!videos.length) return 'none';

            var playing = null;
            for (var i = 0; i < videos.length; i++) {
              var v = videos[i];
              if (v.ended) return 'ended';
              if (!v.paused && (!playing || v.currentTime > playing.currentTime)) {
                playing = v;
              }
            }

            if (!playing) return 'paused';
            return 'playing|' + playing.currentTime + '|' + (playing.readyState || 0);
          } catch (e) {
            return 'error';
          }
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Mantener la pantalla encendida (Smart TV y teléfonos).
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()

        buildUi()
        setContentView(rootLayout)

        setupBackNavigation()
        registerConnectivity()

        pageVisible = true
        startWatchdog()

        // La creación del WebView es lo más caro del arranque (varios segundos
        // en esta TV). La dejamos para el siguiente frame para que la pantalla
        // pinte ya el fondo negro con el indicador en vez de quedarse congelada.
        showLoading(if (mode == Mode.PLAYER) "Cargando HCH…" else "Cargando sitio…")
        rootLayout.post { initializeWebView() }
    }

    private fun initializeWebView() {
        if (!isAlive() || ::webView.isInitialized) return
        // Permite inspeccionar el WebView con chrome://inspect en builds de
        // depuración. En release no se activa.
        WebView.setWebContentsDebuggingEnabled(isDebuggable)
        createWebView()
        rootLayout.addView(webView, 0)
        configureWebView()
        webView.requestFocus()
        loadPage()
    }

    private fun buildUi() {
        loadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
        }

        statusText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 2f, 0xFF000000.toInt())
            visibility = View.GONE
        }

        loadingBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            setBackgroundColor(0x55000000)
            isClickable = false
            addView(
                loadingSpinner,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.CENTER_HORIZONTAL }
            )
            addView(
                statusText,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = 18
                }
            )
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(
                loadingBox,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
        }
    }

    private fun applyFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun createWebView() {
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF000000.toInt())
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    hideFullscreenView()
                    return
                }
                // En modo reproductor, Atrás sale de la app: no navegamos dentro
                // del embed (podría terminar en una página de Dailymotion).
                if (mode == Mode.SITE && ::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    // ---------------------------------------------------------------------
    // Configuración del WebView
    // ---------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        // Cookies de terceros requeridas por reproductores incrustados (Dailymotion/HCH).
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            allowContentAccess = false
            allowFileAccess = false

            // Clave para que el reproductor arranque solo (autoplay con audio).
            mediaPlaybackRequiresUserGesture = false

            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            textZoom = 100

            // Un reproductor a pantalla completa no necesita estas cosas y
            // ahorran memoria/CPU en TVs modestas.
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setGeolocationEnabled(false)
            setNeedInitialFocus(false)

            // Evitar que los anuncios abran ventanas nuevas.
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false

            // Quitar el identificador "; wv" para que los reproductores web
            // no detecten el WebView y sirvan la versión completa.
            userAgentString = userAgentString.replace("; wv", "")
        }

        // En Android 8+ mantenemos el renderer del WebView con prioridad alta
        // mientras el reproductor está visible. En TVs de poca RAM esto evita
        // que el sistema mate el proceso del WebView y deje el video congelado.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        webView.webViewClient = object : WebViewClient() {

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                currentLoadFailed = false
                resetMediaTracking(markLoadStart = true)
                pageStarted = true
                if (mode == Mode.SITE) {
                    injectPlayerSetup()
                } else {
                    injectPlayerAssist()
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (!currentLoadFailed) hideLoading()
                if (mode == Mode.SITE) {
                    injectPlayerSetup()
                } else {
                    injectPlayerAssist()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val now = SystemClock.elapsedRealtime()
                pageLoadedAt = now

                if (!currentLoadFailed && isTrackedUrl(url)) {
                    // Carga buena: reiniciamos el contador de reconexión.
                    reconnectAttempts = 0
                    loadTimeoutCount = 0
                    if (now - lastRendererCrashAt > RENDERER_CRASH_WINDOW_MS) {
                        rendererCrashes = 0
                    }
                    hideLoading()
                    if (mode == Mode.SITE) {
                        injectPlayerSetup()
                    } else {
                        injectPlayerAssist()
                    }
                } else if (currentLoadFailed) {
                    showLoading("Reconectando…", isError = reconnectAttempts > 1)
                }
            }

            /**
             * Solo se decide sobre la navegación principal.
             *
             * Devolver `true` también para los iframes abortaba cargas internas
             * del reproductor de Dailymotion (y de sus anuncios) y dejaba el
             * player a medias.
             */
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                if (!request.isForMainFrame) return false

                val scheme = url.scheme?.lowercase() ?: return true
                if (scheme != "http" && scheme != "https") return true

                val host = url.host?.lowercase() ?: return true

                if (mode == Mode.PLAYER) {
                    // El embed no debe salir de su propia página: un clic en un
                    // anuncio no puede llevarse la TV a otro sitio.
                    return host != "geo.dailymotion.com" && !host.endsWith(".dmcdn.net")
                }

                val allowed = host == "hch.tv" ||
                    host.endsWith(".hch.tv") ||
                    host.endsWith("dailymotion.com") ||
                    host.endsWith("dmcdn.net")

                return !allowed
            }

            /**
             * Se ejecuta en un hilo de red por cada recurso. El coste es mínimo
             * (una comparación de texto) y es la ÚNICA forma fiable de saber si
             * el reproductor sigue descargando segmentos de video, porque su
             * contenido es de otro dominio y no se puede leer por JS.
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return null

                if (isMediaUrl(url)) {
                    lastMediaRequestAt = SystemClock.elapsedRealtime()
                    mediaSeen = true
                    if (isDebuggable) {
                        mediaInterceptLogCount++
                        if (mediaInterceptLogCount <= 3 || mediaInterceptLogCount % 25 == 0) {
                            Log.d(
                                TAG,
                                "media #$mediaInterceptLogCount ${url.host}${url.path?.take(50)}"
                            )
                        }
                    }
                }

                // Solo analítica, nunca anuncios: quitamos el medidor de Google
                // para ahorrar CPU/red, pero no tocamos la publicidad del canal.
                if (isBlockedAnalytics(url)) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                return null
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return

                // ERROR_UNKNOWN suele ser una carga cancelada por nosotros
                // mismos (stopLoading / nueva navegación). Contarla como fallo
                // podía cambiar de modo sin motivo.
                val code = error?.errorCode
                if (code == WebViewClient.ERROR_UNKNOWN) return
                if (!isRetriable(code)) {
                    if (mode == Mode.PLAYER) {
                        playerLoadFailures++
                        handlePlayerFailure("error no recuperable $code")
                    }
                    return
                }

                currentLoadFailed = true
                // Un fallo de red no significa que el reproductor directo esté
                // roto: es la conexión. Reintentamos sin cambiar de modo ni
                // gastar el margen de fallos del embed.
                scheduleReconnect("error de red $code")
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: return
                if (code >= 400) {
                    currentLoadFailed = true
                    if (mode == Mode.PLAYER) {
                        playerLoadFailures++
                        if (playerLoadFailures >= MAX_PLAYER_FAILURES) {
                            switchToSite("HTTP $code")
                            return
                        }
                    }
                    scheduleReconnect("HTTP $code")
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                // Algunas TVs viejas tienen el almacén de certificados
                // desactualizado. Solo toleramos los dominios del canal y su
                // reproductor; para cualquier otro, se cancela.
                val host = try {
                    Uri.parse(error?.url ?: "").host?.lowercase()
                } catch (_: Throwable) {
                    null
                }
                if (host != null && isKnownHost(host)) {
                    handler?.proceed()
                } else {
                    handler?.cancel()
                }
            }

            /**
             * El proceso del WebView murió (típico en TVs de poca RAM cuando el
             * sistema necesita memoria). Sin esto, la app queda congelada y hay
             * que forzar el cierre. Aquí lo recreamos y retomamos la señal solos.
             */
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                Log.w(TAG, "El proceso del WebView murió; recreando reproductor")
                if (view === webView) {
                    mainHandler.post { recreateWebView() }
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Soporte para reproductor en pantalla completa nativa HTML5.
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
                loadingBox.visibility = View.GONE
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
        webView.requestFocus()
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

    // ---------------------------------------------------------------------
    // Carga, reintentos y cambio de modo
    // ---------------------------------------------------------------------

    private fun canLoad(): Boolean = isAlive() && ::webView.isInitialized

    private fun isAlive(): Boolean = !isFinishing && !isDestroyed

    private fun currentUrl(): String = if (mode == Mode.PLAYER) PLAYER_URL else SITE_URL

    private fun loadPage() {
        if (!canLoad()) return
        reconnectScheduled = false
        currentLoadFailed = false
        loadRequestedAt = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(reconnectRunnable)
        resetMediaTracking(markLoadStart = true)
        showLoading(if (mode == Mode.PLAYER) "Cargando HCH…" else "Cargando sitio…")

        try {
            webView.stopLoading()
            if (mode == Mode.PLAYER) {
                webView.loadUrl(currentUrl(), mapOf("Referer" to REFERER))
            } else {
                webView.loadUrl(currentUrl())
            }
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo cargar la señal", t)
            recreateWebView()
        }
    }

    /**
     * Reconexión con espera progresiva (2 s, 4 s, 8 s, 16 s, 30 s...).
     *
     * Nunca se rinde: si se agotan los intentos rápidos sigue reintentando
     * cada 30 s mientras la app esté visible. Antes, tras 6 fallos la app se
     * quedaba en negro para siempre.
     */
    private fun scheduleReconnect(reason: String) {
        if (reconnectScheduled || !canLoad() || !pageVisible) return
        reconnectScheduled = true
        val delayMs = (2_000L shl reconnectAttempts.coerceAtMost(4)).coerceAtMost(30_000L)
        reconnectAttempts++
        Log.w(TAG, "Reconexión en ${delayMs}ms ($reason, intento $reconnectAttempts)")
        showLoading("Sin conexión. Reintentando…", isError = reconnectAttempts > 2)
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun handlePlayerFailure(reason: String) {
        if (mode == Mode.PLAYER && playerLoadFailures >= MAX_PLAYER_FAILURES) {
            switchToSite(reason)
        } else {
            scheduleReconnect(reason)
        }
    }

    private fun retryNow() {
        resetCounters()
        loadPage()
    }

    private fun resetCounters() {
        reconnectAttempts = 0
        playerLoadFailures = 0
        playerStallRecoveries = 0
        lastPlayerStallAt = 0L
        loadTimeoutCount = 0
        recoveryCount = 0
        lastRecoveryAt = 0L
    }

    private fun switchToSite(reason: String) {
        if (mode == Mode.SITE || !isAlive()) return
        Log.w(TAG, "Cambiando a la web completa: $reason")
        mode = Mode.SITE
        resetCounters()
        mainHandler.removeCallbacks(reconnectRunnable)
        reconnectScheduled = false
        loadPage()
        Toast.makeText(this, "Reproductor directo no disponible. Usando la web.", Toast.LENGTH_SHORT)
            .show()
    }

    private fun toggleMode() {
        if (!isAlive()) return
        mode = if (mode == Mode.PLAYER) Mode.SITE else Mode.PLAYER
        resetCounters()
        mainHandler.removeCallbacks(reconnectRunnable)
        reconnectScheduled = false
        loadPage()
        Toast.makeText(
            this,
            if (mode == Mode.PLAYER) "Modo reproductor" else "Modo sitio web",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Recarga completa de la página. Se usa solo cuando el reinicio ligero del
     * reproductor no bastó o cuando no hay reproductor que reiniciar.
     */
    private fun fullReload() {
        if (!canLoad()) return
        Log.i(TAG, "Recarga completa de la señal")
        pendingHardReload = false
        mainHandler.removeCallbacks(hardReloadRunnable)
        resetMediaTracking(markLoadStart = true)
        loadPage()
    }

    // ---------------------------------------------------------------------
    // Vigilancia del stream
    // ---------------------------------------------------------------------

    private fun startWatchdog() {
        if (watchdogActive) return
        watchdogActive = true
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun stopWatchdog() {
        watchdogActive = false
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.removeCallbacks(hardReloadRunnable)
        pendingHardReload = false
    }

    private fun resetMediaTracking(markLoadStart: Boolean) {
        mediaSeen = false
        lastMediaRequestAt = 0L
        lastMediaAckAt = 0L
        lastVideoTime = -1.0
        lastVideoProgressAt = 0L
        lastPlaybackConfirmedAt = 0L
        lastPlayerProbeTime = -1.0
        lastPlayerProbeProgressAt = 0L
        lastProbeAt = 0L
        if (markLoadStart) {
            pageLoadStartedAt = SystemClock.elapsedRealtime()
        }
        pageLoadedAt = 0L
        pageStarted = false
        hasPlayablePlayer = false
        pendingHardReload = false
        mainHandler.removeCallbacks(hardReloadRunnable)
    }

    private fun isMediaUrl(url: Uri): Boolean {
        val path = url.path?.lowercase() ?: return false

        if (path.endsWith(".m3u8") ||
            path.endsWith(".m3u") ||
            path.endsWith(".ts") ||
            path.endsWith(".m4s") ||
            path.endsWith(".mpd") ||
            path.endsWith(".mp4") ||
            path.endsWith(".aac") ||
            path.endsWith(".cmfv") ||
            path.endsWith(".cmfa")
        ) {
            return true
        }

        // Dailymotion sirve algunos segmentos en URLs sin extensión desde su
        // CDN. Los aceptamos, pero descartando imágenes, fuentes y scripts.
        val host = url.host?.lowercase() ?: return false
        if (!host.endsWith("dmcdn.net")) return false
        val looksLikeStatic = path.endsWith(".jpg") ||
            path.endsWith(".jpeg") ||
            path.endsWith(".png") ||
            path.endsWith(".webp") ||
            path.endsWith(".gif") ||
            path.endsWith(".svg") ||
            path.endsWith(".css") ||
            path.endsWith(".js") ||
            path.endsWith(".woff") ||
            path.endsWith(".woff2") ||
            path.endsWith(".json")
        return !looksLikeStatic
    }

    private fun isBlockedAnalytics(url: Uri): Boolean {
        val host = url.host?.lowercase() ?: return false
        return host == "googletagmanager.com" ||
            host.endsWith(".googletagmanager.com") ||
            host == "google-analytics.com" ||
            host.endsWith(".google-analytics.com")
    }

    private fun isKnownHost(host: String): Boolean {
        return host == "hch.tv" ||
            host.endsWith(".hch.tv") ||
            host.endsWith("dailymotion.com") ||
            host.endsWith("dmcdn.net")
    }

    private fun isTrackedUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val host = Uri.parse(url).host?.lowercase() ?: return false
            isKnownHost(host)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isTrackedPage(): Boolean {
        if (!::webView.isInitialized) return false
        val current = try {
            webView.url
        } catch (_: Throwable) {
            null
        }
        if (current == null) return mode == Mode.PLAYER
        return isTrackedUrl(current)
    }

    /** Solo vigilamos el reproductor de la web completa cuando estamos en el vivo. */
    private fun isSiteLivePage(): Boolean {
        if (!::webView.isInitialized) return false
        val current = try {
            webView.url
        } catch (_: Throwable) {
            null
        } ?: return false

        return try {
            val uri = Uri.parse(current)
            val host = uri.host ?: return false
            val isHch = host.equals("hch.tv", ignoreCase = true) ||
                host.endsWith(".hch.tv", ignoreCase = true)
            if (!isHch) return false
            val path = uri.path ?: return true
            path.isEmpty() || path == "/"
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Si la página nunca termina de cargar, normalmente es que el proceso del
     * WebView se quedó colgado por falta de memoria (o el renderer murió sin
     * avisar). Recrearlo es la única salida sin cerrar la app.
     *
     * @return true si se recreó/reprogramó la carga y hay que saltar el ciclo.
     */
    private fun checkLoadWatchdog(now: Long): Boolean {
        if (!pageVisible || !isAlive()) return false
        if (reconnectScheduled) return false
        if (pageLoadedAt != 0L) return false

        val started = maxOf(pageLoadStartedAt, loadRequestedAt)
        if (started == 0L) return false
        if (now - started < LOAD_TIMEOUT_MS) return false
        if (!isTrackedPage()) return false

        // Si ya hay video descargándose, la página está viva aunque algún
        // recurso secundario impida que llegue onPageFinished.
        if (mediaSeen && now - lastMediaRequestAt < MEDIA_STALL_TIMEOUT_MS) {
            hideLoading()
            return false
        }

        Log.w(
            TAG,
            "La carga no terminó en ${LOAD_TIMEOUT_MS / 1000}s " +
                "(pageStarted=$pageStarted, mediaSeen=$mediaSeen)"
        )

        if (networkLost) {
            scheduleReconnect("sin red")
            return true
        }

        if (!pageStarted) {
            loadTimeoutCount++
            if (loadTimeoutCount >= 3) {
                recreateWebView()
            } else {
                scheduleReconnect("la página no respondió")
            }
            return true
        }

        if (mode == Mode.PLAYER) {
            playerLoadFailures++
            loadTimeoutCount++
            if (playerLoadFailures >= MAX_PLAYER_FAILURES) {
                switchToSite("el reproductor directo no cargó")
                return true
            }
            fullReload()
            return true
        }

        loadTimeoutCount++
        if (loadTimeoutCount >= 2) {
            recreateWebView()
        } else {
            fullReload()
        }
        return true
    }

    /**
     * Detecta que dejaron de llegar segmentos de video. Funciona igual para el
     * reproductor directo y para el iframe de la web, porque mira el tráfico
     * real de red, no el DOM.
     */
    private fun checkMediaTraffic(now: Long) {
        if (!isTrackedPage()) return
        if (pageLoadStartedAt == 0L) return

        val lastRequest = lastMediaRequestAt
        if (mediaSeen && lastRequest > lastMediaAckAt) {
            lastMediaAckAt = lastRequest
            playerLoadFailures = 0
            loadTimeoutCount = 0
            errorOverlayVisible = false
            hideLoading()

            // Si lleva mucho reproduciendo sin problemas, liberamos el freno
            // anti-bucle para que una caída futura se pueda recuperar.
            if (lastRecoveryAt != 0L && now - lastRecoveryAt > 2 * 60_000L) {
                recoveryCount = 0
            }

            if (pendingHardReload) {
                pendingHardReload = false
                mainHandler.removeCallbacks(hardReloadRunnable)
            }
            return
        }

        if (!mediaSeen) {
            // Si la página ni siquiera empezó, es un problema de red/carga y lo
            // maneja checkLoadWatchdog; no gastamos el margen del reproductor.
            if (!pageStarted) return
            // El DOM ya confirmó que hay video reproduciéndose: el interceptor
            // simplemente no vio esas peticiones. No recargamos nada.
            if (now - lastPlaybackConfirmedAt < NO_MEDIA_TIMEOUT_MS) return
            if (now - pageLoadStartedAt > NO_MEDIA_TIMEOUT_MS) {
                if (mode == Mode.PLAYER) {
                    playerLoadFailures++
                    if (playerLoadFailures >= MAX_PLAYER_FAILURES) {
                        switchToSite("el reproductor no descarga video")
                    } else {
                        fullReload()
                    }
                } else if (hasPlayablePlayer) {
                    autoRecover("el reproductor no descarga video")
                } else {
                    fullReload()
                }
            }
            return
        }

        if (now - pageLoadStartedAt < MEDIA_WARMUP_MS) return

        // El tráfico de video puede no pasar por el interceptor (MSE). Si el
        // DOM confirma reproducción, esa señal manda sobre la red.
        val lastSeen = maxOf(lastRequest, lastPlaybackConfirmedAt)
        if (now - lastSeen > MEDIA_STALL_TIMEOUT_MS) {
            autoRecover("sin tráfico de video")
        }
    }

    private fun checkPageHealth(now: Long) {
        if (mode == Mode.PLAYER) {
            if (now - lastProbeAt < PLAYER_PROBE_INTERVAL_MS) return
            lastProbeAt = now
            evaluateJavascriptSafe(playerHealthProbeJs) { raw ->
                handlePlayerProbe(raw, SystemClock.elapsedRealtime())
            }
            return
        }

        if (!isSiteLivePage()) return
        if (pageLoadedAt == 0L) return
        if (now - pageLoadedAt < PAGE_HEALTH_GRACE_MS) return
        if (now - lastProbeAt < WATCHDOG_INTERVAL_MS - 1_000L) return

        lastProbeAt = now
        evaluateJavascriptSafe(healthProbeJs) { raw -> handleHealthProbe(raw) }
    }

    /**
     * Estado del reproductor directo. Aquí sí se puede leer el `<video>` (es
     * la propia página que cargamos), así que esta es la vigilancia principal
     * y la de red queda como respaldo.
     */
    private fun handlePlayerProbe(raw: String?, now: Long) {
        val value = raw?.trim()?.trim('"') ?: return
        if (value.length < 2) return

        val parts = value.split('|')
        when (parts.firstOrNull()) {
            "ended" -> autoRecover("el video terminó")
            "paused" -> injectPlayerAssist()

            "playing" -> {
                lastPlaybackConfirmedAt = now
                val time = parts.getOrNull(1)?.toDoubleOrNull() ?: return
                val ready = parts.getOrNull(2)?.toIntOrNull() ?: 0

                if (ready < 2) return

                if (lastPlayerProbeTime < 0.0 || kotlin.math.abs(time - lastPlayerProbeTime) > 0.05) {
                    lastPlayerProbeTime = time
                    lastPlayerProbeProgressAt = now
                } else if (lastPlayerProbeProgressAt == 0L) {
                    lastPlayerProbeProgressAt = now
                } else if (now - lastPlayerProbeProgressAt > PLAYER_VIDEO_STALL_MS) {
                    autoRecover("el video no avanza")
                }
            }
        }
    }

    private fun handleHealthProbe(raw: String?) {
        if (raw.isNullOrBlank()) return
        val value = raw.trim().trim('"')
        if (value.length < 2) return

        val now = SystemClock.elapsedRealtime()
        val parts = value.split('|')

        when (parts.firstOrNull()) {
            "v" -> {
                hasPlayablePlayer = true
                val paused = parts.getOrNull(1) == "1"
                val ended = parts.getOrNull(2) == "1"
                val ready = parts.getOrNull(3)?.toIntOrNull() ?: 0
                val time = parts.getOrNull(4)?.toDoubleOrNull() ?: 0.0

                if (ended) {
                    autoRecover("el video terminó")
                    return
                }

                if (!paused && ready >= 2) {
                    lastPlaybackConfirmedAt = now
                    if (time > lastVideoTime + 0.05) {
                        lastVideoTime = time
                        lastVideoProgressAt = now
                    } else {
                        if (lastVideoProgressAt == 0L) {
                            lastVideoProgressAt = now
                        } else if (now - lastVideoProgressAt > VIDEO_STALL_TIMEOUT_MS) {
                            autoRecover("el video no avanza")
                        }
                    }
                }
            }

            "f" -> {
                hasPlayablePlayer = true
                val startVisible = parts.getOrNull(1) == "1"
                if (startVisible && now - pageLoadStartedAt > START_OVERLAY_TIMEOUT_MS) {
                    autoRecover("el reproductor no inició")
                }
            }

            "n", "p" -> {
                hasPlayablePlayer = false
                if (now - pageLoadStartedAt > NO_PLAYER_TIMEOUT_MS) {
                    autoRecover("el reproductor desapareció")
                }
            }
        }
    }

    /**
     * Recuperación automática, sin salir de la app.
     *
     * En el reproductor directo se recarga el embed. En la web completa se
     * intenta primero reiniciar SOLO el iframe/video (barato) y, si en 30 s no
     * vuelve el tráfico, se recarga la página.
     *
     * Tiene freno anti-bucle, pero no se rinde para siempre: al cumplirse la
     * ventana de 5 minutos vuelve a intentar.
     */
    private fun autoRecover(reason: String) {
        if (!canLoad() || !pageVisible) return
        if (!isTrackedPage() || currentLoadFailed) return
        if (pendingHardReload) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAt < RECOVERY_MIN_INTERVAL_MS) return

        if (lastRecoveryAt != 0L && now - lastRecoveryAt > RECOVERY_WINDOW_MS) {
            recoveryCount = 0
        }
        if (recoveryCount >= MAX_AUTO_RECOVERIES) return

        recoveryCount++
        lastRecoveryAt = now
        Log.w(TAG, "Recuperación automática ($recoveryCount/$MAX_AUTO_RECOVERIES): $reason")

        if (mode == Mode.PLAYER) {
            if (now - lastPlayerStallAt > RECOVERY_WINDOW_MS) {
                playerStallRecoveries = 0
            }
            playerStallRecoveries++
            lastPlayerStallAt = now
            if (playerStallRecoveries >= 3) {
                switchToSite("el reproductor directo se congela repetidamente")
                return
            }
            fullReload()
            return
        }

        if (hasPlayablePlayer) {
            // Intento ligero y silencioso.
            evaluateJavascriptSafe(softRestartJs, null)
            pendingHardReload = true
            mainHandler.removeCallbacks(hardReloadRunnable)
            mainHandler.postDelayed(hardReloadRunnable, SOFT_RESTART_GRACE_MS)
        } else {
            fullReload()
        }
    }

    private fun evaluateJavascriptSafe(script: String, callback: ((String?) -> Unit)?) {
        if (!::webView.isInitialized) return
        try {
            webView.evaluateJavascript(script) { value -> callback?.invoke(value) }
        } catch (t: Throwable) {
            Log.w(TAG, "evaluateJavascript falló", t)
        }
    }

    private fun showLoading(message: String, isError: Boolean = false) {
        errorOverlayVisible = isError
        loadingSpinner.visibility = View.VISIBLE
        statusText.text = if (isError) "$message\n\nPulsa OK para reintentar ahora." else message
        statusText.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        loadingBox.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        loadingBox.visibility = View.GONE
        errorOverlayVisible = false
    }

    private fun injectPlayerSetup() {
        if (mode != Mode.SITE) return
        evaluateJavascriptSafe(playerSetupJs, null)
    }

    private fun injectPlayerAssist() {
        if (mode != Mode.PLAYER) return
        evaluateJavascriptSafe(playerAssistJs, null)
    }

    // ---------------------------------------------------------------------
    // Red
    // ---------------------------------------------------------------------

    private fun registerConnectivity() {
        if (networkCallback != null) return
        try {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    networkLost = true
                    mainHandler.post {
                        if (pageVisible && isAlive()) {
                            Log.w(TAG, "Red perdida")
                        }
                    }
                }

                override fun onUnavailable() {
                    networkLost = true
                }

                override fun onAvailable(network: Network) {
                    val wasLost = networkLost
                    networkLost = false
                    if (!wasLost) return
                    mainHandler.postDelayed({
                        if (pageVisible && isAlive()) {
                            Log.i(TAG, "Red restablecida; recargando la señal")
                            resetCounters()
                            loadPage()
                        }
                    }, 1_200L)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connectivityManager.registerDefaultNetworkCallback(callback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                connectivityManager.registerNetworkCallback(request, callback)
            }
            networkCallback = callback
        } catch (t: Throwable) {
            Log.w(TAG, "No se pudo vigilar la red", t)
        }
    }

    private fun unregisterConnectivity() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------------
    // Recreación del WebView tras la muerte del renderer
    // ---------------------------------------------------------------------

    private fun recreateWebView() {
        if (recreatingWebView || !isAlive()) return
        recreatingWebView = true

        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastRendererCrashAt > RENDERER_CRASH_WINDOW_MS) {
                rendererCrashes = 0
            }
            lastRendererCrashAt = now
            rendererCrashes++
            val delay = (1_000L shl (rendererCrashes - 1).coerceAtMost(4))
                .coerceAtMost(30_000L)

            stopWatchdog()
            mainHandler.removeCallbacks(reconnectRunnable)
            reconnectScheduled = false
            pendingHardReload = false

            try {
                (webView.parent as? ViewGroup)?.removeView(webView)
            } catch (_: Throwable) {
            }
            try {
                webView.stopLoading()
                webView.destroy()
            } catch (_: Throwable) {
            }

            createWebView()
            rootLayout.addView(webView, 0)
            configureWebView()
            webView.requestFocus()

            resetMediaTracking(markLoadStart = true)
            showLoading("Reconectando…")

            val newView = webView
            mainHandler.postDelayed({
                if (isAlive() && webView === newView && pageVisible) {
                    loadPage()
                }
            }, delay)

            if (pageVisible) startWatchdog()
            Log.i(TAG, "WebView recreado (intento $rendererCrashes, espera ${delay}ms)")
        } finally {
            recreatingWebView = false
        }
    }

    // ---------------------------------------------------------------------
    // Ciclo de vida y teclas del control remoto
    // ---------------------------------------------------------------------

    /**
     * Intercepta las teclas antes que el WebView. Así OK puede recuperar la
     * señal cuando la capa de error está visible, y MENU alterna entre el
     * reproductor directo y la web completa.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    val js = if (mode == Mode.SITE) {
                        "if (window.hchStartPlayback) { window.hchStartPlayback(); }"
                    } else {
                        "if (window.__hchTryPlay) { window.__hchTryPlay(); }"
                    }
                    evaluateJavascriptSafe(js, null)
                    return true
                }

                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_INFO -> {
                    toggleMode()
                    return true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (errorOverlayVisible) {
                        retryNow()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    override fun onPause() {
        super.onPause()
        pageVisible = false
        pausedAt = SystemClock.elapsedRealtime()
        stopWatchdog()

        // En segundo plano el video no se ve: bajamos la prioridad del WebView
        // para que el sistema pueda recuperar RAM en TVs con poca memoria.
        if (::webView.isInitialized) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
            }
            webView.onPause()
        }
    }

    override fun onResume() {
        super.onResume()
        pageVisible = true

        if (::webView.isInitialized) {
            webView.onResume()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }

        applyFullscreen()

        val away = if (pausedAt == 0L) 0L else SystemClock.elapsedRealtime() - pausedAt
        if (away > LONG_BACKGROUND_MS || networkLost) {
            // El vivo no sobrevive bien a un segundo plano largo: al volver
            // recargamos para garantizar imagen.
            mainHandler.postDelayed({
                if (pageVisible && isAlive()) {
                    loadPage()
                }
            }, 700)
        }

        startWatchdog()
    }

    /**
     * En TVs de poca RAM el sistema pide memoria con frecuencia. Solo liberamos
     * caché cuando NO hay reproducción activa, para no cortar el video.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL &&
            level != ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            return
        }

        if (!::webView.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        val idle = !mediaSeen || lastMediaRequestAt == 0L || now - lastMediaRequestAt > 15_000L
        if (idle) {
            try {
                webView.clearCache(false)
                webView.clearFormData()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onDestroy() {
        stopWatchdog()
        unregisterConnectivity()
        mainHandler.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            try {
                webView.stopLoading()
                webView.destroy()
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }
}
