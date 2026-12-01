package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncFullSyncIntervalTest : ApplicationTest() {
    private var userId = 0
    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }

    @BeforeEach
    fun setUp() {
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_interval"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiHost, HOST)
        preferences
            .edit()
            .putString("v2_probed_host_$userId", HOST)
            .putBoolean("server_supports_v2_$userId", true)
            .putLong("sync_cursor_$userId", 5)
            .apply()
    }

    @AfterEach
    fun tearDown() {
        userSettings.resetAll(userId)
        preferences.edit().clear().apply()
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    private fun lastFullSync(ago: Duration) {
        preferences.edit().putLong("last_full_sync_$userId", (Clock.System.now() - ago).toEpochMilliseconds()).apply()
    }

    @Test
    fun `a full sync from a day ago is not due again`() =
        runTest {
            lastFullSync(ago = 25.hours)

            assertFalse(SyncYomiSyncService.needsFullSync(userId))
        }

    @Test
    fun `a full sync from six days ago is not due`() =
        runTest {
            lastFullSync(ago = 6.days)

            assertFalse(SyncYomiSyncService.needsFullSync(userId))
        }

    @Test
    fun `a full sync from eight days ago is due`() =
        runTest {
            lastFullSync(ago = 8.days)

            assertTrue(SyncYomiSyncService.needsFullSync(userId))
        }

    private companion object {
        const val HOST = "http://sync.example"
    }
}
