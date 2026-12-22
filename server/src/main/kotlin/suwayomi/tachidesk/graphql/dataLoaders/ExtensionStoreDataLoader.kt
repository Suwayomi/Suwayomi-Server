package suwayomi.tachidesk.graphql.dataLoaders

import com.expediagroup.graphql.dataloader.KotlinDataLoader
import graphql.GraphQLContext
import org.dataloader.DataLoader
import org.dataloader.DataLoaderFactory
import org.jetbrains.exposed.v1.core.Slf4jSqlDebugLogger
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.server.getAttribute
import suwayomi.tachidesk.graphql.types.ExtensionNodeList
import suwayomi.tachidesk.graphql.types.ExtensionNodeList.Companion.toNodeList
import suwayomi.tachidesk.graphql.types.ExtensionStoreType
import suwayomi.tachidesk.graphql.types.ExtensionType
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.model.table.ExtensionStoreTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.requireUser

class ExtensionStoreDataLoader : KotlinDataLoader<String, ExtensionStoreType> {
    override val dataLoaderName = "ExtensionStoreDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<String, ExtensionStoreType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val extensionStoreByIndexUrl =
                        ExtensionStoreTable
                            .selectAll()
                            .where { ExtensionStoreTable.indexUrl inList ids }
                            .map { ExtensionStoreType(it) }
                            .associateBy { it.indexUrl }
                    ids.map { extensionStoreByIndexUrl[it] }
                }
            }
        }
}

class ExtensionsForExtensionStore : KotlinDataLoader<String, ExtensionNodeList> {
    override val dataLoaderName = "ExtensionsForExtensionStore"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<String, ExtensionNodeList> =
        DataLoaderFactory.newDataLoader<String, ExtensionNodeList> { ids ->
            future {
                val userId = graphQLContext.getAttribute(Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val types =
                        ExtensionTable
                            .selectAll()
                            .where { ExtensionTable.storeIndexUrl inList ids }
                            .map { ExtensionType(it) }
                    val extensionByIndexUrl =
                        ExtensionType
                            .visibleTo(userId, types)
                            .filterNotNull()
                            .groupBy { it.storeIndexUrl }
                    ids.map { (extensionByIndexUrl[it] ?: emptyList()).toNodeList() }
                }
            }
        }
}

class ExtensionCountForExtensionStore : KotlinDataLoader<String, Int> {
    override val dataLoaderName = "ExtensionCountForExtensionStore"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<String, Int> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val count = ExtensionTable.id.count()
                    val ratingOp = ExtensionVisibility.ratingOp(userId)
                    val countByIndexUrl =
                        ExtensionTable
                            .select(ExtensionTable.storeIndexUrl, count)
                            .where {
                                (ExtensionTable.storeIndexUrl inList ids) and
                                    (ExtensionVisibility.extensionOp(userId) or ExtensionType.hasStoreListingOp()) and
                                    ratingOp
                            }.groupBy(ExtensionTable.storeIndexUrl)
                            .associate { it[ExtensionTable.storeIndexUrl] to it[count].toInt() }
                    ids.map { countByIndexUrl[it] ?: 0 }
                }
            }
        }
}
