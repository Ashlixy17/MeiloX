package com.ljyh.mei.ui.component.player.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.approachLayout
import com.mocharealm.accompanist.lyrics.core.model.ISyncedLine
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeAlignment
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val ScrollDecelerationRate = 0.998
private const val ComposeDecayCoefficient = 4.2
private const val LyricRowStaggerStepMillis = 50L
private const val TimedWordSpringMinimumGapMillis = 200L
private const val TimedWordSpringMaximumGapMillis = 750L
private const val TimedWordSettlingSampleStepMillis = 50
private const val PreviousVocalEndWindowMillis = 500
private val LyricRowSpring = spring<Float>(
    // The default line-change spring is mass 1, stiffness 100, damping 18.
    dampingRatio = 0.9f,
    stiffness = 100f,
    visibilityThreshold = 0.5f,
)
private val LyricSelectionSpring = spring<Float>(
    // An explicit lyric selection uses mass 2, stiffness 260, damping 50.
    dampingRatio = 1.0963225f,
    stiffness = 130f,
    visibilityThreshold = 0.5f,
)

// CASpringAnimation settling durations for the timed-word spring at 50 ms gap steps.
private val TimedWordSettlingSamplesMillis = doubleArrayOf(
    681.413913, 721.367707, 762.325135, 804.305471, 847.334472, 891.442966,
    936.666021, 983.042437, 1030.614465, 1079.427670, 1129.530888, 1180.976265,
)

internal class LyricRowStagger(
    private val indices: List<Int>,
    private val stepMillis: Long,
    val spring: SpringSpec<Float>,
) {
    fun delayMillis(index: Int): Long = (indices.indexOf(index) - 1).coerceAtLeast(0) * stepMillis
}

internal fun timedWordRowSpring(gapMillis: Long): SpringSpec<Float> {
    val fraction = clampedTimedWordGap(gapMillis).toFloat() /
        (TimedWordSpringMaximumGapMillis - TimedWordSpringMinimumGapMillis)
    val responseSeconds = 0.48f + 0.27f * fraction
    val frequency = (2 * PI / responseSeconds).toFloat()
    return spring(
        dampingRatio = 0.78f + 0.12f * (1f - fraction),
        stiffness = frequency * frequency,
        visibilityThreshold = 0.5f,
    )
}

private fun clampedTimedWordGap(gapMillis: Long): Int =
    (gapMillis.coerceIn(TimedWordSpringMinimumGapMillis, TimedWordSpringMaximumGapMillis) -
        TimedWordSpringMinimumGapMillis).toInt()

internal fun timedWordFollowCue(lines: List<ISyncedLine>, fromIndex: Int): Int? {
    val from = lines.getOrNull(fromIndex) as? KaraokeLine.MainKaraokeLine ?: return null
    val next = lines.getOrNull(fromIndex + 1) as? KaraokeLine.MainKaraokeLine ?: return null
    if (from.start >= from.end || next.start >= next.end || next.start <= from.start) return null
    val overlaps = next.start < from.end
    val oppositeSides = (from.alignment == KaraokeAlignment.End) != (next.alignment == KaraokeAlignment.End)
    if (overlaps && oppositeSides) {
        return null
    }
    if (!from.accompanimentLines.isNullOrEmpty() || !next.accompanimentLines.isNullOrEmpty() ||
        from.syllables.none { it.content.isNotBlank() && it.start < it.end } ||
        next.syllables.none { it.content.isNotBlank() && it.start < it.end }
    ) return null

    val gap = clampedTimedWordGap(next.start.toLong() - from.end)
    val sample = gap / TimedWordSettlingSampleStepMillis
    val settlingStart = TimedWordSettlingSamplesMillis[sample]
    val settlingEnd = TimedWordSettlingSamplesMillis.getOrElse(sample + 1) { settlingStart }
    val fraction = (gap % TimedWordSettlingSampleStepMillis).toDouble() / TimedWordSettlingSampleStepMillis
    val settlingDuration = settlingStart + (settlingEnd - settlingStart) * fraction
    val springGate = ceil(next.start - settlingDuration).toInt()
    val predecessorGate = (from.end.toLong() - PreviousVocalEndWindowMillis + 1).coerceAtLeast(0).toInt()
    // Leave gaps where the existing focus already moves first to the regular follow path.
    return maxOf(springGate, predecessorGate).takeIf { it < minOf(from.end, next.start) }
}

internal fun timedWordViewportTarget(
    focusedIndex: Int,
    positionedIndex: Int,
    cueMillis: Int?,
    previousPosition: Int,
    position: Int,
    positionedByCue: Boolean = false,
): Int {
    if (position < previousPosition) return focusedIndex
    val isAhead = positionedByCue && focusedIndex < positionedIndex
    if (cueMillis != null && position > previousPosition && position >= cueMillis &&
        (isAhead || (focusedIndex == positionedIndex && previousPosition < cueMillis))
    ) {
        // A short selected line can yield another already-eligible cue on the next display update.
        return positionedIndex + 1
    }
    return if (isAhead) positionedIndex else focusedIndex
}

/** Stagger rows visible in either viewport, in the direction of travel. */
internal fun lyricRowStagger(
    layout: LazyListLayoutInfo,
    keepAlivePx: Int,
    targetIndex: Int,
    anchorPx: Int,
    lineCount: Int,
    isLineSelection: Boolean = false,
    timedWordGapMillis: Long? = null,
): LyricRowStagger {
    val start = layout.viewportStartOffset + keepAlivePx
    val end = layout.viewportEndOffset - keepAlivePx
    val target = layout.visibleItemsInfo.firstOrNull { it.index == targetIndex }
    val delta = if (target == null) 0 else target.offset - (start + anchorPx)
    val top = minOf(start, start + delta)
    val bottom = maxOf(end, end + delta)
    val indices = layout.visibleItemsInfo.mapNotNull { item ->
        item.index.takeIf {
            it < lineCount && item.size > 0 && item.offset + item.size > top && item.offset < bottom
        }
    }
    val movingBackward = if (target == null) targetIndex < (indices.firstOrNull() ?: targetIndex) else delta < 0
    val animation = when {
        isLineSelection -> LyricSelectionSpring
        timedWordGapMillis != null -> timedWordRowSpring(timedWordGapMillis)
        else -> LyricRowSpring
    }
    return if (movingBackward) {
        LyricRowStagger(indices.asReversed(), LyricRowStaggerStepMillis / 2, animation)
    } else LyricRowStagger(indices, LyricRowStaggerStepMillis, animation)
}

internal class LyricFlingBehavior(velocityThreshold: Float) : FlingBehavior {
    private val decay = exponentialDecay<Float>(
        // UIKit's normal rate is per millisecond. Compose expresses the exponent per second.
        frictionMultiplier = (-1_000 * ln(ScrollDecelerationRate) / ComposeDecayCoefficient).toFloat(),
        absVelocityThreshold = velocityThreshold,
    )

    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        var lastPosition = 0f
        var remainingVelocity = 0f
        AnimationState(initialValue = 0f, initialVelocity = initialVelocity).animateDecay(decay) {
            val delta = value - lastPosition
            lastPosition = value
            if (abs(delta - scrollBy(delta)) > 0.5f) {
                remainingVelocity = velocity
                cancelAnimation()
            }
        }
        return remainingVelocity
    }
}

@Composable
internal fun Modifier.lyricRowMotion(
    lookahead: LookaheadScope,
    generation: Int,
    isBrowsing: () -> Boolean,
    rowIndex: Int,
    stagger: () -> LyricRowStagger?,
): Modifier {
    val scope = key(generation) { rememberCoroutineScope() }
    val motion = remember(generation) { LyricRowMotion() }
    fun Placeable.PlacementScope.animatedY(coordinates: LayoutCoordinates): Float {
        val y = with(lookahead) {
            lookaheadScopeCoordinates.localLookaheadPositionOf(coordinates).y
        }
        return motion.update(y, isBrowsing(), rowIndex, stagger, scope)
    }
    return approachLayout(
        isMeasurementApproachInProgress = { false },
        isPlacementApproachInProgress = { coordinates ->
            animatedY(coordinates)
            !motion.isIdle
        },
    ) { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            val coordinates = coordinates
            if (coordinates == null) {
                placeable.place(0, 0)
            } else {
                val y = with(lookahead) {
                    lookaheadScopeCoordinates.localPositionOf(coordinates, Offset.Zero).y
                }
                placeable.place(0, (animatedY(coordinates) - y).roundToInt())
            }
        }
    }
}

private class LyricRowMotion {
    private var animation: Animatable<Float, AnimationVector1D>? = null
    private var pendingStart: Job? = null
    private var activeMotion: Job? = null
    private var pendingDelayNanos = 0L
    private var lastY = Float.NaN
    private var dragShift = 0f
    private var requestedY = Float.NaN
    private var requestedSpring = LyricRowSpring

    val isIdle get() = animation?.isRunning != true &&
        pendingStart?.isActive != true && activeMotion?.isActive != true

    fun update(
        y: Float,
        isBrowsing: Boolean,
        rowIndex: Int,
        stagger: () -> LyricRowStagger?,
        scope: CoroutineScope,
    ): Float {
        // Move with the finger and fling, preserving any spring displacement already on screen.
        if (isBrowsing && lastY.isFinite()) dragShift += y - lastY
        lastY = y
        val target = y - dragShift
        val track = animation ?: Animatable(target, visibilityThreshold = 0.5f).also {
            animation = it
            requestedY = target
        }
        val waiting = pendingStart?.isActive == true
        if (isBrowsing && waiting) {
            pendingStart?.cancel()
            pendingStart = null
            requestedY = target
            // Settle any existing displacement without starting a stale delayed follow.
            activeMotion = scope.launch {
                track.animateTo(target, LyricRowSpring, initialVelocity = track.velocity)
            }
        } else if (abs(requestedY - target) > 0.25f) {
            requestedY = target
            val rowStagger = stagger()
            val spring = rowStagger?.spring ?: LyricRowSpring
            requestedSpring = spring
            val scale = scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
            val delayNanos = ((rowStagger?.delayMillis(rowIndex) ?: 0L) * 1_000_000.0 * scale).toLong()
            when {
                waiting -> {
                    // A nearby lyric boundary can replace the destination without postponing the start.
                    pendingDelayNanos = minOf(pendingDelayNanos, delayNanos)
                }
                isBrowsing || track.isRunning || activeMotion?.isActive == true || delayNanos == 0L -> {
                    activeMotion = scope.launch {
                        track.animateTo(target, spring, initialVelocity = track.velocity)
                    }
                }
                else -> {
                    pendingDelayNanos = delayNanos
                    pendingStart = scope.launch {
                        val start = withFrameNanos { it }
                        while (withFrameNanos { it } - start < pendingDelayNanos) Unit
                        activeMotion = scope.launch {
                            track.animateTo(requestedY, requestedSpring, initialVelocity = track.velocity)
                        }
                    }
                }
            }
        }
        return track.value + dragShift
    }
}
