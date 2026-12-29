package suwayomi.tachidesk.server.database

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import de.neonew.exposed.migrations.loadMigrationsFrom
import de.neonew.exposed.migrations.runMigrations
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.ExperimentalKeywordApi
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.types.DatabaseType
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.ServerConfig
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.util.ExitCode
import suwayomi.tachidesk.server.util.shutdownApp
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.sql.Connection
import java.sql.DriverManager
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

object DBManager {
    var db: Database? = null
        private set

    @Volatile
    private var hikariDataSource: HikariDataSource? = null

    private fun createHikariDataSource(): HikariDataSource {
        val applicationDirs = Injekt.get<ApplicationDirs>()
        val config =
            HikariConfig().apply {
                when (serverConfig.databaseType.value) {
                    DatabaseType.POSTGRESQL -> {
                        jdbcUrl = "jdbc:${serverConfig.databaseUrl.value}"
                        driverClassName = "org.postgresql.Driver"
                        username = serverConfig.databaseUsername.value
                        password = serverConfig.databasePassword.value
                        // PostgreSQL specific optimizations
                        addDataSourceProperty("cachePrepStmts", "true")
                        addDataSourceProperty("useServerPrepStmts", "true")
                    }

                    DatabaseType.H2 -> {
                        jdbcUrl = h2JdbcUrl(applicationDirs.dataRoot)
                        driverClassName = "org.h2.Driver"
                        // H2 specific optimizations
                        addDataSourceProperty("cachePrepStmts", "true")
                        addDataSourceProperty("prepStmtCacheSize", "25")
                        addDataSourceProperty("prepStmtCacheSqlLimit", "256")
                    }
                }

                maximumPoolSize = serverConfig.hikariMaxPoolSize.value
                minimumIdle = 2 // Keep 2 idle connections for responsiveness
                connectionTimeout = 45.seconds.inWholeMilliseconds // more tolerance for slow devices
                idleTimeout = 5.minutes.inWholeMilliseconds // close idle connections faster
                maxLifetime = 15.minutes.inWholeMilliseconds // recycle connections more often
                leakDetectionThreshold = 1.minutes.inWholeMilliseconds

                // Pool name for monitoring
                poolName = "Suwayomi-DB-Pool"
            }
        return HikariDataSource(config)
    }

    fun setupDatabase(): Database {
        // Clean up existing connections
        if (TransactionManager.currentOrNull() != null) {
            val currentDatabase = TransactionManager.currentOrNull()?.db
            if (currentDatabase != null) {
                TransactionManager.closeAndUnregister(currentDatabase)
            }
        }

        // Close the existing pool if any
        shutdown()

        if (serverConfig.databaseType.value == DatabaseType.H2) {
            storeH2CacheSize(h2JdbcUrl(Injekt.get<ApplicationDirs>().dataRoot), serverConfig.h2CacheSizeMb.value)
        }

        val dbConfig =
            DatabaseConfig {
                warnLongQueriesDuration = 500
                useNestedTransactions = true
                @OptIn(ExperimentalKeywordApi::class)
                preserveKeywordCasing = false
                defaultSchema =
                    when (serverConfig.databaseType.value) {
                        DatabaseType.POSTGRESQL -> Schema(serverConfig.databaseSchema.value)
                        DatabaseType.H2 -> null
                    }
            }

        return if (serverConfig.useHikariConnectionPool.value) {
            // Create a new HikariCP pool
            hikariDataSource = createHikariDataSource()

            return Database
                .connect(hikariDataSource!!, databaseConfig = dbConfig)
        } else {
            when (serverConfig.databaseType.value) {
                DatabaseType.POSTGRESQL -> {
                    Database.connect(
                        "jdbc:${serverConfig.databaseUrl.value}",
                        "org.postgresql.Driver",
                        user = serverConfig.databaseUsername.value,
                        password = serverConfig.databasePassword.value,
                        databaseConfig = dbConfig,
                    )
                }

                DatabaseType.H2 -> {
                    Database.connect(
                        h2JdbcUrl(Injekt.get<ApplicationDirs>().dataRoot),
                        "org.h2.Driver",
                        databaseConfig = dbConfig,
                    )
                }
            }
        }.also { db = it }
    }

    fun shutdown() {
        hikariDataSource?.close()
        hikariDataSource = null
    }

    fun getPoolStats(): String? =
        hikariDataSource?.let { ds ->
            "DB Pool Stats - Active: ${ds.hikariPoolMXBean.activeConnections}, " +
                "Idle: ${ds.hikariPoolMXBean.idleConnections}, " +
                "Waiting: ${ds.hikariPoolMXBean.threadsAwaitingConnection}"
        }

    val format = Json { prettyPrint = false }

    fun h2JdbcUrl(dataRoot: String): String = "jdbc:h2:$dataRoot/database"

    /**
     * Stores a positive [cacheSizeMb] as H2's page cache size, once, before the pool opens; 0 leaves the stored
     * size alone. H2 keeps CACHE_SIZE in the database, so it holds for every later connection.
     *
     * It must not go in the URL: H2 runs URL settings again on each new connection, and setting the cache size
     * empties the cache, so the pool's connection turnover threw the warm cache away every few minutes.
     */
    fun storeH2CacheSize(
        url: String,
        cacheSizeMb: Int,
    ) {
        if (cacheSizeMb <= 0) return
        try {
            DriverManager.getConnection(url).use { applyH2CacheSize(it, cacheSizeMb) }
        } catch (e: Exception) {
            logger.warn(e) { "Could not set the H2 cache size to $cacheSizeMb MB" }
        }
    }

    /** Sets CACHE_SIZE only when it differs from the stored value, since setting it empties the cache. */
    fun applyH2CacheSize(
        connection: Connection,
        cacheSizeMb: Int,
    ) {
        val wantedKb = cacheSizeMb * 1024
        connection.createStatement().use { statement ->
            val storedKb =
                statement
                    .executeQuery("SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'CACHE_SIZE'")
                    .use { rows -> if (rows.next()) rows.getString(1).toIntOrNull() else null }
            if (storedKb != wantedKb) {
                statement.execute("SET CACHE_SIZE $wantedKb")
                logger.info { "H2 cache size set to $cacheSizeMb MB (was ${storedKb?.let { "${it / 1024} MB" } ?: "unset"})" }
            }
        }
    }
}

private val logger = KotlinLogging.logger {}

fun databaseUp(givenDb: Database? = null) {
    val db =
        givenDb
            ?: try {
                DBManager.setupDatabase()
            } catch (e: Exception) {
                logger.error(e) { "Failed to setup Database" }
                return
            }

    logger.info {
        "Using ${db.vendor} database version ${db.version}"
    }

    // Log pool statistics
    DBManager.getPoolStats()?.let { stats ->
        logger.debug { "HikariCP initialized: $stats" }
    }

    // Add shutdown hook to properly close HikariCP pool
    Runtime.getRuntime().addShutdownHook(
        Thread {
            logger.debug { "Shutting down HikariCP connection pool..." }
            DBManager.shutdown()
        },
    )

    try {
        if (serverConfig.databaseType.value == DatabaseType.POSTGRESQL) {
            transaction {
                val schema =
                    Schema(
                        serverConfig.databaseSchema.value,
                        serverConfig.databaseUsername.value.takeIf { it.isNotBlank() },
                    )
                SchemaUtils.createSchema(schema)
            }
        }
        val migrations = loadMigrationsFrom("suwayomi.tachidesk.server.database.migration", ServerConfig::class.java)
        runMigrations(migrations)
    } catch (e: Exception) {
        logger.error(e) { "Error up-to-database migration" }
        shutdownApp(ExitCode.DbMigrationFailure)
    }
}
