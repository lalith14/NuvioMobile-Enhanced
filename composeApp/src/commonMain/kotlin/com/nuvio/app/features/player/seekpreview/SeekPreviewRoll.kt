package com.nuvio.app.features.player.seekpreview

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign

/**
 * Fork (22 Dec): the movement of the seek-bar picture and its film roll (swipe up). Only numbers: no
 * drawing, no memory made per frame. [step] is called once per screen frame while something moves and
 * says when everything rests, so a still finger costs nothing.
 */
internal class SeekPreviewRollMotion {
    /** 0 hidden .. 1 shown. */
    var show = 0f
        private set
    private var showV = 0f

    /** 0 one picture .. 1 film roll open. */
    var open = 0f
        private set
    private var openV = 0f

    /** Which scene (picture number, every 10 s) is in the middle; between two while rolling. */
    var roll = 0f
        private set
    private var rollV = 0f

    /** Size of the pictures: they grow out of the bar; letting go they stay as they are and only fade. */
    var size = 0.6f
        private set

    /** Where the pictures are drawn: [roll] with a magnet, so the big one rests over the time. */
    val shownRoll: Float get() = settled(roll)

    // A fast finger: the pictures change in place instead of rolling (it was always between two scenes).
    private var quick = false
    private var wanted = 0f
    private var restedS = 0f

    /** 0..1: how far a new middle picture has faded in over the last one. */
    var fade = 1f
        private set

    fun isResting(visible: Boolean, openTarget: Float, rollTarget: Int): Boolean =
        if (!visible) {
            show == 0f
        } else {
            show == 1f && open == openTarget && fade == 1f && (open == 0f || (roll == rollTarget.toFloat() && !quick))
        }

    fun startFade() {
        fade = 0f
    }

    /** Moves everything on by [dtS] seconds; returns false once it all rests. */
    fun step(dtS: Float, visible: Boolean, openTarget: Float, rollTarget: Int): Boolean {
        val dt = dtS.coerceIn(0f, MaxStepS) / 2f
        if (dt > 0f) {
            repeat(2) { advance(dt, visible, openTarget, rollTarget.toFloat()) }
            fade = min(1f, fade + dt * 2f / FadeS)
        }
        return !isResting(visible, openTarget, rollTarget)
    }

    private fun advance(dt: Float, visible: Boolean, openTarget: Float, rollTarget: Float) {
        if (visible) {
            showV += ((1f - show) * 600f - 38f * showV) * dt
            show += showV * dt
            if (abs(1f - show) < 0.004f && abs(showV) < 0.05f) {
                show = 1f
                showV = 0f
            }
            size = 0.6f + 0.4f * show
        } else {
            showV = 0f
            show = max(0f, min(show, 1f) - dt / HideS)
            if (show == 0f) {
                open = 0f
                openV = 0f
                rollV = 0f
                fade = 1f
                quick = false
                size = 0.6f
            }
            // Letting go: everything fades where it is (the roll used to fold up meanwhile).
            return
        }
        if (rollTarget != wanted) {
            wanted = rollTarget
            restedS = 0f
        } else {
            restedS += dt
        }
        openV += ((openTarget - open) * 520f - 40f * openV) * dt
        open += openV * dt
        if (abs(openTarget - open) < 0.003f && abs(openV) < 0.03f) {
            open = openTarget
            openV = 0f
        }
        if (open < OpenFrom) {
            // Closed: the middle picture is simply the one under the finger.
            roll = rollTarget
            rollV = 0f
            quick = false
            return
        }
        if (abs(rollTarget - roll) > MaxBehind) quick = true
        if (quick) {
            roll = rollTarget
            rollV = 0f
            if (restedS > QuickEndsAfterS) quick = false
            return
        }
        rollV += ((rollTarget - roll) * 620f - 48f * rollV) * dt
        roll += rollV * dt
        if (abs(rollTarget - roll) < 0.002f && abs(rollV) < 0.02f) {
            roll = rollTarget
            rollV = 0f
        }
    }

    companion object {
        /** Below this the roll counts as closed. */
        const val OpenFrom = 0.02f
        const val MaxBehind = 1.35f
        private const val QuickEndsAfterS = 0.09f
        private const val MaxStepS = 1f / 30f
        private const val HideS = 0.16f
        private const val FadeS = 0.08f

        /** Close to a scene it stays on it; the change to the next one happens quickly in between. */
        fun settled(roll: Float): Float {
            val scene = floor(roll + 0.5f)
            val off = roll - scene
            return scene + sign(off) * 0.5f * (2f * abs(off)).pow(1.7f)
        }
    }
}

/** Fork (22 Dec): where each picture of the film roll goes, for up to [Side] scenes each side. */
internal class SeekPreviewRollLayout {
    /** Middle of each picture from the big one's place, and its width, for scene (roll's nearest + i - [Side]). */
    val centre = FloatArray(Count)
    val width = FloatArray(Count)
    private val spot = FloatArray(Count + 2)

    /** [sizes]: widths of the middle picture and the 1st, 2nd and 3rd beside it. */
    fun place(roll: Float, open: Float, sizes: FloatArray, gap: Float) {
        val nearest = nearestScene(roll)
        val first = nearest - Side - 1
        // Each picture next to the last one with an even gap, at the width it has right now.
        spot[0] = 0f
        for (i in 1 until spot.size) {
            spot[i] = spot[i - 1] + wide(first + i - 1 - roll, sizes) / 2f + gap + wide(first + i - roll, sizes) / 2f
        }
        val low = floor(roll).toInt() - first
        val part = roll - floor(roll)
        val middle = spot[low] + (spot[low + 1] - spot[low]) * part
        for (i in 0 until Count) {
            val from = if (i == Side) sizes[0] else sizes[0] * 0.8f
            width[i] = from + (wide(first + 1 + i - roll, sizes) - from) * open
            centre[i] = (spot[i + 1] - middle) * open
        }
    }

    private fun wide(distance: Float, sizes: FloatArray): Float {
        val d = abs(distance)
        val i = d.toInt()
        return if (i >= sizes.size - 1) sizes.last() else sizes[i] + (sizes[i + 1] - sizes[i]) * (d - i)
    }

    companion object {
        const val Side = 3
        const val Count = Side * 2 + 1
    }
}

internal fun nearestScene(roll: Float): Int = floor(roll + 0.5f).toInt()
