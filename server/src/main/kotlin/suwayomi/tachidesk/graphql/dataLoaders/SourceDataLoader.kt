/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.graphql.dataLoaders

import com.expediagroup.graphql.dataloader.KotlinDataLoader
import graphql.GraphQLContext
import org.dataloader.DataLoader
import org.dataloader.DataLoaderFactory
import org.jetbrains.exposed.v1.core.Slf4jSqlDebugLogger
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import suwayomi.tachidesk.graphql.server.getAttribute
import suwayomi.tachidesk.graphql.server.primitives.inIds
import suwayomi.tachidesk.graphql.types.SourceNodeList
import suwayomi.tachidesk.graphql.types.SourceNodeList.Companion.toNodeList
import suwayomi.tachidesk.graphql.types.SourceType
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.manga.model.table.isVisibleToUser
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission
import suwayomi.tachidesk.server.user.requireUser

class SourceDataLoader : KotlinDataLoader<Long, SourceType> {
    override val dataLoaderName = "SourceDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Long, SourceType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val user = graphQLContext.getAttribute(Attribute.TachideskUser)
                val userId = user.requireUser()
                val canViewPrivate = user.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
                suspendTransaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .innerJoin(SourceTable)
                            .selectAll()
                            .where { SourceTable.id inIds ids }
                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() }
                    }
                    val source =
                        query
                            .mapNotNull { SourceType(it) }
                            .associateBy { it.id }
                    ids.map { source[it] }
                }
            }
        }
}

class SourcesForExtensionDataLoader : KotlinDataLoader<String, SourceNodeList> {
    override val dataLoaderName = "SourcesForExtensionDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<String, SourceNodeList> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val user = graphQLContext.getAttribute(Attribute.TachideskUser)
                val userId = user.requireUser()
                val canViewPrivate = user.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
                suspendTransaction {
                    addLogger(Slf4jSqlDebugLogger)

                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .innerJoin(SourceTable)
                            .selectAll()
                            .where { ExtensionTable.pkgName inList ids }
                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() }
                    }
                    val sourcesByExtensionPkg =
                        query
                            .map { Pair(it[ExtensionTable.pkgName], SourceType(it)) }
                            .groupBy { it.first }
                            .mapValues { it.value.mapNotNull { pair -> pair.second } }

                    ids.map { (sourcesByExtensionPkg[it] ?: emptyList()).toNodeList() }
                }
            }
        }
}
