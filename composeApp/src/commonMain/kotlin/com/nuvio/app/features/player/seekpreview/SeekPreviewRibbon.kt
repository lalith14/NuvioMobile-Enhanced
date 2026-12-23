package com.nuvio.app.features.player.seekpreview

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fork (23 Dec): the movement of the seek-bar picture and its ribbon of small scenes (slide up). Only
 * numbers: no drawing, no memory made per frame. [step] is called once per screen frame while something
 * moves and says when everything rests, so a still finger costs nothing.
 *
 * The film rolls before it (22 Dec) moved, shrank and swapped the big picture at once. Now it stays over
 * the finger in one size, and the ribbon under it only glides.
 */
internal class SeekPreviewRibbonMotion {
    /** 0 hidden .. 1 shown. */
    var show = 0f
        private set
    private var showV = 0f

    /** 0 one picture .. 1 ribbon open. */
    var open = 0f
        private set
    private var openV = 0f

    /** Where the ribbon stands, in scenes: exactly the finger's place, only smoothed a little. */
    var film = 0f
        private set

    /** Size of the picture: it grows out of the bar; letting go it stays as it is and only fades. */
    var size = 0.6f
        private set

    /** 0..1: how far a new big picture has faded in over the last one. */
    var fade = 1f
        private set

    /** 0..1: how much the big picture is darkened because it's a stand-in from further away. */
    var dim = 0f
        private set

    fun isResting(visible: Boolean, openTarget: Float, filmTarget: Float, far: Boolean): Boolean =
        if (!visible) {
            show == 0f
        } else {
            show == 1f && open == openTarget && fade == 1f && dim == (if (far) 1f else 0f) && (open == 0f || film == filmTarget)
        }

    fun startFade() {
        fade = 0f
    }

    /** Moves everything on by [dtS] seconds; returns false once it all rests. */
    fun step(dtS: Float, visible: Boolean, openTarget: Float, filmTarget: Float, far: Boolean): Boolean {
        val dt = dtS.coerceIn(0f, MaxStepS)
        if (dt > 0f) {
            repeat(2) { springs(dt / 2f, visible, openTarget) }
            fade = min(1f, fade + dt / FadeS)
            if (visible) {
                glide(dt, filmTarget)
                // Slowly in, so it doesn't flicker while the finger moves fast; quickly out.
                val goal = if (far) 1f else 0f
                dim = near(dim + (goal - dim) * (1f - exp(-dt * if (far) 4f else 16f)), goal, 0.02f)
            }
        }
        return !isResting(visible, openTarget, filmTarget, far)
    }

    private fun glide(dt: Float, filmTarget: Float) {
        film = if (open < OpenFrom || show < 0.05f) {
            filmTarget
        } else {
            near(film + (filmTarget - film) * (1f - exp(-dt * GlidePerS)), filmTarget, 0.004f)
        }
    }

    private fun springs(dt: Float, visible: Boolean, openTarget: Float) {
        if (!visible) {
            showV = 0f
            openV = 0f
            show = max(0f, min(show, 1f) - dt / HideS)
            if (show == 0f) {
                open = 0f
                fade = 1f
                dim = 0f
                size = 0.6f
            }
            // Letting go: everything fades where it is.
            return
        }
        showV += ((1f - show) * 600f - 38f * showV) * dt
        show += showV * dt
        if (abs(1f - show) < 0.004f && abs(showV) < 0.05f) {
            show = 1f
            showV = 0f
        }
        size = 0.6f + 0.4f * show
        openV += ((openTarget - open) * 520f - 42f * openV) * dt
        open += openV * dt
        if (abs(openTarget - open) < 0.003f && abs(openV) < 0.03f) {
            open = openTarget
            openV = 0f
        }
    }

    private fun near(value: Float, goal: Float, within: Float): Float = if (abs(goal - value) < within) goal else value

    companion object {
        /** Below this the ribbon counts as closed. */
        const val OpenFrom = 0.01f
        private const val GlidePerS = 28f
        private const val MaxStepS = 1f / 30f
        private const val HideS = 0.16f
        private const val FadeS = 0.08f
    }
}

/**
 * Fork (24 Dec): when the ribbon taps: once for each scene that passes the finger, but not while it flies by, and
 * not again and again when the finger rests between two scenes.
 */
internal class SeekPreviewTaps {
    private var scene = Int.MIN_VALUE
    private var lastMs = 0L

    /** Taps since the ribbon opened, for the log. */
    var count = 0
        private set

    /** Scenes that passed the finger since the ribbon opened, also the ones that flew by. */
    var passed = 0
        private set

    fun start(film: Float) {
        scene = film.roundToInt()
        lastMs = 0L
        count = 0
        passed = 0
    }

    /** [film] is the finger's place in scenes. True: tap now. */
    fun moved(film: Float, nowMs: Long): Boolean {
        if (abs(film - scene) < PassedAt) return false
        val next = film.roundToInt()
        val calm = abs(next - scene) == 1 && nowMs - lastMs >= FastMs
        passed += abs(next - scene)
        scene = next
        lastMs = nowMs
        if (calm) count++
        return calm
    }

    private companion object {
        /** A little past the middle between two scenes. */
        const val PassedAt = 0.6f

        /** Scenes that follow each other faster than this (about 14 a second) don't tap. */
        const val FastMs = 70L
    }
}

/**
 * Fork (23 Dec): the scenes of the ribbon: one every [stepS] seconds, so that the finger moves about
 * [FingerPerScene] from one to the next whatever the film's length (with a scene every 10 s the ribbon of a
 * two-hour film ran some 70 times as fast as the finger). [across] of them fit beside each other on the bar.
 */
internal data class SeekPreviewScenes(val stepS: Int, val across: Float) {
    /** A picture this close to a scene counts as its own (never the next scene's). */
    val ownS: Int get() = min(stepS / 3, 60)

    /** How many scenes are in sight before (first) and after (second) the finger. */
    fun inSight(positionMs: Long, durationMs: Long): Pair<Int, Int> {
        val at = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
        return ceil(at * across).toInt() + 1 to ceil((1f - at) * across).toInt() + 1
    }

    companion object {
        /** Finger movement (dp) from one scene to the next. */
        const val FingerPerScene = 26f

        /** The pictures of the whole bar are saved every 30 s: the steps are multiples of that. */
        private const val SavedEveryS = 30

        fun of(durationMs: Long, barDp: Float, tileDp: Float): SeekPreviewScenes {
            val wanted = durationMs / 1000f / barDp.coerceAtLeast(1f) * FingerPerScene
            val step = (wanted / SavedEveryS).roundToInt().coerceAtLeast(1) * SavedEveryS
            return SeekPreviewScenes(step, barDp / tileDp)
        }
    }
}
