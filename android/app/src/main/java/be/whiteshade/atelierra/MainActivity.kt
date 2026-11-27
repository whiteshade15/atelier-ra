package be.whiteshade.atelierra

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.google.ar.core.ArCoreApk
import org.json.JSONObject
import java.io.File

/**
 * Écran 1 : le configurateur 3D (HTML embarqué hors-ligne, servi en https local
 * pour que les modules ES et l'import map fonctionnent), relié au natif par un pont JS.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var pendingLine: String? = null

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val line = pendingLine
            pendingLine = null
            if (granted && line != null) launchAr(line)
            else if (!granted) jsHint("La caméra est nécessaire pour poser l'objet dans le réel.")
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.mediaPlaybackRequiresUserGesture = true
            setBackgroundColor(0xFF121416.toInt())
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(request.url)
            }
            addJavascriptInterface(Bridge(), "AtelierAndroid")
        }
        setContentView(web)
        if (savedInstanceState == null) {
            web.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")
        } else {
            web.restoreState(savedInstanceState)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    private fun launchAr(line: String) {
        startActivity(Intent(this, ArActivity::class.java).putExtra(ArActivity.EXTRA_LINE, line))
    }

    private fun jsHint(text: String) {
        val quoted = JSONObject.quote(text)
        runOnUiThread { web.evaluateJavascript("window.nativeHint&&window.nativeHint($quoted)", null) }
    }

    /** Méthodes appelées depuis le JavaScript (thread du pont, pas le thread UI). */
    inner class Bridge {
        @JavascriptInterface
        fun openAR(glbBase64: String, line: String) {
            try {
                val bytes = Base64.decode(glbBase64, Base64.DEFAULT)
                File(cacheDir, ArActivity.MODEL_FILE).writeBytes(bytes)
            } catch (e: Exception) {
                jsHint("Impossible de préparer le modèle : ${e.message}")
                return
            }
            runOnUiThread {
                // Compatibilité ARCore : message clair plutôt qu'un écran noir sur un téléphone non compatible.
                val availability = try { ArCoreApk.getInstance().checkAvailability(this@MainActivity) } catch (e: Exception) { null }
                if (availability == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE) {
                    jsHint("Ce téléphone n'est pas compatible avec la réalité augmentée ARCore. Le configurateur 3D reste utilisable.")
                    return@runOnUiThread
                }
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) launchAr(line)
                else {
                    pendingLine = line
                    cameraPermission.launch(Manifest.permission.CAMERA)
                }
            }
        }

        @JavascriptInterface
        fun savePhoto(pngBase64: String, line: String) {
            val bytes = Base64.decode(pngBase64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val ok = bmp != null && PhotoSaver.save(this@MainActivity, PhotoSaver.withCaption(bmp, line, opaque = true), "modele") != null
            jsHint(if (ok) "Photo enregistrée dans la galerie (Images › AtelierRA)." else "La photo n'a pas pu être enregistrée.")
        }
    }
}
