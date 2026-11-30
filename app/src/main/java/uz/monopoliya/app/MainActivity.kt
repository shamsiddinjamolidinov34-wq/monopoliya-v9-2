package uz.monopoliya.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var probeTts: TextToSpeech? = null
    private var cachedEnginesJson: String = "[]"
    private var defaultEnginePkg: String = ""

    private var activeTts: TextToSpeech? = null
    private var activeTtsReady: Boolean = false
    private var currentEnginePkg: String = ""
    private var currentSpeechRate: Float = 1.0f
    private var currentLangCode: String = "uz"
    private var pendingSpeakText: String? = null
    private var isSwitchingEngine: Boolean = false

    private var pendingWebPermissionRequest: PermissionRequest? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        try {
            pendingWebPermissionRequest?.let { req ->
                if (granted) {
                    req.grant(req.resources)
                } else {
                    req.deny()
                }
                pendingWebPermissionRequest = null
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        setContentView(root)

        try {
            val wv = WebView(this)
            webView = wv
            root.addView(
                wv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            val settings: WebSettings = wv.settings
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.builtInZoomControls = false
            settings.displayZoomControls = false

            wv.addJavascriptInterface(AndroidBridge(), "AndroidTTS")
            wv.webViewClient = WebViewClient()

            wv.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    try {
                        val needsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        if (needsAudio) {
                            val hasMic = ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED

                            if (hasMic) {
                                request.grant(request.resources)
                            } else {
                                pendingWebPermissionRequest = request
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        } else {
                            request.grant(request.resources)
                        }
                    } catch (_: Exception) {}
                }
            }

            wv.loadUrl("file:///android_asset/index.html")
        } catch (e: Throwable) {
            val fallback = TextView(this)
            fallback.text = "Monopoliya v8.2 yuklanishida xatolik: ${e.message}"
            fallback.setPadding(32, 64, 32, 32)
            root.addView(fallback)
        }

        mainHandler.postDelayed({
            try {
                initProbeTts()
                initActiveTts("")
            } catch (_: Exception) {}
        }, 400)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null) {
                    wv.evaluateJavascript("(function(){ return window.handleAndroidBackPress ? window.handleAndroidBackPress() : 'EXIT'; })()") { result ->
                        val cleaned = result?.replace("\"", "")?.trim()
                        if (cleaned == "EXIT") {
                            finish()
                        }
                    }
                } else {
                    finish()
                }
            }
        })
    }

    private fun initProbeTts() {
        try {
            probeTts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS && probeTts != null) {
                    val engines = probeTts?.engines ?: emptyList()
                    defaultEnginePkg = probeTts?.defaultEngine ?: ""
                    val arr = JSONArray()
                    for (eng in engines) {
                        val obj = JSONObject()
                        obj.put("name", eng.name)
                        obj.put("label", eng.label)
                        obj.put("isDefault", eng.name == defaultEnginePkg)
                        arr.put(obj)
                    }
                    cachedEnginesJson = arr.toString()
                    notifyWebEnginesReady()
                }
            }
        } catch (_: Exception) {}
    }

    private fun notifyWebEnginesReady() {
        mainHandler.post {
            try {
                webView?.evaluateJavascript("if(window.onAndroidTtsReady) window.onAndroidTtsReady();", null)
            } catch (_: Exception) {}
        }
    }

    private fun initActiveTts(enginePkg: String) {
        activeTtsReady = false
        val targetPkg = enginePkg.trim()
        currentEnginePkg = targetPkg

        val oldTts = activeTts
        activeTts = null
        if (oldTts != null) {
            try {
                oldTts.stop()
                oldTts.shutdown()
            } catch (_: Exception) {}
        }

        val listener = TextToSpeech.OnInitListener { status ->
            mainHandler.post {
                val ttsInstance = activeTts
                if (status == TextToSpeech.SUCCESS && ttsInstance != null) {
                    configureEngineVoiceAndLanguage(ttsInstance, currentLangCode)
                    ttsInstance.setSpeechRate(currentSpeechRate)
                    attachUtteranceListener(ttsInstance)
                    activeTtsReady = true
                    isSwitchingEngine = false

                    val queued = pendingSpeakText
                    pendingSpeakText = null
                    if (!queued.isNullOrBlank()) {
                        speakInternal(queued)
                    }
                } else {
                    activeTtsReady = false
                    isSwitchingEngine = false
                    if (targetPkg.isNotEmpty()) {
                        initActiveTts("")
                    }
                }
            }
        }

        try {
            activeTts = if (targetPkg.isEmpty()) {
                TextToSpeech(this, listener)
            } else {
                TextToSpeech(this, listener, targetPkg)
            }
        } catch (_: Exception) {
            activeTtsReady = false
            isSwitchingEngine = false
        }
    }

    private fun configureEngineVoiceAndLanguage(ttsInstance: TextToSpeech, langCode: String) {
        val candidates = if (langCode.lowercase(Locale.ROOT) == "ru") {
            listOf(
                Locale("ru", "RU"),
                Locale("ru"),
                Locale.getDefault(),
                Locale("uz", "UZ"),
                Locale.ENGLISH
            )
        } else {
            listOf(
                Locale("uz", "UZ"),
                Locale("uz"),
                Locale("ru", "RU"),
                Locale("ru"),
                Locale.getDefault(),
                Locale.ENGLISH
            )
        }

        var languageSet = false
        for (loc in candidates) {
            try {
                val res = ttsInstance.setLanguage(loc)
                if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                    languageSet = true
                    break
                }
            } catch (_: Exception) {}
        }

        if (!languageSet) {
            try {
                val voices: Set<Voice>? = ttsInstance.voices
                if (!voices.isNullOrEmpty()) {
                    val targetPrefix = if (langCode.lowercase(Locale.ROOT) == "ru") "ru" else "uz"
                    val preferredVoice = voices.firstOrNull { v ->
                        val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                        lang == targetPrefix
                    } ?: voices.firstOrNull { v ->
                        val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
                        lang == "ru" || lang == "uz" || lang == "en"
                    } ?: voices.firstOrNull()

                    if (preferredVoice != null) {
                        ttsInstance.voice = preferredVoice
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun attachUtteranceListener(ttsInstance: TextToSpeech) {
        try {
            ttsInstance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {}

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handleUtteranceError()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    handleUtteranceError()
                }
            })
        } catch (_: Exception) {}
    }

    private fun handleUtteranceError() {
        mainHandler.post {
            if (currentEnginePkg.isNotEmpty() && !isSwitchingEngine) {
                isSwitchingEngine = true
                val backupText = pendingSpeakText
                initActiveTts("")
                if (!backupText.isNullOrBlank()) {
                    pendingSpeakText = backupText
                }
            }
        }
    }

    private fun speakInternal(text: String) {
        val ttsInstance = activeTts
        if (ttsInstance == null || !activeTtsReady || text.isBlank()) return
        try {
            configureEngineVoiceAndLanguage(ttsInstance, currentLangCode)
            ttsInstance.setSpeechRate(currentSpeechRate)
            val params = Bundle()
            val status = ttsInstance.speak(text, TextToSpeech.QUEUE_FLUSH, params, "monopoliya_utt")
            if (status == TextToSpeech.ERROR) {
                configureEngineVoiceAndLanguage(ttsInstance, currentLangCode)
                ttsInstance.speak(text, TextToSpeech.QUEUE_FLUSH, params, "monopoliya_utt_retry")
            }
        } catch (_: Exception) {}
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun getEnginesJson(): String = cachedEnginesJson

        @JavascriptInterface
        fun getCurrentEngine(): String = if (currentEnginePkg.isNotEmpty()) currentEnginePkg else defaultEnginePkg

        @JavascriptInterface
        fun setEngine(enginePackage: String) {
            mainHandler.post {
                val cleaned = enginePackage.trim()
                if (cleaned == currentEnginePkg && activeTtsReady) return@post
                isSwitchingEngine = true
                initActiveTts(cleaned)
            }
        }

        @JavascriptInterface
        fun setLanguage(langCode: String) {
            currentLangCode = if (langCode.lowercase(Locale.ROOT).startsWith("ru")) "ru" else "uz"
            mainHandler.post {
                val ttsInstance = activeTts
                if (ttsInstance != null && activeTtsReady) {
                    configureEngineVoiceAndLanguage(ttsInstance, currentLangCode)
                }
            }
        }

        @JavascriptInterface
        fun setRate(rate: Float) {
            currentSpeechRate = rate.coerceIn(0.4f, 3.0f)
            mainHandler.post {
                try { activeTts?.setSpeechRate(currentSpeechRate) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getRate(): Float = currentSpeechRate

        @JavascriptInterface
        fun speak(text: String) {
            if (text.isBlank()) return
            mainHandler.post {
                if (activeTtsReady && activeTts != null) {
                    speakInternal(text)
                } else {
                    pendingSpeakText = text
                }
            }
        }

        @JavascriptInterface
        fun stop() {
            mainHandler.post {
                pendingSpeakText = null
                try { activeTts?.stop() } catch (_: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            activeTts?.stop()
            activeTts?.shutdown()
        } catch (_: Exception) {}
        try {
            probeTts?.shutdown()
        } catch (_: Exception) {}
        try {
            webView?.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
