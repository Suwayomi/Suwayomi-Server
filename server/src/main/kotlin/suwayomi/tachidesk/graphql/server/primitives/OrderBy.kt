package suwayomi.tachidesk.graphql.server.primitives

import graphql.schema.DataFetchingEnvironment
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere

interface OrderBy<T> {
    val column: Column<*>

    fun asCursor(type: T): Cursor

    fun greater(cursor: Cursor): Op<Boolean>

    fun less(cursor: Cursor): Op<Boolean>
}

interface Order<By : OrderBy<*>> {
    val by: By
    val byType: SortOrder?
}

fun SortOrder.reversed() =
    when (this) {
        SortOrder.ASC -> SortOrder.DESC
        SortOrder.DESC -> SortOrder.ASC
        SortOrder.ASC_NULLS_FIRST -> SortOrder.DESC_NULLS_LAST
        SortOrder.ASC_NULLS_LAST -> SortOrder.DESC_NULLS_FIRST
        SortOrder.DESC_NULLS_FIRST -> SortOrder.ASC_NULLS_LAST
        SortOrder.DESC_NULLS_LAST -> SortOrder.ASC_NULLS_FIRST
    }

fun SortOrder?.maybeSwap(value: Any?): SortOrder =
    if (value != null) {
        when (this) {
            SortOrder.ASC -> SortOrder.DESC
            SortOrder.DESC -> SortOrder.ASC
            SortOrder.ASC_NULLS_FIRST -> SortOrder.DESC_NULLS_LAST
            SortOrder.DESC_NULLS_FIRST -> SortOrder.ASC_NULLS_LAST
            SortOrder.ASC_NULLS_LAST -> SortOrder.DESC_NULLS_FIRST
            SortOrder.DESC_NULLS_LAST -> SortOrder.ASC_NULLS_FIRST
            null -> SortOrder.DESC
        }
    } else {
        this ?: SortOrder.ASC
    }

fun <T> Query.applyBeforeAfter(
    before: Cursor?,
    after: Cursor?,
    orderBy: OrderBy<T>,
    orderByType: SortOrder?,
) {
    if (after != null) {
        andWhere {
            when (orderByType) {
                SortOrder.DESC, SortOrder.DESC_NULLS_FIRST, SortOrder.DESC_NULLS_LAST -> orderBy.less(after)
                null, SortOrder.ASC, SortOrder.ASC_NULLS_FIRST, SortOrder.ASC_NULLS_LAST -> orderBy.greater(after)
            }
        }
    } else if (before != null) {
        andWhere {
            when (orderByType) {
                SortOrder.DESC, SortOrder.DESC_NULLS_FIRST, SortOrder.DESC_NULLS_LAST -> orderBy.greater(before)
                null, SortOrder.ASC, SortOrder.ASC_NULLS_FIRST, SortOrder.ASC_NULLS_LAST -> orderBy.less(before)
            }
        }
    }
}

/**
 * Names the columns of an index in a sort that gives the same order without them. H2 only walks an index (and stops
 * at the limit) when the sort starts with all of its columns.
 *
 * @param prefix leading column of the index, which the query pins to a single value. Ascending in the index, while the
 * first sort is descending in it.
 * @param substitutes columns to sort by instead of the requested ones they are always equal to
 */
data class IndexOrder(
    val prefix: Column<*>,
    val substitutes: Map<Column<*>, Column<*>>,
)

fun <T : OrderBy<*>, Id : Any> Query.applySort(
    sort: List<Order<T>>,
    before: Id?,
    last: Id?,
    reverse: Boolean = false,
    index: IndexOrder? = null,
): Query {
    if (index != null && sort.isNotEmpty()) {
        val firstType = sort.first().byType.maybeSwap(last ?: before)
        this.orderBy(index.prefix to if (reverse) firstType else firstType.reversed())
    }
    sort.forEach { order ->
        val orderByColumn = index?.substitutes?.get(order.by.column) ?: order.by.column
        val orderType = order.byType.maybeSwap(last ?: before)

        val finalOrderType =
            if (reverse) {
                orderType.reversed()
            } else {
                orderType
            }

        this.orderBy(orderByColumn to finalOrderType)
    }

    return this
}

data class PaginationInfo<T : Any>(
    val total: Long,
    val firstResult: T? = null,
    val lastResult: T? = null,
)

/**
 * Which parts of the pagination info a list query's caller selected.
 *
 * The total runs a COUNT over the whole filtered set, and the bounds (for
 * `pageInfo.hasNextPage` / `hasPreviousPage`) run two more sorted queries over
 * it, each once per request whatever the page size. A client that selects
 * neither, such as a fixed window of nodes, shouldn't pay for them.
 */
data class PaginationNeeds(
    val total: Boolean,
    val bounds: Boolean,
) {
    companion object {
        fun of(dataFetchingEnvironment: DataFetchingEnvironment): PaginationNeeds {
            val selection = dataFetchingEnvironment.selectionSet
            return PaginationNeeds(
                total = selection.contains("totalCount"),
                bounds = selection.containsAnyOf("pageInfo/hasNextPage", "pageInfo/hasPreviousPage"),
            )
        }
    }
}

fun <T : OrderBy<*>, V : Any> Query.applySortAndGetPaginationInfo(
    sort: List<Order<T>>,
    before: Cursor?,
    last: Int?,
    needs: PaginationNeeds,
    index: IndexOrder? = null,
    selectValue: (resultRow: ResultRow?) -> V?,
): PaginationInfo<V> {
    val baseQuery = this.copy()

    this.applySort(sort, before, last, index = index)

    return PaginationInfo(
        total = if (needs.total) baseQuery.count() else 0,
        firstResult =
            if (needs.bounds) {
                baseQuery
                    .copy()
                    .applySort(sort, before, last, index = index)
                    .limit(1)
                    .firstOrNull()
                    ?.let(selectValue)
            } else {
                null
            },
        lastResult =
            if (needs.bounds) {
                baseQuery
                    .copy()
                    .applySort(sort, before, last, true, index)
                    .limit(1)
                    .firstOrNull()
                    ?.let(selectValue)
            } else {
                null
            },
    )
}

fun <T : OrderBy<*>, Id : Any> Query.applySortAndGetPaginationInfo(
    sort: List<Order<T>>,
    before: Cursor?,
    last: Int?,
    idColumn: Column<EntityID<Id>>,
    needs: PaginationNeeds,
    index: IndexOrder? = null,
): PaginationInfo<Id> = applySortAndGetPaginationInfo(sort, before, last, needs, index) { it?.get(idColumn)?.value }

@JvmName("greaterNotUniqueIntKey")
fun <T : Comparable<T>> greaterNotUnique(
    column: Column<T>,
    idColumn: Column<EntityID<Int>>,
    cursor: Cursor,
    toValue: (String) -> T,
): Op<Boolean> = greaterNotUniqueImpl(column, idColumn, cursor, String::toInt, toValue)

@JvmName("greaterNotUniqueLongKey")
fun <T : Comparable<T>> greaterNotUnique(
    column: Column<T>,
    idColumn: Column<EntityID<Long>>,
    cursor: Cursor,
    toValue: (String) -> T,
): Op<Boolean> = greaterNotUniqueImpl(column, idColumn, cursor, String::toLong, toValue)

@JvmName("greaterNotUniqueIntKeyIntValue")
fun greaterNotUnique(
    column: Column<EntityID<Int>>,
    idColumn: Column<EntityID<Int>>,
    cursor: Cursor,
): Op<Boolean> = greaterNotUniqueImpl(column, idColumn, cursor, String::toInt, String::toInt)

private fun <K : Comparable<K>, V : Comparable<V>> greaterNotUniqueImpl(
    column: Column<V>,
    idColumn: Column<EntityID<K>>,
    cursor: Cursor,
    toKey: (String) -> K,
    toValue: (String) -> V,
): Op<Boolean> {
    val id = toKey(cursor.value.substringBefore('-'))
    val value = toValue(cursor.value.substringAfter('-'))
    return (column greater value) or ((column eq value) and (idColumn greater id))
}

@JvmName("greaterNotUniqueEntityValue")
private fun <K : Comparable<K>, V : Comparable<V>> greaterNotUniqueImpl(
    column: Column<EntityID<V>>,
    idColumn: Column<EntityID<K>>,
    cursor: Cursor,
    toKey: (String) -> K,
    toValue: (String) -> V,
): Op<Boolean> {
    val id = toKey(cursor.value.substringBefore('-'))
    val value = toValue(cursor.value.substringAfter('-'))
    return (column greater value) or ((column eq value) and (idColumn greater id))
}

@JvmName("greaterNotUniqueStringKey")
fun <T : Comparable<T>> greaterNotUnique(
    column: Column<T>,
    idColumn: Column<String>,
    cursor: Cursor,
    toValue: (String) -> T,
): Op<Boolean> {
    val id = cursor.value.substringBefore("\\-")
    val value = toValue(cursor.value.substringAfter("\\-"))
    return (column greater value) or ((column eq value) and (idColumn greater id))
}

@JvmName("lessNotUniqueIntKey")
fun <T : Comparable<T>> lessNotUnique(
    column: Column<T>,
    idColumn: Column<EntityID<Int>>,
    cursor: Cursor,
    toValue: (String) -> T,
): Op<Boolean> = lessNotUniqueImpl(column, idColumn, cursor, String::toInt, toValue)

@JvmName("lessNotUniqueLongKey")
fun <T : Comparable<T>> lessNotUnique(
    column: Column<T>,
    idColumn: Column<EntityID<Long>>,
    cursor: Cursor,
    toValue: (String) -> T,
): Op<Boolean> = lessNotUniqueImpl(column, idColumn, cursor, String::toLong, toValue)

@JvmName("lessNotUniqueIntKeyIntValue")
fun lessNotUnique(
    column: Column<EntityID<Int>>,
    idColumn: Column<EntityID<Int>>,
    cursor: Cursor,
): Op<Boolean> = lessNotUniqueImpl(column, idColumn, cursor, String::toInt, String::toInt)

private fun <K : Comparable<K>, V : Comparable<V>> lessNotUniqueImpl(
    column: Column<V>,
    idColumn: Column<EntityID<K>>,
    cursor: Cursor,
    toKey: (String) -> K,
    toValue: (String) -> V,
): Op<Boolean> {
    val id = toKey(cursor.value.substringBefore('-'))
    val value = toValue(cursor.value.substringAfter('-'))
    return (column less value) or ((column eq value) and (idColumn less id))
}

@JvmName("lessNotUniqueEntityValue")
private fun <K : Comparable<K>, V : Comparable<V>> lessNotUniqueImpl(
    column: Column<EntityID<V>>,
    idColumn: Column<EntityID<K>>,
    cursor: Cursor,
    toKey: (String) -> K,
    toValue: (String) -> V,
): Op<Boolean> {
    val id = toKey(cursor.value.substringBefore('-'))
    val value = toValue(cursor.value.substringAfter('-'))
    return (column less value) or ((column eq value) and (idColumn less id))
}

@JvmName("lessNotUniqueStringKey")
fun <T : Comparable<T>> lessNotUnique(
    column: Column<T>,
    idColumn: Column<String>,
    cursor: Cursor,
    toValue: (String) -> T,
): Op<Boolean> {
    val id = cursor.value.substringBefore("\\-")
    val value = toValue(cursor.value.substringAfter("\\-"))
    return (column less value) or ((column eq value) and (idColumn less id))
}
