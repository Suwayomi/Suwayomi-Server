package suwayomi.tachidesk.server.database

import org.h2.engine.SessionLocal
import org.h2.jdbc.JdbcConnection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

class H2CacheSizeTest {
    @TempDir
    lateinit var dir: Path

    private val url by lazy { DBManager.h2JdbcUrl(dir.toString().replace('\\', '/')) }

    private fun cacheMb(): Int =
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement
                    .executeQuery("SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'info.CACHE_MAX_SIZE'")
                    .use { rows ->
                        rows.next()
                        rows.getString(1).toInt()
                    }
            }
        }

    private fun Connection.cacheUsedMb(): Long =
        ((this as JdbcConnection).session as SessionLocal)
            .database.store.mvStore.cacheSizeUsed
            .toLong()

    private fun Connection.fillTable() {
        createStatement().use {
            it.execute("CREATE TABLE T(ID INT PRIMARY KEY, V VARCHAR)")
            it.execute("INSERT INTO T SELECT X, REPEAT('x', 500) FROM SYSTEM_RANGE(1, 100000)")
        }
    }

    private fun Connection.scanTable() {
        createStatement().use { it.executeQuery("SELECT SUM(LENGTH(V)) FROM T").use { rows -> rows.next() } }
    }

    @Test
    fun `the size is stored in the database and 0 leaves it alone`() {
        assertEquals(16, cacheMb(), "H2's own default")

        DBManager.storeH2CacheSize(url, 64)
        assertEquals(64, cacheMb())

        DBManager.storeH2CacheSize(url, 0)
        assertEquals(64, cacheMb(), "stored in the database")

        DBManager.storeH2CacheSize(url, 32)
        assertEquals(32, cacheMb())
    }

    @Test
    fun `a new connection keeps the warm cache`() {
        DBManager.storeH2CacheSize(url, 64)
        DriverManager.getConnection(url).use { pooled ->
            pooled.fillTable()
            pooled.scanTable()
            val warm = pooled.cacheUsedMb()
            assertTrue(warm > 16, "the scan fills the cache beyond H2's default, got $warm MB")

            DriverManager.getConnection(url).use { }
            DBManager.storeH2CacheSize(url, 64)

            assertEquals(warm, pooled.cacheUsedMb())
        }
    }
}
