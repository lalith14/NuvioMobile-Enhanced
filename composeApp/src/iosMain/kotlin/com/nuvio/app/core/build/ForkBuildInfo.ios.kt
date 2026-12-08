package com.nuvio.app.core.build

import platform.Foundation.NSBundle

actual object ForkBuildInfo {
    // publish-ipa renames TEST builds to "Nuvio TEST" with the bundle id com.nuvio.media.test.
    actual val isTestBuild: Boolean by lazy {
        val bundle = NSBundle.mainBundle
        val id = bundle.bundleIdentifier.orEmpty()
        val name = (bundle.objectForInfoDictionaryKey("CFBundleDisplayName") as? String).orEmpty()
        id.endsWith(".test") || name.contains("TEST")
    }

    actual val versionLine: String by lazy {
        val bundle = NSBundle.mainBundle
        val version = (bundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String).orEmpty()
        val build = (bundle.objectForInfoDictionaryKey("CFBundleVersion") as? String).orEmpty()
        when {
            version.isBlank() -> build
            build.isBlank() -> version
            else -> "$version ($build)"
        }
    }

    // publish-ipa writes NuvioBuildCommit into Info.plist (TEST and main).
    actual val commit: String by lazy {
        (NSBundle.mainBundle.objectForInfoDictionaryKey("NuvioBuildCommit") as? String).orEmpty()
    }
}
