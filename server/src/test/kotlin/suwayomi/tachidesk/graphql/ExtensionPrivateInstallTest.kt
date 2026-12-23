package suwayomi.tachidesk.graphql

import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.source.StubSource
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.ExtensionUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.GraphQLTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.outputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val PKG_NAME = "com.test.privateext"
private const val SOURCE_ID = 424250L

class ExtensionPrivateInstallTest : GraphQLTest() {
    private fun jar() = Injekt.get<ApplicationDirs>().extensionsRoot.let { kotlin.io.path.Path(it) / "privatetext.jar" }

    private fun seed() {
        transaction {
            val extensionId =
                ExtensionTable.insertAndGetId {
                    it[apkName] = "privatetext.apk"
                    it[name] = "Private Test Extension"
                    it[pkgName] = PKG_NAME
                    it[versionName] = "1.0"
                    it[versionCode] = 1
                    it[lang] = "en"
                    it[extensionLib] = "1.0"
                    it[contentWarning] = 0
                    it[apkUrl] = "http://localhost/privatetext.apk"
                    it[isInstalled] = true
                }
            SourceTable.insert {
                it[id] = EntityID(SOURCE_ID, SourceTable)
                it[name] = "Private Test Source"
                it[lang] = "en"
                it[extension] = extensionId
            }
        }
        jar().createParentDirectories()
        jar().outputStream().close()
    }

    private fun clean() {
        transaction {
            val rows = ExtensionTable.selectAll().where { ExtensionTable.pkgName eq PKG_NAME }
            val id = rows.first()[ExtensionTable.id].value
            ExtensionUserTable.deleteWhere { ExtensionUserTable.extension eq id }
            SourceTable.deleteWhere { SourceTable.extension eq id }
            ExtensionTable.deleteWhere { ExtensionTable.pkgName eq PKG_NAME }
        }
        jar().deleteIfExists()
    }

    private fun state() =
        transaction {
            val row = ExtensionTable.selectAll().where { ExtensionTable.pkgName eq PKG_NAME }.first()
            Triple(row[ExtensionTable.isInstalled], row[ExtensionTable.isPrivate], row[ExtensionTable.id].value)
        }

    private fun holds(id: Int) =
        transaction {
            ExtensionUserTable.selectAll().where { ExtensionUserTable.extension eq id }.map { it[ExtensionUserTable.user].value }
        }

    private fun update(
        user: UserType = admin,
        patch: Map<String, Any?>,
    ) = graphql(
        "mutation(\$input: UpdateExtensionInput!) { updateExtension(input: \$input) { extension { pkgName } } }",
        mapOf("input" to mapOf("id" to PKG_NAME, "patch" to patch)),
        user = user,
    )

    @Suppress("UNCHECKED_CAST")
    private fun query(
        user: UserType,
        root: String,
        fields: String,
        args: String = "",
    ): List<Map<String, Any?>> =
        graphql("query { $root$args { nodes { $fields } } }", user = user)
            .also { it.assertNoErrors() }
            .dataPath(root, "nodes") as List<Map<String, Any?>>

    @Test
    fun hiddenFromOtherAccounts() {
        seed()
        GetSource.registerSource(SOURCE_ID to StubSource(SOURCE_ID))
        try {
            val holder = createTestUser("privhide_a")
            val other = createTestUser("privhide_b")
            val user = UserType.User(other, listOf(UserPermission.INSTALL_EXTENSIONS))
            transaction {
                ExtensionTable.update({ ExtensionTable.pkgName eq PKG_NAME }) { it[isPrivate] = true }
                ExtensionUserTable.insert {
                    it[extension] = ExtensionTable.selectAll().where { ExtensionTable.pkgName eq PKG_NAME }.first()[ExtensionTable.id]
                    it[ExtensionUserTable.user] = EntityID(holder, UserAccountTable)
                }
            }

            val node = query(user, "extensions", "pkgName isInstalled apkName").first { it["pkgName"] == PKG_NAME }
            assertEquals(false, node["isInstalled"])
            assertEquals("", node["apkName"])
            assertTrue(query(user, "extensions", "pkgName", "(filter: {isInstalled: {in: [true]}})").none { it["pkgName"] == PKG_NAME })
            val ids = query(user, "sources", "id").map { it["id"].toString() }
            assertFalse(SOURCE_ID.toString() in ids)

            transaction { ExtensionTable.update({ ExtensionTable.pkgName eq PKG_NAME }) { it[apkUrl] = null } }
            update(user, mapOf("install" to true, "installPrivately" to false)).assertNoErrors()
            assertTrue(state().second)

            transaction {
                ExtensionTable.update({ ExtensionTable.pkgName eq PKG_NAME }) {
                    it[apkUrl] = "http://localhost/privatetext.apk"
                }
            }
            update(user, mapOf("install" to true, "installPrivately" to false)).assertNoErrors()
            assertFalse(state().second)
            assertEquals(listOf(holder), holds(state().third))
            assertEquals(true, query(user, "extensions", "pkgName isInstalled").first { it["pkgName"] == PKG_NAME }["isInstalled"])
        } finally {
            GetSource.unregisterSource(SOURCE_ID)
            clean()
        }
    }

    @Test
    fun privateInstallLifecycle() {
        seed()
        try {
            val a = createTestUser("privext_a")
            val b = createTestUser("privext_b")
            val userA = UserType.User(a, listOf(UserPermission.INSTALL_EXTENSIONS, UserPermission.UNINSTALL_EXTENSIONS))
            val userB = UserType.User(b, listOf(UserPermission.INSTALL_EXTENSIONS, UserPermission.UNINSTALL_EXTENSIONS))

            update(userA, mapOf("install" to true, "installPrivately" to true)).assertNoErrors()
            val (_, isPrivate, id) = state()
            assertFalse(isPrivate)
            assertEquals(listOf(a), holds(id))

            update(userB, mapOf("install" to true, "installPrivately" to true)).assertNoErrors()
            assertEquals(setOf(a, b), holds(id).toSet())

            update(userA, mapOf("uninstall" to true)).assertNoErrors()
            assertTrue(state().first)
            assertTrue(state().second)
            assertEquals(listOf(b), holds(id))

            val ownerNode = query(userB, "extensions", "pkgName user { isPrivateOwner }").first { it["pkgName"] == PKG_NAME }
            assertEquals(true, (ownerNode["user"] as Map<*, *>)["isPrivateOwner"])

            val c = createTestUser("privext_c")
            val userC = UserType.User(c, listOf(UserPermission.INSTALL_EXTENSIONS, UserPermission.VIEW_PRIVATE_EXTENSIONS))
            val viewerNode = query(userC, "extensions", "pkgName user { isPrivateOwner }").first { it["pkgName"] == PKG_NAME }
            assertEquals(false, (viewerNode["user"] as Map<*, *>)["isPrivateOwner"])

            update(userB, mapOf("install" to true, "installPrivately" to false)).assertNoErrors()
            val publicNode = query(userB, "extensions", "pkgName user { isPrivateOwner }").first { it["pkgName"] == PKG_NAME }
            assertEquals(false, (publicNode["user"] as Map<*, *>)["isPrivateOwner"])

            update(patch = mapOf("uninstall" to true)).assertNoErrors()
            assertFalse(state().first)
            assertEquals(emptyList(), holds(id))
            assertFalse(jar().exists())

            clean()
            seed()
            transaction {
                ExtensionTable.update({ ExtensionTable.pkgName eq PKG_NAME }) { it[ExtensionTable.isPrivate] = true }
                ExtensionUserTable.insert {
                    it[extension] = ExtensionTable.selectAll().where { ExtensionTable.pkgName eq PKG_NAME }.first()[ExtensionTable.id]
                    it[ExtensionUserTable.user] = EntityID(a, UserAccountTable)
                }
            }
            graphql(
                "mutation(\$input: DeleteUserInput!) { deleteUser(input: \$input) { clientMutationId } }",
                mapOf("input" to mapOf("userId" to a)),
            ).assertNoErrors()
            assertFalse(state().first)
            assertEquals(0L, transaction { SourceTable.selectAll().where { SourceTable.id eq SOURCE_ID }.count() })
            assertFalse(jar().exists())
        } finally {
            clean()
        }
    }
}
