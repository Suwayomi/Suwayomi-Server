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
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.server.getAttribute
import suwayomi.tachidesk.graphql.server.primitives.inIds
import suwayomi.tachidesk.graphql.types.ExtensionType
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.manga.model.table.hasStoreListing
import suwayomi.tachidesk.manga.model.table.isVisibleToUser
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission
import suwayomi.tachidesk.server.user.requireUser

class ExtensionDataLoader : KotlinDataLoader<String, ExtensionType> {
    override val dataLoaderName = "ExtensionDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<String, ExtensionType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val user = graphQLContext.getAttribute(Attribute.TachideskUser)
                val userId = user.requireUser()
                val canViewPrivate = user.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ExtensionTable.pkgName inList ids }
                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() or ExtensionTable.hasStoreListing() }
                    }
                    val extensions = query.map { ExtensionType(it, canViewPrivate) }.associateBy { it.pkgName }
                    ids.map { extensions[it] }
                }
            }
        }
}

class ExtensionForSourceDataLoader : KotlinDataLoader<Long, ExtensionType> {
    override val dataLoaderName = "ExtensionForSourceDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Long, ExtensionType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val user = graphQLContext.getAttribute(Attribute.TachideskUser)
                val userId = user.requireUser()
                val canViewPrivate = user.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .innerJoin(SourceTable)
                            .selectAll()
                            .where { SourceTable.id inIds ids }
                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() or ExtensionTable.hasStoreListing() }
                    }
                    val extensions =
                        query
                            .toList()
                            .associate { it[SourceTable.id].value to ExtensionType(it, canViewPrivate) }
                    ids.map { extensions[it] }
                }
            }
        }
}
