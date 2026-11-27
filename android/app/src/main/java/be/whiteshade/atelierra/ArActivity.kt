package be.whiteshade.atelierra

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.PixelCopy
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import io.github.sceneview.ar.ARSceneView
import io.github.sceneview.ar.node.AnchorNode
import io.github.sceneview.math.Position
import io.github.sceneview.math.Rotation
import io.github.sceneview.node.ModelNode
import io.github.sceneview.node.Node
import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Écran 2 : réalité augmentée native (ARCore + Filament via SceneView 2.2.1).
 *
 * Parcours de pose inspiré de PlacementScene (SceneView 4.x), reconstruit en 2.2.1 :
 *  1. APERÇU : le produit, à l'échelle 1:1, suit le sol au centre de l'écran et fait face à l'utilisateur ;
 *  2. POSÉ : « Poser ici » (ou un toucher) le fixe sur une ancre ARCore ; la grille de détection
 *     disparaît, l'ombre reste (dans 2.2.1 l'ombre est indépendante de la visibilité de la grille) ;
 *  3. « Déplacer » revient à l'aperçu sans recharger le modèle.
 */
class ArActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LINE = "line"
        const val MODEL_FILE = "atelier_model.glb"
        const val RESULT_ARCORE_UNAVAILABLE = RESULT_FIRST_USER + 1
    }

    private enum class Mode { PREVIEW, PLACED }

    private lateinit var sceneView: ARSceneView
    private lateinit var hint: TextView
    private lateinit var reticle: ImageView
    private lateinit var flash: View
    private lateinit var btnAnim: TextView
    private lateinit var btnMain: TextView
    private lateinit var btnMove: TextView

    private var previewRoot: Node? = null
    private var modelNode: ModelNode? = null
    private var anchorNode: AnchorNode? = null
    private var mode = Mode.PREVIEW
    private var lastHit: HitResult? = null
    private var faceYaw = 0f       // orientation monde « face à l'utilisateur », en degrés
    private var extraYaw = 0f      // rotation ajoutée par l'utilisateur (bouton 90°)
    private var animating = true
    private var surfaceReady = false
    private var line = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ar)
        line = intent.getStringExtra(EXTRA_LINE) ?: ""
        hint = findViewById(R.id.hint)
        reticle = findViewById(R.id.reticle)
        flash = findViewById(R.id.flash)
        btnAnim = findViewById(R.id.btnAnim)
        btnMain = findViewById(R.id.btnShot)
        btnMove = findViewById(R.id.btnMove)
        findViewById<TextView>(R.id.title).text = line
        setHint("Balayez lentement le sol avec le téléphone…")

        sceneView = findViewById<ARSceneView>(R.id.sceneView).apply {
            lifecycle = this@ArActivity.lifecycle
            planeRenderer.isEnabled = true
            planeRenderer.isShadowReceiver = true
            configureSession { session, config ->
                config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                config.lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR
                config.instantPlacementMode = Config.InstantPlacementMode.DISABLED
                config.focusMode = Config.FocusMode.AUTO
                config.depthMode =
                    if (session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) Config.DepthMode.AUTOMATIC
                    else Config.DepthMode.DISABLED
            }
            onSessionUpdated = { _, frame -> onFrame(frame) }
            onTrackingFailureChanged = { reason -> onTracking(reason) }
            onSessionFailed = { e ->
                // Appareil non certifié / ARCore impossible à installer : retour au mode caméra par capteurs.
                if (e is com.google.ar.core.exceptions.UnavailableException) {
                    setResult(RESULT_ARCORE_UNAVAILABLE); finish()
                } else setHint("La réalité augmentée n'a pas pu démarrer : ${e.message}")
            }
            setOnGestureListener(onSingleTapConfirmed = { _, node ->
                if (mode == Mode.PREVIEW && node == null) place()
            })
        }

        loadModel()

        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
        btnMain.setOnClickListener { if (mode == Mode.PREVIEW) place() else takePhoto() }
        btnMove.setOnClickListener { backToPreview() }
        findViewById<View>(R.id.btnRot).setOnClickListener {
            extraYaw = (extraYaw + 90f) % 360f
            modelNode?.rotation = Rotation(0f, extraYaw, 0f)
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        btnAnim.setOnClickListener { toggleAnimation() }
    }

    /** Charge le GLB une seule fois (thread principal, exigence de Filament) et le met en aperçu. */
    private fun loadModel() {
        val instance = try {
            sceneView.modelLoader.createModelInstance(File(cacheDir, MODEL_FILE))
        } catch (ex: Exception) {
            setHint("Modèle illisible : ${ex.message}")
            return
        }
        val root = Node(sceneView.engine).apply { isVisible = false }
        val model = ModelNode(modelInstance = instance, autoAnimate = true, scaleToUnits = null, centerOrigin = null).apply {
            isEditable = true
            isPositionEditable = false
            isRotationEditable = true
            isScaleEditable = false          // échelle 1:1 verrouillée
            isShadowCaster = true
        }
        model.parent = root
        sceneView.addChildNode(root)
        previewRoot = root
        modelNode = model
    }

    /** Test de toucher au centre de l'écran, limité aux sols réellement détectés. */
    private fun centerHit(frame: Frame): HitResult? {
        if (sceneView.width == 0) return null
        return frame.hitTest(sceneView.width / 2f, sceneView.height / 2f).firstOrNull {
            val t = it.trackable
            t is Plane && t.type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
                t.trackingState == TrackingState.TRACKING && t.isPoseInPolygon(it.hitPose)
        }
    }

    private fun onFrame(frame: Frame) {
        if (mode != Mode.PREVIEW) return
        val root = previewRoot ?: return
        val hit = centerHit(frame)
        lastHit = hit
        if (hit == null) {
            root.isVisible = false
            if (surfaceReady) {
                surfaceReady = false
                reticle.setColorFilter(0xFFFFFFFF.toInt())
                setHint("Visez le sol détecté (zone pointillée).")
            }
            return
        }
        val p = hit.hitPose
        val cam = frame.camera.pose
        faceYaw = Math.toDegrees(atan2((cam.tx() - p.tx()).toDouble(), (cam.tz() - p.tz()).toDouble())).toFloat()
        root.transform(position = Position(p.tx(), p.ty(), p.tz()), rotation = Rotation(0f, faceYaw, 0f), smooth = root.isVisible)
        root.isVisible = true
        if (!surfaceReady) {
            surfaceReady = true
            reticle.setColorFilter(0xFF17C26B.toInt())
            setHint("Aperçu à taille réelle. Visez l'endroit voulu puis « Poser ici ».")
        }
    }

    private fun onTracking(reason: TrackingFailureReason?) {
        val msg = when (reason) {
            null, TrackingFailureReason.NONE -> return
            TrackingFailureReason.INSUFFICIENT_LIGHT -> "Trop sombre : cherchez plus de lumière."
            TrackingFailureReason.EXCESSIVE_MOTION -> "Bougez plus lentement."
            TrackingFailureReason.INSUFFICIENT_FEATURES -> "Visez une surface plus texturée (carrelage, bitume, gazon)."
            TrackingFailureReason.CAMERA_UNAVAILABLE -> "Caméra indisponible."
            else -> "Suivi perdu : revenez lentement vers la zone."
        }
        setHint(msg)
    }

    /** Fixe le modèle sur une ancre ARCore (anti-dérive), orientée face à l'utilisateur, verticale exacte. */
    private fun place() {
        val hit = lastHit ?: run { setHint("Visez d'abord un sol détecté."); return }
        val session = sceneView.session ?: return
        val model = modelNode ?: return
        val p = hit.hitPose
        val half = Math.toRadians(faceYaw.toDouble()) / 2.0
        val pose = Pose(floatArrayOf(p.tx(), p.ty(), p.tz()), floatArrayOf(0f, sin(half).toFloat(), 0f, cos(half).toFloat()))
        val anchor = try { session.createAnchor(pose) } catch (e: Exception) { setHint("Ancrage impossible, réessayez."); return }
        val node = AnchorNode(sceneView.engine, anchor).apply { isEditable = false }
        sceneView.addChildNode(node)
        model.parent = node
        model.position = Position(0f, 0f, 0f)
        model.rotation = Rotation(0f, extraYaw, 0f)
        previewRoot?.isVisible = false
        anchorNode = node
        mode = Mode.PLACED
        sceneView.planeRenderer.isVisible = false   // grille masquée, ombre conservée
        reticle.visibility = View.GONE
        btnMain.text = "📷  Photo"
        btnMove.visibility = View.VISIBLE
        btnMain.performHapticFeedback(confirmHaptic)
        setHint("Posé à taille réelle. Tournez-le à deux doigts ou avec ↻.")
    }

    private fun backToPreview() {
        val model = modelNode ?: return
        val root = previewRoot ?: return
        model.parent = root
        model.position = Position(0f, 0f, 0f)
        model.rotation = Rotation(0f, extraYaw, 0f)
        anchorNode?.let { it.anchor.detach(); sceneView.removeChildNode(it) }
        anchorNode = null
        mode = Mode.PREVIEW
        surfaceReady = false
        sceneView.planeRenderer.isVisible = true
        reticle.visibility = View.VISIBLE
        btnMain.text = "Poser ici"
        btnMove.visibility = View.GONE
        setHint("Visez le nouvel emplacement puis « Poser ici ».")
    }

    private fun toggleAnimation() {
        val m = modelNode ?: return
        animating = !animating
        if (animating) m.playAnimation(0, loop = true) else m.stopAnimation(0)
        btnAnim.text = if (animating) "Pause" else "Animer"
    }

    /** Capture caméra + modèle (sans grille ni textes) et l'enregistre avec un cartouche technique. */
    private fun takePhoto() {
        if (sceneView.width == 0) return
        hint.visibility = View.INVISIBLE
        sceneView.postDelayed({
            val bmp = Bitmap.createBitmap(sceneView.width, sceneView.height, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(sceneView, bmp, { result ->
                    hint.visibility = View.VISIBLE
                    if (result == PixelCopy.SUCCESS) {
                        flash.alpha = 0.9f
                        flash.animate().alpha(0f).setDuration(350).start()
                        btnMain.performHapticFeedback(confirmHaptic)
                        Thread {
                            val uri = PhotoSaver.save(this, PhotoSaver.withCaption(bmp, line), "reel")
                            runOnUiThread {
                                Toast.makeText(
                                    this,
                                    if (uri != null) "Photo enregistrée (Images › AtelierRA)" else "Échec de l'enregistrement",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }.start()
                    } else {
                        Toast.makeText(this, "Capture impossible ($result)", Toast.LENGTH_SHORT).show()
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (ex: Exception) {
                hint.visibility = View.VISIBLE
                Toast.makeText(this, "Capture impossible", Toast.LENGTH_SHORT).show()
            }
        }, 80)
    }

    private val confirmHaptic =
        if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY

    private fun setHint(text: String) = runOnUiThread { hint.text = text }
}
