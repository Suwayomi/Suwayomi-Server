package suwayomi.tachidesk.graphql

import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.GraphQLTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class GraphQLSmokeTest : GraphQLTest() {
    @Test
    fun aboutServer() {
        val response =
            graphql(
                """
                query {
                    aboutServer {
                        name
                        version
                        buildType
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        assertNotNull(response.dataPath("aboutServer", "name"), "aboutServer.name should be present")
    }

    @Test
    fun aboutServerExposesStableInstanceIdToVisitors() {
        val query = "query { aboutServer { instanceId } }"

        val first = graphql(query, user = UserType.Visitor)
        val second = graphql(query, user = UserType.Visitor)

        first.assertNoErrors()
        second.assertNoErrors()
        val instanceId = first.dataPath("aboutServer", "instanceId") as String
        UUID.fromString(instanceId)
        assertEquals(instanceId, second.dataPath("aboutServer", "instanceId"))
    }

    @Test
    fun mangasEmpty() {
        val response =
            graphql(
                """
                query {
                    mangas {
                        totalCount
                        nodes {
                            id
                        }
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        assertNotNull(response.dataPath("mangas", "totalCount"), "mangas.totalCount should be present")
    }
}
