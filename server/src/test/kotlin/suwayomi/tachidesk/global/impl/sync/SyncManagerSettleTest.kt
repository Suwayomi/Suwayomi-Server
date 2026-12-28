package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpServer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.proto.ProtoBackupImport
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncManagerSettleTest : ApplicationTest() {
    private var userId = 0
    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }

    @BeforeEach
    fun setUp() {
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_settle"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiEnabled, true)
        preferences
            .edit()
            .putInt("sync_schema_$userId", 1)
            .putLong("last_sync_timestamp_$userId", 1L)
            .putLong("last_pushed_at_$userId", 10)
            .putBoolean("full_sync_requested_$userId", true)
            .apply()
        mockkObject(SyncYomiSyncService)
        coEvery { SyncYomiSyncService.needsFullSync(any()) } returns false
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        userSettings.resetAll(userId)
        preferences.edit().clear().apply()
        clearTables(MangaTable)
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    private fun answerWithManga(fullRequested: Boolean = false) {
        val remote = Backup(backupManga = listOf(BackupManga(source = 1, url = "remote", title = "remote", version = 1)))
        coEvery { SyncYomiSyncService.doSync(any(), any(), any(), any(), any()) } returns
            SyncYomiSyncService.SyncResult(remote, changed = true, protocolV2 = true, fullRequested = fullRequested)
    }

    private fun syncAndWait(): SyncManager.SyncState? {
        SyncManager.syncStates.remove(userId)
        SyncManager.startSync(userId)
        val deadline = System.currentTimeMillis() + 10_000
        while (
            SyncManager.lastSyncState(userId).value !is SyncManager.SyncState.Error &&
            SyncManager.lastSyncState(userId).value !is SyncManager.SyncState.Success &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        return SyncManager.lastSyncState(userId).value
    }

    private fun fullRequested() = preferences.getBoolean("full_sync_requested_$userId", false)

    private fun lastPushedAt() = preferences.getLong("last_pushed_at_$userId", 0)

    @Test
    fun `a restore that ends in failure is a failed sync that keeps a full sync requested`() {
        answerWithManga()
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any()) } returns "failing"
        every { ProtoBackupImport.getRestoreState("failing") } returns ProtoBackupImport.BackupRestoreState.Failure

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Error>(state)
        assertTrue(fullRequested())
        assertEquals(10, lastPushedAt())
    }

    @Test
    fun `a restore that throws is a failed sync that keeps a full sync requested`() {
        answerWithManga()
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any()) } throws IllegalStateException("boom")

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Error>(state)
        assertTrue(fullRequested())
        assertEquals(10, lastPushedAt())
    }

    @Test
    fun `a restore whose state has vanished is a failed sync and not a wait that never ends`() {
        answerWithManga()
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any()) } returns "vanished"
        every { ProtoBackupImport.getRestoreState("vanished") } returns null

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Error>(state)
        assertTrue(fullRequested())
        assertEquals(10, lastPushedAt())
    }

    @Test
    fun `an applied answer settles the full sync request of the server and advances the push time`() {
        answerWithManga(fullRequested = false)
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any()) } returns "applied"
        every { ProtoBackupImport.getRestoreState("applied") } returns ProtoBackupImport.BackupRestoreState.Success

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Success>(state)
        assertFalse(fullRequested())
        assertTrue(lastPushedAt() > 10)
    }

    @Test
    fun `an answer with nothing new settles the full sync request of the server`() {
        coEvery { SyncYomiSyncService.doSync(any(), any(), any(), any(), any()) } returns
            SyncYomiSyncService.SyncResult(Backup(), changed = false, protocolV2 = true, fullRequested = false)

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Success>(state)
        assertFalse(fullRequested())
    }

    @Test
    fun `a server that asks for a full sync keeps it requested after an applied answer`() {
        preferences.edit().putBoolean("full_sync_requested_$userId", false).apply()
        answerWithManga(fullRequested = true)
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any()) } returns "applied"
        every { ProtoBackupImport.getRestoreState("applied") } returns ProtoBackupImport.BackupRestoreState.Success

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Success>(state)
        assertTrue(fullRequested())
    }

    @Test
    fun `a v1 sync whose restore fails is a failed sync`() {
        val remote = Backup(backupManga = listOf(BackupManga(source = 1, url = "remote", title = "remote", version = 1)))
        coEvery { SyncYomiSyncService.doSync(any(), any(), any(), any(), any()) } returns
            SyncYomiSyncService.SyncResult(remote, changed = true, protocolV2 = false)
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any()) } returns "failing"
        every { ProtoBackupImport.getRestoreState("failing") } returns ProtoBackupImport.BackupRestoreState.Failure

        val state = syncAndWait()

        assertIs<SyncManager.SyncState.Error>(state)
        assertEquals(10, lastPushedAt())
    }

    @Test
    fun `a merge records a full sync as requested until its answer is applied whatever the server asks`() {
        unmockkObject(SyncYomiSyncService)
        preferences.edit().putBoolean("full_sync_requested_$userId", false).apply()
        val server =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { exchange ->
                    val body =
                        when (exchange.requestURI.path) {
                            "/api/sync/v2/merge" -> ProtoBuf.encodeToByteArray(Backup.serializer(), Backup())
                            else -> "{}".toByteArray()
                        }
                    exchange.responseHeaders.add("X-Sync-Cursor", "9")
                    exchange.responseHeaders.add("X-Sync-Full-Requested", "false")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
        try {
            userSettings.set(userId, userConfig.syncYomiHost, "http://127.0.0.1:${server.address.port}")
            userSettings.set(userId, userConfig.syncYomiApiKey, "secret")

            val result =
                runBlocking {
                    SyncYomiSyncService.doSync(userId, SyncData(Backup()), full = false, startDate = Clock.System.now()) {}
                }

            assertFalse(result.fullRequested)
            assertTrue(fullRequested())
            assertEquals(9, SyncYomiSyncService.syncCursor(userId))
        } finally {
            server.stop(0)
        }
    }
}
