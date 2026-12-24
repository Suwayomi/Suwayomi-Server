package suwayomi.tachidesk.test

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlin.system.exitProcess
import dorkbox.systemTray.SystemTray as DorkboxSystemTray
import suwayomi.tachidesk.server.util.SystemTray as SuwayomiSystemTray

object SystemTrayProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        SuwayomiSystemTray.configureTrayType()
        println("FORCE_TRAY_TYPE=${DorkboxSystemTray.FORCE_TRAY_TYPE}")

        try {
            val tray = DorkboxSystemTray.get("Suwayomi-Server-Test")
            println("TRAY=$tray")
            tray?.remove()
        } catch (e: Throwable) {
            e.printStackTrace()
            exitProcess(2)
        }
    }
}
