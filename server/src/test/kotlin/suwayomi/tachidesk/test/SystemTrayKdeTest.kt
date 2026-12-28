package suwayomi.tachidesk.test

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

class SystemTrayKdeTest {
    @Test
    fun `KDE on Linux forces AppIndicator and avoids AutoDetect NoSuchMethodError`() {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        val process =
            ProcessBuilder(
                javaBin,
                "-Djava.awt.headless=true",
                "-cp",
                classpath,
                "suwayomi.tachidesk.test.SystemTrayProbe",
            ).apply {
                environment()["XDG_CURRENT_DESKTOP"] = "KDE"
                redirectErrorStream(true)
            }.start()

        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
        }
        val output = process.inputStream.bufferedReader().readText()

        assertTrue(finished, "probe timed out:\n$output")
        assertEquals(0, process.exitValue(), output)
        assertTrue(output.contains("FORCE_TRAY_TYPE=AppIndicator"), output)
        assertTrue(output.contains("TRAY="), output)
    }
}
