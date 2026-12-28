package suwayomi.tachidesk

import kotlinx.coroutines.test.runTest
import suwayomi.tachidesk.server.util.CEFManager
import suwayomi.tachidesk.test.ApplicationTest
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.div
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class CefTest : ApplicationTest() {
    @Test
    fun downloadedJbrIsValidForJcef() =
        runTest {
            val tempDownload = Files.createTempDirectory("kcef")

            try {
                CEFManager.downloadRelease(tempDownload)
                assertTrue { CEFManager.isInstallationValid(tempDownload / "release") }
            } finally {
                tempDownload.deleteRecursively()
            }
        }
}
