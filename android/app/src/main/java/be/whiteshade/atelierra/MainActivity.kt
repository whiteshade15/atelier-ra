package be.whiteshade.atelierra

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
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
    private var pendingWebPermission: PermissionRequest? = null
    @Volatile private var arStatus = "unknown"

    // Orientation fiable pour le mode caméra : vecteur de rotation « de jeu » (gyroscope + accéléromètre,
    // sans boussole donc sans sauts de cap), envoyé à la page sous forme de quaternion.
    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private var sensorsOn = false
    private var lastPush = 0L
    private val quat = FloatArray(4)
    @Volatile private var latestQuat = ""
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            // On mémorise seulement la dernière mesure : la page la lit une fois par image (quat()).
            // (L'ancien envoi par evaluateJavascript à 125 Hz saturait le fil principal.)
            SensorManager.getQuaternionFromVector(quat, event.values) // [w, x, y, z]
            latestQuat = "${quat[0]},${quat[1]},${quat[2]},${quat[3]}"
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun startSensors() {
        if (sensorsOn) return
        val s = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        sensorsOn = sensorManager.registerListener(sensorListener, s, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun stopSensors() {
        if (!sensorsOn) return
        sensorManager.unregisterListener(sensorListener)
        sensorsOn = false
    }

    private var sensorsWanted = false
    override fun onResume() { super.onResume(); if (sensorsWanted) startSensors() }
    override fun onPause() { stopSensors(); super.onPause() }

    /** Retour de l'écran ARCore quand l'appareil s'avère incompatible : bascule vers le mode caméra. */
    private val arLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == ArActivity.RESULT_ARCORE_UNAVAILABLE) {
                arStatus = "unsupported"
                web.evaluateJavascript("window.openSensorAR&&window.openSensorAR()", null)
            }
        }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val line = pendingLine
            pendingLine = null
            pendingWebPermission?.let { req ->
                if (granted) req.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) else req.deny()
                pendingWebPermission = null
            }
            if (granted && line != null) launchAr(line)
            else if (!granted) jsHint("La caméra est nécessaire pour poser l'objet dans le réel.")
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Types MIME explicites : les modules ES (.mjs) doivent être servis en JavaScript et le WebAssembly
        // en application/wasm, sinon le moteur d'IA (ONNX Runtime, MediaPipe) refuse de se charger.
        val assets = WebViewAssetLoader.AssetsPathHandler(this)
        val typed = WebViewAssetLoader.PathHandler { path ->
            assets.handle(path)?.let { r ->
                val mime = when (path.substringAfterLast('.', "").lowercase()) {
                    "mjs", "js" -> "text/javascript"
                    "wasm" -> "application/wasm"
                    "json" -> "application/json"
                    "css" -> "text/css"
                    "html" -> "text/html"
                    "woff2" -> "font/woff2"
                    "onnx", "tflite", "glb" -> "application/octet-stream"
                    else -> r.mimeType
                }
                WebResourceResponse(mime, if (mime.startsWith("text/") || mime.endsWith("json")) "utf-8" else null, r.data)
            }
        }
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", typed)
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
            // Mode caméra (sans ARCore) : la page demande la caméra via getUserMedia.
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE !in request.resources) { request.deny(); return@runOnUiThread }
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                            == PackageManager.PERMISSION_GRANTED
                        ) request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                        else { pendingWebPermission = request; cameraPermission.launch(Manifest.permission.CAMERA) }
                    }
                }
            }
        }
        setContentView(web)
        refreshArStatus()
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
        arLauncher.launch(Intent(this, ArActivity::class.java).putExtra(ArActivity.EXTRA_LINE, line))
    }

    /** Interroge ARCore à l'avance (la réponse peut être asynchrone) pour choisir le bon mode au clic. */
    private fun refreshArStatus(attempt: Int = 0) {
        val a = try { ArCoreApk.getInstance().checkAvailability(this) } catch (e: Exception) { null }
        arStatus = when {
            a == null -> "unknown"
            a == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> "unsupported"
            a.isSupported -> "supported"
            else -> "unknown"
        }
        if (a != null && a.isTransient && attempt < 20) web.postDelayed({ refreshArStatus(attempt + 1) }, 250)
    }

    private fun jsHint(text: String) {
        val quoted = JSONObject.quote(text)
        runOnUiThread { web.evaluateJavascript("window.nativeHint&&window.nativeHint($quoted)", null) }
    }

    /** Méthodes appelées depuis le JavaScript (thread du pont, pas le thread UI). */
    inner class Bridge {
        @JavascriptInterface
        fun arCoreStatus(): String = arStatus

        /** Dernière orientation mesurée « w,x,y,z » (vide tant qu'aucune mesure). */
        @JavascriptInterface
        fun quat(): String = latestQuat

        /** Champ de vision réel de la caméra arrière principale (focale + taille du capteur actif), en degrés. */
        @JavascriptInterface
        fun cameraFov(): String = try {
            val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            }
            if (id == null) "" else {
                val ch = cm.getCameraCharacteristics(id)
                val size = ch.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val f = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                if (size == null || f == null || f <= 0f) "" else {
                    var w = size.width; var h = size.height
                    val pa = ch.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    val aa = ch.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (pa != null && aa != null && pa.width > 0 && pa.height > 0) {
                        w *= aa.width().toFloat() / pa.width; h *= aa.height().toFloat() / pa.height
                    }
                    val lw = maxOf(w, h); val sw = minOf(w, h)
                    JSONObject()
                        .put("long", Math.toDegrees(2 * kotlin.math.atan((lw / 2f / f).toDouble())))
                        .put("short", Math.toDegrees(2 * kotlin.math.atan((sw / 2f / f).toDouble())))
                        .put("focal", f.toDouble()).put("sensorW", w.toDouble()).put("sensorH", h.toDouble()).put("id", id)
                        .toString()
                }
            }
        } catch (e: Exception) { "" }

        @JavascriptInterface
        fun startSensors() { runOnUiThread { sensorsWanted = true; this@MainActivity.startSensors() } }

        @JavascriptInterface
        fun stopSensors() { runOnUiThread { sensorsWanted = false; this@MainActivity.stopSensors() } }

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
                    arStatus = "unsupported"
                    web.evaluateJavascript("window.openSensorAR&&window.openSensorAR()", null)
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
