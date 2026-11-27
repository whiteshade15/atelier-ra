package be.whiteshade.atelierra

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import io.github.sceneview.ar.ARSceneView
import io.github.sceneview.ar.node.AnchorNode
import io.github.sceneview.math.Rotation
import io.github.sceneview.node.ModelNode
import java.io.File
import kotlin.math.atan2

/**
 * Écran 2 : réalité augmentée native (ARCore + Filament via SceneView).
 * Le modèle est posé à l'échelle 1:1 (aucune mise à l'échelle autorisée),
 * orienté face à l'utilisateur, éclairé par l'estimation de lumière HDR de la scène.
 */
class ArActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LINE = "line"
        const val MODEL_FILE = "atelier_model.glb"
    }

    private lateinit var sceneView: ARSceneView
    private lateinit var hint: TextView
    private lateinit var reticle: View
    private lateinit var flash: View
    private lateinit var btnAnim: TextView

    private var anchorNode: AnchorNode? = null
    private var modelNode: ModelNode? = null
    private var yaw = 0f
    private var animating = true
    private var planeSeen = false
    private var line = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ar)
        line = intent.getStringExtra(EXTRA_LINE) ?: ""
        hint = findViewById(R.id.hint)
        reticle = findViewById(R.id.reticle)
        flash = findViewById(R.id.flash)
        btnAnim = findViewById(R.id.btnAnim)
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
            onSessionFailed = { e -> setHint("La réalité augmentée n'a pas pu démarrer : ${e.message}") }
            setOnGestureListener(onSingleTapConfirmed = { e, node -> if (node == null) placeAt(e) })
        }

        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnShot).setOnClickListener { takePhoto() }
        findViewById<View>(R.id.btnRot).setOnClickListener {
            yaw = (yaw + 90f) % 360f
            modelNode?.rotation = Rotation(0f, yaw, 0f)
        }
        btnAnim.setOnClickListener { toggleAnimation() }
    }

    private fun onFrame(frame: Frame) {
        if (anchorNode != null || planeSeen) return
        val found = frame.getUpdatedTrackables(Plane::class.java).any {
            it.trackingState == TrackingState.TRACKING && it.type == Plane.Type.HORIZONTAL_UPWARD_FACING
        }
        if (found) {
            planeSeen = true
            setHint("Sol détecté. Touchez l'écran là où poser l'objet.")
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

    /** Pose (ou déplace) le modèle au point touché, sur un plan horizontal réel. */
    private fun placeAt(e: MotionEvent) {
        val frame = sceneView.frame ?: return
        val session = sceneView.session ?: return
        val hit = frame.hitTest(e).firstOrNull {
            val t = it.trackable
            t is Plane && t.type == Plane.Type.HORIZONTAL_UPWARD_FACING && t.isPoseInPolygon(it.hitPose)
        }
        if (hit == null) {
            setHint("Touchez une zone de sol détectée (les points blancs).")
            return
        }
        val p = hit.hitPose
        // Ancre alignée sur le monde (pas sur l'orientation arbitraire du plan) : verticale exacte.
        val anchor = session.createAnchor(Pose.makeTranslation(p.tx(), p.ty(), p.tz()))
        val cam = frame.camera.pose
        val faceYaw = Math.toDegrees(atan2((cam.tx() - p.tx()).toDouble(), (cam.tz() - p.tz()).toDouble())).toFloat()

        val existing = anchorNode
        if (existing == null) {
            val instance = try {
                sceneView.modelLoader.createModelInstance(File(cacheDir, MODEL_FILE))
            } catch (ex: Exception) {
                setHint("Modèle illisible : ${ex.message}")
                anchor.detach()
                return
            }
            val model = ModelNode(modelInstance = instance, autoAnimate = true, scaleToUnits = null, centerOrigin = null).apply {
                isEditable = true
                isPositionEditable = false
                isRotationEditable = true
                isScaleEditable = false          // échelle 1:1 verrouillée
                isShadowCaster = true
            }
            yaw = faceYaw
            model.rotation = Rotation(0f, yaw, 0f)
            val node = AnchorNode(sceneView.engine, anchor).apply {
                isEditable = false
                addChildNode(model)
            }
            sceneView.addChildNode(node)
            anchorNode = node
            modelNode = model
            reticle.visibility = View.GONE
            setHint("Posé à taille réelle. Touchez ailleurs pour déplacer, tournez à deux doigts.")
        } else {
            existing.anchor.detach()
            existing.anchor = anchor
        }
    }

    private fun toggleAnimation() {
        val m = modelNode ?: return
        animating = !animating
        if (animating) m.playAnimation(0, loop = true) else m.stopAnimation(0)
        btnAnim.text = if (animating) "Pause" else "Animer"
    }

    /** Capture la vue caméra + modèle (sans les points de détection) et l'enregistre avec un cartouche. */
    private fun takePhoto() {
        if (sceneView.width == 0) return
        sceneView.planeRenderer.isVisible = false
        hint.visibility = View.INVISIBLE
        sceneView.postDelayed({
            val bmp = Bitmap.createBitmap(sceneView.width, sceneView.height, Bitmap.Config.ARGB_8888)
            try {
                PixelCopy.request(sceneView, bmp, { result ->
                    sceneView.planeRenderer.isVisible = true
                    hint.visibility = View.VISIBLE
                    if (result == PixelCopy.SUCCESS) {
                        flash.alpha = 0.9f
                        flash.animate().alpha(0f).setDuration(350).start()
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
                sceneView.planeRenderer.isVisible = true
                hint.visibility = View.VISIBLE
                Toast.makeText(this, "Capture impossible", Toast.LENGTH_SHORT).show()
            }
        }, 140)
    }

    private fun setHint(text: String) = runOnUiThread { hint.text = text }
}
