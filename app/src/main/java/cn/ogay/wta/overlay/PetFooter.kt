package cn.ogay.wta.overlay

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import cn.ogay.wta.R
import cn.ogay.wta.core.ui.LocalArtCache
import cn.ogay.wta.core.ui.bindWindowArt
import kotlinx.coroutines.Job

/** A shared, fixed nodpi toolbar and its pre-rendered shadow. Only the self window requests it. */
private val toolbarArt = LocalArtCache { resources: Resources, id ->
    BitmapFactory.decodeResource(resources, id)?.let(::ToolbarArt)
}

/** The plate and toolbar form one soft drop shadow, including the protruding star/menu knob. */
private class ToolbarArt(val bitmap: Bitmap) {
    val bounds = RectF(139f, 179f, 200f, 211f)
    val shadowBounds = RectF(bounds).apply {
        inset(-PADDING * width() / bitmap.width, -PADDING * height() / bitmap.height)
        offset(0f, 2f)
    }
    val shadow = createBitmap(bitmap.width + PADDING * 2, bitmap.height + PADDING * 2).also { target ->
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(Color.argb(51, 0, 0, 0), PorterDuff.Mode.SRC_IN)
            maskFilter = BlurMaskFilter(2.8f, BlurMaskFilter.Blur.NORMAL)
        }
        Canvas(target).drawBitmap(bitmap, PADDING.toFloat(), PADDING.toFloat(), paint)
    }

    private companion object {
        const val PADDING = 12
    }
}

/** Precompute the reference geometry and text metrics outside the pet's drawing path. */
internal class PetFooter(context: Context) {
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(142, 94, 67)
        typeface = ResourcesCompat.getFont(context, R.font.wuwa_bold)
        textSize = 18f
    }
    private val baseline = 195f - (label.ascent() + label.descent()) / 2f
    private val caption = PetCaption { text, width ->
        TextUtils.ellipsize(text, label, width, TextUtils.TruncateAt.END).toString()
    }
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(253, 249, 237)
        setShadowLayer(2f, 0f, 2f, 0x33000000.toInt())
    }
    private var toolbar: ToolbarArt? = null
    private var binding: Job? = null

    /** WindowManager views have no lifecycle owner. The binding belongs to this attachment only. */
    fun attach(view: View, member: Boolean) {
        detach()
        if (member) return
        binding = view.bindWindowArt({ toolbarArt.load(it, R.drawable.ui_pet_toolbar) }) { toolbar = it }
    }

    /** Stop late delivery after detach or a switch to member mode; cached art is shared, never recycled. */
    fun detach() {
        binding?.cancel()
        binding = null
        toolbar = null
    }

    /** A hidden field or a label with identical truncation does not require a redraw. */
    fun update(member: Boolean, name: String, count: String): Boolean = caption.update(member, name, count)

    /** The toolbar silhouette goes behind the plate; the actual toolbar goes on top of its label. */
    fun draw(canvas: Canvas, paint: Paint, member: Boolean) {
        if (member) {
            canvas.drawRoundRect(memberBounds, 16f, 16f, plate)
            label.textAlign = Paint.Align.CENTER
            canvas.drawText(caption.shown, 110f, baseline, label)
            return
        }
        val art = toolbar
        if (art != null) canvas.drawBitmap(art.shadow, null, art.shadowBounds, paint)
        canvas.drawPath(selfPlate, plate)
        label.textAlign = Paint.Align.LEFT
        canvas.drawText(caption.shown, 38f, baseline, label)
        if (art != null) canvas.drawBitmap(art.bitmap, null, art.bounds, paint)
    }

    /** Placeholder text shares the label font but is centered in the artwork, not in the plate. */
    fun drawStatus(canvas: Canvas, text: String) {
        label.textAlign = Paint.Align.CENTER
        canvas.drawText(text, 100f, 110f, label)
    }

    private companion object {
        val memberBounds = RectF(20f, 179f, 200f, 211f)
        val selfPlate = Path().apply {
            addRoundRect(
                RectF(20f, 179f, 141f, 211f),
                floatArrayOf(16f, 16f, 0f, 0f, 0f, 0f, 16f, 16f),
                Path.Direction.CW,
            )
        }
    }
}
