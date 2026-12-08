package com.nuvio.app.core.build

import com.nuvio.app.core.logging.InAppLogger

/** Fork: which app this is. TEST builds ("Nuvio TEST", com.nuvio.media.test) get fuller debugging. */
expect object ForkBuildInfo {
    val isTestBuild: Boolean

    /** Version and build number, e.g. "1.1.0-beta.5 (163)". Empty if unknown. */
    val versionLine: String

    /** Git commit the app was built from (written into the app when it is published). Empty if unknown. */
    val commit: String
}

private var buildLineLogged = false

/** Fork: one "Build" line per app start, so Debug Logs show exactly which build is being tested. */
fun logForkBuildOnce() {
    if (buildLineLogged) return
    buildLineLogged = true
    val app = if (ForkBuildInfo.isTestBuild) "Nuvio TEST" else "Nuvio Enhanced"
    val version = ForkBuildInfo.versionLine.ifBlank { "version unknown" }
    val commit = ForkBuildInfo.commit.take(9).ifBlank { "unknown (built before this was added)" }
    InAppLogger.info("Build", "$app $version, built from commit $commit")
}
