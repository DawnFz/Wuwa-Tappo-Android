package cn.ogay.wta.feature.synthesis

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.animation.doOnEnd
import androidx.core.graphics.withTranslation
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.feature.common.CollectionLabels
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** A single, cancellable burst in the existing ring. Never animates the surrounding page. */
class SynthesisRevealView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {
    /** More valuable rewards get a wider pop and a longer, denser trail. */
    private enum class Burst(val durationMs: Long, val sparks: Int, tension: Float) {
        SOFT(350, 4, 1.1f), LEAF(430, 6, 1.5f), SKY(510, 8, 1.9f), VIOLET(620, 10, 2.3f);

        val pop = OvershootInterpolator(tension)
        val dx = FloatArray(sparks) { cos((it + 0.5) * 2 * PI / sparks).toFloat() }
        val dy = FloatArray(sparks) { sin((it + 0.5) * 2 * PI / sparks).toFloat() }
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sparkle = Path().apply {
        moveTo(0f, -1f)
        lineTo(0.26f, -0.26f)
        lineTo(0.8f, 0f)
        lineTo(0.26f, 0.26f)
        lineTo(0f, 1f)
        lineTo(-0.26f, 0.26f)
        lineTo(-0.8f, 0f)
        lineTo(-0.26f, -0.26f)
        close()
    }
    private var burst = Burst.SOFT
    private var progress = 0f
    private var animator: ValueAnimator? = null

    /** Drive all three reward layers as one centered unit and honor disabled system motion. */
    fun play(reward: View, rarity: Rarity) {
        stop()
        if (!ValueAnimator.areAnimatorsEnabled() || !isAttachedToWindow) return
        burst = when (rarity) {
            Rarity.UNCOMMON -> Burst.LEAF
            Rarity.RARE -> Burst.SKY
            Rarity.EPIC -> Burst.VIOLET
            Rarity.COMMON, Rarity.UNKNOWN -> Burst.SOFT
        }
        paint.color = context.getColor(CollectionLabels.rarityColorRes(rarity))
        visibility = VISIBLE
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = burst.durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { frame ->
                progress = frame.animatedFraction
                val scale = 0.44f + 0.56f * burst.pop.getInterpolation((progress / 0.78f).coerceAtMost(1f))
                reward.scaleX = scale
                reward.scaleY = scale
                reward.alpha = (progress * 5f).coerceAtMost(1f)
                invalidate()
            }
            doOnEnd {
                reward.scaleX = 1f
                reward.scaleY = 1f
                reward.alpha = 1f
                visibility = INVISIBLE
                animator = null
            }
        }
        animator?.start()
    }

    /** Cancellation runs the end listener too, leaving a static tile on pause or tab exit. */
    fun stop() {
        animator?.cancel()
    }

    /** No running animator may retain an obsolete activity. */
    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    /** Reuse the path and precomputed radial vectors for every frame. */
    override fun onDraw(canvas: Canvas) {
        val t = ((progress - 0.12f) / 0.88f).coerceIn(0f, 1f)
        val intensity = 4f * t * (1f - t)
        val radius = min(width, height) * 0.5f
        val distance = radius * (0.58f + 0.34f * t)
        val size = radius * 0.09f * intensity
        paint.alpha = (255f * intensity).toInt()
        canvas.withTranslation(width * 0.5f, height * 0.5f) {
            for (i in 0 until burst.sparks) {
                val sparkSize = if (i % 2 == 0) size else size * 0.68f
                withTranslation(burst.dx[i] * distance, burst.dy[i] * distance) {
                    scale(sparkSize, sparkSize)
                    drawPath(sparkle, paint)
                }
            }
        }
    }
}
