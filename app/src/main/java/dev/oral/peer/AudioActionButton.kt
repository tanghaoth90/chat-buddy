package dev.oral.peer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView

internal enum class AudioActionPhase { IDLE, LOADING, SYNTHESIZING, PLAYING }

internal data class AudioActionState(
    val phase: AudioActionPhase,
    val progress: Float? = null,
    val cloud: Boolean = false, // Active synthesis route; not a cache marker.
    val cached: CachedAudio? = null,
)

internal class AudioActionButton(context: Context) : FrameLayout(context) {
    private val accentLocal = Color.rgb(17, 108, 103)
    private val baseLocal = Color.rgb(233, 244, 241)
    private val baseCachedLocal = Color.rgb(22, 101, 52)
    private val baseCloud = Color.rgb(30, 64, 175)
    private val ringCloud = Color.rgb(191, 219, 254)
    private val ringLocal = Color.rgb(187, 247, 208)
    private val base = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(baseLocal) }
    private val icon = ImageView(context)
    private val ring = ProgressRing(context)
    private var backgroundColor: Int? = null

    init {
        val size = dp(34)
        layoutParams = LayoutParams(size, size)
        isClickable = true
        stateListAnimator = null
        addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(icon, LayoutParams(dp(18), dp(18)).apply { gravity = Gravity.CENTER })
        scaleType()
        bind(null)
    }

    private fun scaleType() {
        icon.scaleType = ImageView.ScaleType.CENTER_INSIDE
    }

    private fun drawBackground(color: Int) {
        if (backgroundColor == color) return
        backgroundColor = color
        base.setColor(color)
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        val ripple = if (color != baseLocal) 0x40FFFFFF else 0x33266864
        background = RippleDrawable(ColorStateList.valueOf(ripple), base, mask)
    }

    fun bind(state: AudioActionState?) {
        val phase = state?.phase ?: AudioActionPhase.IDLE
        val cloud = state?.cloud == true
        val cached = state?.cached
        val color = when (cached) {
            CachedAudio.CLOUD -> baseCloud
            CachedAudio.LOCAL -> baseCachedLocal
            null -> baseLocal
        }
        drawBackground(color)
        icon.setColorFilter(if (cached != null) Color.WHITE else accentLocal)
        ring.tint = when {
            cached == CachedAudio.CLOUD -> ringCloud
            cached == CachedAudio.LOCAL -> ringLocal
            cloud -> baseCloud
            else -> accentLocal
        }
        ring.track = if (cached != null) 0x55FFFFFF else 0x22000000
        when (phase) {
            AudioActionPhase.IDLE -> {
                ring.visibility = GONE
                ring.progress = null
                icon.visibility = VISIBLE
                icon.setImageResource(R.drawable.ic_replay_speaker)
                contentDescription = when (cached) {
                    CachedAudio.CLOUD -> "重听搭子的这条回复，云端音频已缓存"
                    CachedAudio.LOCAL -> "重听搭子的这条回复，端侧音频已缓存"
                    null -> "重听搭子的这条回复，音频尚未缓存"
                }
            }
            AudioActionPhase.LOADING -> {
                ring.visibility = VISIBLE
                ring.progress = null
                icon.visibility = VISIBLE
                icon.setImageResource(R.drawable.ic_replay_stop)
                contentDescription = "正在准备音频，点按停止"
            }
            AudioActionPhase.SYNTHESIZING -> {
                ring.visibility = VISIBLE
                ring.progress = state?.progress
                icon.visibility = VISIBLE
                icon.setImageResource(R.drawable.ic_replay_stop)
                contentDescription = if (cloud) "正在云端合成，点按停止" else "正在端侧合成，点按停止"
            }
            AudioActionPhase.PLAYING -> {
                ring.visibility = GONE
                ring.progress = null
                icon.visibility = VISIBLE
                icon.setImageResource(R.drawable.ic_replay_stop)
                contentDescription = "停止播放"
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private class ProgressRing(context: Context) : View(context) {
        private val oval = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private var spin = 0f
        private var animator: ValueAnimator? = null
        var tint: Int = Color.rgb(17, 108, 103)
            set(value) { field = value; invalidate() }
        var track: Int = 0x22000000
            set(value) { field = value; invalidate() }
        var progress: Float? = null
            set(value) {
                field = value
                if (value == null && visibility == VISIBLE) startSpin() else stopSpin()
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            val stroke = dp(2.5f)
            paint.strokeWidth = stroke
            oval.set(stroke / 2, stroke / 2, width - stroke / 2, height - stroke / 2)
            paint.color = track
            canvas.drawArc(oval, 0f, 360f, false, paint)
            paint.color = tint
            val p = progress
            if (p == null) {
                // Decreasing start angles move the spinner counter-clockwise.
                canvas.drawArc(oval, -90f - spin, 82f, false, paint)
            } else {
                canvas.drawArc(oval, -90f, -360f * p.coerceIn(0f, 1f), false, paint)
            }
        }

        private fun startSpin() {
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 850
                repeatCount = ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    spin = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopSpin() {
            animator?.cancel()
            animator = null
            spin = 0f
        }

        override fun onDetachedFromWindow() {
            stopSpin()
            super.onDetachedFromWindow()
        }

        private fun dp(value: Float) = value * resources.displayMetrics.density
    }
}
