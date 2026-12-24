package suwayomi.tachidesk.server

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.typesafe.config.ConfigFactory
import org.junit.jupiter.api.io.TempDir
import suwayomi.tachidesk.server.settings.SettingsRegistry
import xyz.nulldev.ts.config.CONFIG_PREFIX
import xyz.nulldev.ts.config.ConfigManager
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The reference config rebuild in [ConfigManager.updateUserConfig] drops one-dot keys that are not
 * in the reference, so migration is the only thing carrying the credentials over.
 */
class ConfigMigrationTest {
    @Test
    fun legacyBasicAuthIsMigratedToAuthSettings(
        @TempDir dataRoot: Path,
    ) {
        val confFile = dataRoot.resolve("server.conf").toFile()
        confFile.writeText(
            """
            server.basicAuthEnabled = true
            server.basicAuthUsername = "admin"
            server.basicAuthPassword = "changeme"
            """.trimIndent(),
        )

        val rootDirKey = "$CONFIG_PREFIX.server.rootDir"
        val previousRootDir = System.getProperty(rootDirKey)
        System.setProperty(rootDirKey, dataRoot.toFile().absolutePath)
        try {
            // ServerConfig construction registers the settings, and a repeated protoNumber fails
            SettingsRegistry.clear()
            val configManager = object : ConfigManager() {}
            ServerConfig.register { configManager.config }

            migrateUserConfig(configManager)

            val migrated = ConfigFactory.parseFile(confFile)
            assertEquals("BASIC_AUTH", migrated.getString("server.authMode"))
            assertEquals("admin", migrated.getString("server.authUsername"))
            assertEquals("changeme", migrated.getString("server.authPassword"))
            assertFalse(migrated.hasPath("server.basicAuthEnabled"))
            assertFalse(migrated.hasPath("server.basicAuthUsername"))
            assertFalse(migrated.hasPath("server.basicAuthPassword"))
        } finally {
            if (previousRootDir == null) {
                System.clearProperty(rootDirKey)
            } else {
                System.setProperty(rootDirKey, previousRootDir)
            }
        }
    }
}
