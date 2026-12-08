package com.nuvio.app.core.build

actual object ForkBuildInfo {
    // TEST builds are iPhone-only in this fork.
    actual val isTestBuild: Boolean = false
    actual val versionLine: String = ""
    actual val commit: String = ""
}
