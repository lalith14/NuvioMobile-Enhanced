package com.nuvio.app.core.logging

import com.nuvio.app.features.player.NuvioPlayerBridgeFactory

internal actual fun forkPhoneReading(): String? = NuvioPlayerBridgeFactory.phoneReading()
