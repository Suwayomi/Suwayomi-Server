package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpServer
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
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupSource
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncUnnamedSourcesTest : ApplicationTest() {
    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }
    private val uploads = mutableListOf<Backup>()
    private var userId = 0
    private lateinit var server: HttpServer

    private fun mergingServer() =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                if (exchange.requestURI.path == "/api/sync/v2/merge") {
                    uploads += ProtoBuf.decodeFromByteArray(Backup.serializer(), GZIPInputStream(exchange.requestBody).readBytes())
                }
                val body = ProtoBuf.encodeToByteArray(Backup.serializer(), Backup(backupSources = listOf(BackupSource("Kept", 9))))
                exchange.responseHeaders.add("X-Sync-Cursor", "1")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }

    @BeforeEach
    fun setUp() {
        uploads.clear()
        server = mergingServer().apply { start() }
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_unnamed_sources"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiHost, "http://127.0.0.1:${server.address.port}")
        userSettings.set(userId, userConfig.syncYomiApiKey, "key")
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        userSettings.resetAll(userId)
        preferences
            .edit()
            .apply {
                preferences.all.keys
                    .filter { it.endsWith("_$userId") }
                    .forEach { remove(it) }
            }.apply()
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    @Test
    fun `a source this server cannot name is not uploaded to a server that merges`() {
        val named = BackupSource("Example", 1)
        val local = Backup(backupSources = listOf(named, BackupSource("", 2)))

        val result = runBlocking { SyncYomiSyncService.doSync(userId, SyncData(local), full = true, startDate = Clock.System.now()) {} }

        assertEquals(listOf(named), uploads.single().backupSources)
        assertEquals(listOf(BackupSource("Kept", 9)), result.backup?.backupSources)
    }

    @Test
    fun `a source this server cannot name keeps the name another device gave when the client merges`() {
        val local = Backup(backupSources = listOf(BackupSource("", 1), BackupSource("Local", 2), BackupSource("", 3)))
        val remote = Backup(backupSources = listOf(BackupSource("Remote", 1), BackupSource("Remote", 2)))

        val merged = SyncYomiSyncService.mergeSyncData(userId, SyncData(local), SyncData(remote))

        assertEquals(
            listOf(BackupSource("Remote", 1), BackupSource("Local", 2), BackupSource("", 3)),
            merged.backup?.backupSources,
        )
    }
}
