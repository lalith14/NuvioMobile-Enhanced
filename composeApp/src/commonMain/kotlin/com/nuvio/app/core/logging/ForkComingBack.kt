package com.nuvio.app.core.logging

/**
 * Fork (26 Dec): coming back from another app or the notifications. The iPhone player says in one line how it went
 * ("back after 49 s: video kept, should be paused, is paused, 0.6 s, loading no, download rest still on"); this puts
 * it in the check list.
 */
internal object ForkComingBack {
    const val Tag = "Player/ComingBack"
    private const val KeepSeconds = 5 * 60

    private val Back = Regex(
        "^(?:back after (\\d+) s: (video kept|video dropped|loaded fresh)|play after coming back), " +
            "should be (playing|paused), is (playing|paused|standing still), ([\\d.]+) s, loading (yes|no), " +
            "download rest (still on|went off|not used)$",
    )

    fun judge(line: String) {
        val (away, video, wanted, after, took, loading, rest) = Back.find(line)?.destructured ?: return
        val seconds = took.toDoubleOrNull() ?: 0.0
        when {
            wanted == "paused" && after == "playing" -> ForkChecks.wrong(ForkCheck.ComingBack, "$line (it was paused and started by itself)")
            rest == "went off" -> ForkChecks.wrong(ForkCheck.ComingBack, "$line (the download rest should stay on)")
            video == "loaded fresh" && (away.toIntOrNull() ?: 0) < KeepSeconds -> ForkChecks.wrong(ForkCheck.ComingBack, "$line (under 5 minutes)")
            video == "loaded fresh" -> ForkChecks.works(ForkCheck.ComingBack, "$line (over 5 minutes, so on purpose)")
            video == "video dropped" -> ForkChecks.look(ForkCheck.ComingBack, "$line (left before the film was open?)")
            after == "standing still" -> ForkChecks.wrong(ForkCheck.ComingBack, line)
            wanted == "playing" && after == "paused" -> ForkChecks.look(ForkCheck.ComingBack, "$line (paused again right away?)")
            loading == "yes" || seconds > 1.5 -> ForkChecks.look(ForkCheck.ComingBack, "$line (should be there at once)")
            else -> ForkChecks.works(ForkCheck.ComingBack, line)
        }
    }
}
