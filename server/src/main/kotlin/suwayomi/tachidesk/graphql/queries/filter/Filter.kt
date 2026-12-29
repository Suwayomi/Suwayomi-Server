package suwayomi.tachidesk.graphql.queries.filter

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ComparisonOp
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.LikePattern
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.andIfNotNull
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.notLike
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.core.upperCase
import org.jetbrains.exposed.v1.core.wrap
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.server.user.UserPermission

class ILikeEscapeOp(
    expr1: Expression<*>,
    expr2: Expression<*>,
    like: Boolean,
    val escapeChar: Char?,
) : ComparisonOp(
        expr1,
        expr2,
        if (like) "ILIKE" else "NOT ILIKE",
    ) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        super.toQueryBuilder(queryBuilder)
        if (escapeChar != null) {
            with(queryBuilder) {
                +" ESCAPE "
                +stringParam(escapeChar.toString())
            }
        }
    }

    companion object {
        fun <T : String?> iLike(
            expression: Expression<T>,
            pattern: String,
        ): ILikeEscapeOp = iLike(expression, LikePattern(pattern))

        fun <T : String?> iNotLike(
            expression: Expression<T>,
            pattern: String,
        ): ILikeEscapeOp = iNotLike(expression, LikePattern(pattern))

        fun <T : String?> iLike(
            expression: Expression<T>,
            pattern: LikePattern,
        ): ILikeEscapeOp =
            ILikeEscapeOp(
                expression,
                stringParam(pattern.pattern),
                true,
                pattern.escapeChar,
            )

        fun <T : String?> iNotLike(
            expression: Expression<T>,
            pattern: LikePattern,
        ): ILikeEscapeOp =
            ILikeEscapeOp(
                expression,
                stringParam(pattern.pattern),
                false,
                pattern.escapeChar,
            )
    }
}

class DistinctFromOp(
    expr1: Expression<*>,
    expr2: Expression<*>,
    not: Boolean,
) : ComparisonOp(
        expr1,
        expr2,
        if (not) "IS NOT DISTINCT FROM" else "IS DISTINCT FROM",
    ) {
    companion object {
        fun <T> distinctFrom(
            expression: ExpressionWithColumnType<T>,
            t: T,
        ): DistinctFromOp =
            DistinctFromOp(
                expression,
                expression.wrap(t),
                false,
            )

        fun <T> notDistinctFrom(
            expression: ExpressionWithColumnType<T>,
            t: T,
        ): DistinctFromOp =
            DistinctFromOp(
                expression,
                expression.wrap(t),
                true,
            )

        fun <T : Comparable<T>> distinctFrom(
            expression: ExpressionWithColumnType<EntityID<T>>,
            t: T,
        ): DistinctFromOp =
            DistinctFromOp(
                expression,
                expression.wrap(t),
                false,
            )

        fun <T : Comparable<T>> notDistinctFrom(
            expression: ExpressionWithColumnType<EntityID<T>>,
            t: T,
        ): DistinctFromOp =
            DistinctFromOp(
                expression,
                expression.wrap(t),
                true,
            )
    }
}

interface HasGetOp<T> {
    fun getOp(value: T): Op<Boolean>?
}

fun <T> Query.applyOps(
    value: T,
    vararg ops: HasGetOp<T>?,
): Query {
    ops.mapNotNull { it?.getOp(value) }.forEach {
        andWhere { it }
    }

    return this
}

interface Filter<T : Filter<T, V>, V> : HasGetOp<V> {
    val and: List<T>?
    val or: List<T>?
    val not: T?

    fun getOpList(value: V): List<Op<Boolean>>

    override fun getOp(value: V): Op<Boolean>? {
        var op: Op<Boolean>? = null

        fun newOp(
            otherOp: Op<Boolean>?,
            operator: (Op<Boolean>, Op<Boolean>) -> Op<Boolean>,
        ) {
            when {
                op == null && otherOp == null -> Unit
                op == null && otherOp != null -> op = otherOp
                op != null && otherOp == null -> Unit
                op != null && otherOp != null -> op = operator(op!!, otherOp)
            }
        }

        fun andOp(andOp: Op<Boolean>?) {
            newOp(andOp, Op<Boolean>::and)
        }

        fun orOp(orOp: Op<Boolean>?) {
            newOp(orOp, Op<Boolean>::or)
        }
        getOpList(value).forEach {
            andOp(it)
        }
        and?.forEach {
            andOp(it.getOp(value))
        }
        or?.forEach {
            orOp(it.getOp(value))
        }
        if (not != null) {
            andOp(not!!.getOp(value)?.let(::not))
        }
        return op
    }
}

interface ScalarFilter<T> {
    val isNull: Boolean?
    val equalTo: T?
    val notEqualTo: T?
    val notEqualToAll: List<T>?
    val notEqualToAny: List<T>?
    val distinctFrom: T?
    val distinctFromAll: List<T>?
    val distinctFromAny: List<T>?
    val notDistinctFrom: T?

    @Suppress("ktlint:standard:property-naming")
    val `in`: List<T>?
    val notIn: List<T>?
}

interface ComparableScalarFilter<T : Comparable<T>?> : ScalarFilter<T> {
    val lessThan: T?
    val lessThanOrEqualTo: T?
    val greaterThan: T?
    val greaterThanOrEqualTo: T?
}

interface ListScalarFilter<T, R : List<T>> : ScalarFilter<T> {
    val hasAny: List<T>?
    val hasAll: List<T>?
    val hasNone: List<T>?
}

data class LongFilter(
    override val isNull: Boolean? = null,
    override val equalTo: Long? = null,
    override val notEqualTo: Long? = null,
    override val notEqualToAll: List<Long>? = null,
    override val notEqualToAny: List<Long>? = null,
    override val distinctFrom: Long? = null,
    override val distinctFromAll: List<Long>? = null,
    override val distinctFromAny: List<Long>? = null,
    override val notDistinctFrom: Long? = null,
    override val `in`: List<Long>? = null,
    override val notIn: List<Long>? = null,
    override val lessThan: Long? = null,
    override val lessThanOrEqualTo: Long? = null,
    override val greaterThan: Long? = null,
    override val greaterThanOrEqualTo: Long? = null,
) : ComparableScalarFilter<Long>

data class BooleanFilter(
    override val isNull: Boolean? = null,
    override val equalTo: Boolean? = null,
    override val notEqualTo: Boolean? = null,
    override val notEqualToAll: List<Boolean>? = null,
    override val notEqualToAny: List<Boolean>? = null,
    override val distinctFrom: Boolean? = null,
    override val distinctFromAll: List<Boolean>? = null,
    override val distinctFromAny: List<Boolean>? = null,
    override val notDistinctFrom: Boolean? = null,
    override val `in`: List<Boolean>? = null,
    override val notIn: List<Boolean>? = null,
    override val lessThan: Boolean? = null,
    override val lessThanOrEqualTo: Boolean? = null,
    override val greaterThan: Boolean? = null,
    override val greaterThanOrEqualTo: Boolean? = null,
) : ComparableScalarFilter<Boolean>

data class IntFilter(
    override val isNull: Boolean? = null,
    override val equalTo: Int? = null,
    override val notEqualTo: Int? = null,
    override val notEqualToAll: List<Int>? = null,
    override val notEqualToAny: List<Int>? = null,
    override val distinctFrom: Int? = null,
    override val distinctFromAll: List<Int>? = null,
    override val distinctFromAny: List<Int>? = null,
    override val notDistinctFrom: Int? = null,
    override val `in`: List<Int>? = null,
    override val notIn: List<Int>? = null,
    override val lessThan: Int? = null,
    override val lessThanOrEqualTo: Int? = null,
    override val greaterThan: Int? = null,
    override val greaterThanOrEqualTo: Int? = null,
) : ComparableScalarFilter<Int>

data class FloatFilter(
    override val isNull: Boolean? = null,
    override val equalTo: Float? = null,
    override val notEqualTo: Float? = null,
    override val notEqualToAll: List<Float>? = null,
    override val notEqualToAny: List<Float>? = null,
    override val distinctFrom: Float? = null,
    override val distinctFromAll: List<Float>? = null,
    override val distinctFromAny: List<Float>? = null,
    override val notDistinctFrom: Float? = null,
    override val `in`: List<Float>? = null,
    override val notIn: List<Float>? = null,
    override val lessThan: Float? = null,
    override val lessThanOrEqualTo: Float? = null,
    override val greaterThan: Float? = null,
    override val greaterThanOrEqualTo: Float? = null,
) : ComparableScalarFilter<Float>

data class DoubleFilter(
    override val isNull: Boolean? = null,
    override val equalTo: Double? = null,
    override val notEqualTo: Double? = null,
    override val notEqualToAll: List<Double>? = null,
    override val notEqualToAny: List<Double>? = null,
    override val distinctFrom: Double? = null,
    override val distinctFromAll: List<Double>? = null,
    override val distinctFromAny: List<Double>? = null,
    override val notDistinctFrom: Double? = null,
    override val `in`: List<Double>? = null,
    override val notIn: List<Double>? = null,
    override val lessThan: Double? = null,
    override val lessThanOrEqualTo: Double? = null,
    override val greaterThan: Double? = null,
    override val greaterThanOrEqualTo: Double? = null,
) : ComparableScalarFilter<Double> {
    fun toFloatFilter(): FloatFilter =
        FloatFilter(
            isNull = isNull,
            equalTo = equalTo?.toFloat(),
            notEqualTo = notEqualTo?.toFloat(),
            notEqualToAll = notEqualToAll?.map { it.toFloat() },
            notEqualToAny = notEqualToAny?.map { it.toFloat() },
            distinctFrom = distinctFrom?.toFloat(),
            distinctFromAll = distinctFromAll?.map { it.toFloat() },
            distinctFromAny = distinctFromAny?.map { it.toFloat() },
            notDistinctFrom = notDistinctFrom?.toFloat(),
            `in` = `in`?.map { it.toFloat() },
            notIn = notIn?.map { it.toFloat() },
            lessThan = lessThan?.toFloat(),
            lessThanOrEqualTo = lessThanOrEqualTo?.toFloat(),
            greaterThan = greaterThan?.toFloat(),
            greaterThanOrEqualTo = greaterThanOrEqualTo?.toFloat(),
        )
}

data class ContentWarningFilter(
    override val isNull: Boolean? = null,
    override val equalTo: ContentWarning? = null,
    override val notEqualTo: ContentWarning? = null,
    override val notEqualToAll: List<ContentWarning>? = null,
    override val notEqualToAny: List<ContentWarning>? = null,
    override val distinctFrom: ContentWarning? = null,
    override val distinctFromAll: List<ContentWarning>? = null,
    override val distinctFromAny: List<ContentWarning>? = null,
    override val notDistinctFrom: ContentWarning? = null,
    override val `in`: List<ContentWarning>? = null,
    override val notIn: List<ContentWarning>? = null,
    override val lessThan: ContentWarning? = null,
    override val lessThanOrEqualTo: ContentWarning? = null,
    override val greaterThan: ContentWarning? = null,
    override val greaterThanOrEqualTo: ContentWarning? = null,
) : ComparableScalarFilter<ContentWarning>

data class PermissionsFilter(
    override val isNull: Boolean? = null,
    override val equalTo: UserPermission? = null,
    override val notEqualTo: UserPermission? = null,
    override val notEqualToAll: List<UserPermission>? = null,
    override val notEqualToAny: List<UserPermission>? = null,
    override val distinctFrom: UserPermission? = null,
    override val distinctFromAll: List<UserPermission>? = null,
    override val distinctFromAny: List<UserPermission>? = null,
    override val notDistinctFrom: UserPermission? = null,
    override val `in`: List<UserPermission>? = null,
    override val notIn: List<UserPermission>? = null,
) : ScalarFilter<UserPermission>

data class StringFilter(
    override val isNull: Boolean? = null,
    override val equalTo: String? = null,
    override val notEqualTo: String? = null,
    override val notEqualToAll: List<String>? = null,
    override val notEqualToAny: List<String>? = null,
    override val distinctFrom: String? = null,
    override val distinctFromAll: List<String>? = null,
    override val distinctFromAny: List<String>? = null,
    override val notDistinctFrom: String? = null,
    override val `in`: List<String>? = null,
    override val notIn: List<String>? = null,
    override val lessThan: String? = null,
    override val lessThanOrEqualTo: String? = null,
    override val greaterThan: String? = null,
    override val greaterThanOrEqualTo: String? = null,
    val includes: String? = null,
    val includesAll: List<String>? = null,
    val includesAny: List<String>? = null,
    val notIncludes: String? = null,
    val notIncludesAll: List<String>? = null,
    val notIncludesAny: List<String>? = null,
    val includesInsensitive: String? = null,
    val includesInsensitiveAll: List<String>? = null,
    val includesInsensitiveAny: List<String>? = null,
    val notIncludesInsensitive: String? = null,
    val notIncludesInsensitiveAll: List<String>? = null,
    val notIncludesInsensitiveAny: List<String>? = null,
    val startsWith: String? = null,
    val startsWithAll: List<String>? = null,
    val startsWithAny: List<String>? = null,
    val notStartsWith: String? = null,
    val notStartsWithAll: List<String>? = null,
    val notStartsWithAny: List<String>? = null,
    val startsWithInsensitive: String? = null,
    val startsWithInsensitiveAll: List<String>? = null,
    val startsWithInsensitiveAny: List<String>? = null,
    val notStartsWithInsensitive: String? = null,
    val notStartsWithInsensitiveAll: List<String>? = null,
    val notStartsWithInsensitiveAny: List<String>? = null,
    val endsWith: String? = null,
    val endsWithAll: List<String>? = null,
    val endsWithAny: List<String>? = null,
    val notEndsWith: String? = null,
    val notEndsWithAll: List<String>? = null,
    val notEndsWithAny: List<String>? = null,
    val endsWithInsensitive: String? = null,
    val endsWithInsensitiveAll: List<String>? = null,
    val endsWithInsensitiveAny: List<String>? = null,
    val notEndsWithInsensitive: String? = null,
    val notEndsWithInsensitiveAll: List<String>? = null,
    val notEndsWithInsensitiveAny: List<String>? = null,
    val like: String? = null,
    val likeAll: List<String>? = null,
    val likeAny: List<String>? = null,
    val notLike: String? = null,
    val notLikeAll: List<String>? = null,
    val notLikeAny: List<String>? = null,
    val likeInsensitive: String? = null,
    val likeInsensitiveAll: List<String>? = null,
    val likeInsensitiveAny: List<String>? = null,
    val notLikeInsensitive: String? = null,
    val notLikeInsensitiveAll: List<String>? = null,
    val notLikeInsensitiveAny: List<String>? = null,
    val distinctFromInsensitive: String? = null,
    val distinctFromInsensitiveAll: List<String>? = null,
    val distinctFromInsensitiveAny: List<String>? = null,
    val notDistinctFromInsensitive: String? = null,
    val inInsensitive: List<String>? = null,
    val notInInsensitive: List<String>? = null,
    val lessThanInsensitive: String? = null,
    val lessThanOrEqualToInsensitive: String? = null,
    val greaterThanInsensitive: String? = null,
    val greaterThanOrEqualToInsensitive: String? = null,
) : ComparableScalarFilter<String>

data class StringListFilter(
    override val isNull: Boolean? = null,
    override val equalTo: String? = null,
    override val notEqualTo: String? = null,
    override val notEqualToAll: List<String>? = null,
    override val notEqualToAny: List<String>? = null,
    override val distinctFrom: String? = null,
    override val distinctFromAll: List<String>? = null,
    override val distinctFromAny: List<String>? = null,
    override val notDistinctFrom: String? = null,
    override val `in`: List<String>? = null,
    override val notIn: List<String>? = null,
    override val hasAny: List<String>? = null,
    override val hasAll: List<String>? = null,
    override val hasNone: List<String>? = null,
    val hasAnyInsensitive: List<String>? = null,
    val hasAllInsensitive: List<String>? = null,
    val hasNoneInsensitive: List<String>? = null,
) : ListScalarFilter<String, List<String>>

@Suppress("UNCHECKED_CAST", "FINAL_UPPER_BOUND")
fun <T : String, S : T?> andFilterWithCompareString(
    column: ExpressionWithColumnType<S>,
    filter: StringFilter?,
): Op<Boolean>? {
    filter ?: return null
    val opAnd = OpAnd()

    opAnd.andWhere(filter.isNull) { if (it) column.isNull() else column.isNotNull() }
    opAnd.andWhere(filter.equalTo) { column eq it as S }
    opAnd.andNotWhere(filter.notEqualTo, filter.notEqualToAll, filter.notEqualToAny) { column neq it as S }
    opAnd.andWhere(
        filter.distinctFrom,
        filter.distinctFromAll,
        filter.distinctFromAny,
    ) { DistinctFromOp.distinctFrom(column, it as S) }
    opAnd.andWhere(filter.notDistinctFrom) { DistinctFromOp.notDistinctFrom(column, it as S) }
    if (!filter.`in`.isNullOrEmpty()) {
        opAnd.andWhere(filter.`in`) { column inList it as List<S> }
    }
    if (!filter.notIn.isNullOrEmpty()) {
        opAnd.andWhere(filter.notIn) { column notInList it as List<S> }
    }

    opAnd.andWhere(filter.lessThan) { column less it }
    opAnd.andWhere(filter.lessThanOrEqualTo) { column lessEq it }
    opAnd.andWhere(filter.greaterThan) { column greater it }
    opAnd.andWhere(filter.greaterThanOrEqualTo) { column greaterEq it }

    opAnd.andWhere(filter.includes, filter.includesAll, filter.includesAny) { column like "%$it%" }
    opAnd.andNotWhere(filter.notIncludes, filter.notIncludesAll, filter.notIncludesAny) { column notLike "%$it%" }
    opAnd.andWhere(filter.includesInsensitive, filter.includesInsensitiveAll, filter.includesInsensitiveAny) {
        ILikeEscapeOp.iLike(column, "%$it%")
    }
    opAnd.andNotWhere(filter.notIncludesInsensitive, filter.notIncludesInsensitiveAll, filter.notIncludesInsensitiveAny) {
        ILikeEscapeOp.iNotLike(column, "%$it%")
    }

    opAnd.andWhere(filter.startsWith, filter.startsWithAll, filter.startsWithAny) { column like "$it%" }
    opAnd.andNotWhere(filter.notStartsWith, filter.notStartsWithAll, filter.notStartsWithAny) { column notLike "$it%" }
    opAnd.andWhere(filter.startsWithInsensitive, filter.startsWithInsensitiveAll, filter.startsWithInsensitiveAny) {
        ILikeEscapeOp.iLike(column, "$it%")
    }
    opAnd.andNotWhere(filter.notStartsWithInsensitive, filter.notStartsWithInsensitiveAll, filter.notStartsWithInsensitiveAny) {
        ILikeEscapeOp.iNotLike(column, "$it%")
    }

    opAnd.andWhere(filter.endsWith, filter.endsWithAll, filter.endsWithAny) { column like "%$it" }
    opAnd.andNotWhere(filter.notEndsWith, filter.notEndsWithAll, filter.notEndsWithAny) { column notLike "%$it" }
    opAnd.andWhere(filter.endsWithInsensitive, filter.endsWithInsensitiveAll, filter.endsWithInsensitiveAny) {
        ILikeEscapeOp.iLike(column, "%$it")
    }
    opAnd.andNotWhere(filter.notEndsWithInsensitive, filter.notEndsWithInsensitiveAll, filter.notEndsWithInsensitiveAny) {
        ILikeEscapeOp.iNotLike(column, "%$it")
    }

    opAnd.andWhere(filter.like, filter.likeAll, filter.likeAny) { column like it }
    opAnd.andNotWhere(filter.notLike, filter.notLikeAll, filter.notLikeAny) { column notLike it }
    opAnd.andWhere(filter.likeInsensitive, filter.likeInsensitiveAll, filter.likeInsensitiveAny) { ILikeEscapeOp.iLike(column, it) }
    opAnd.andNotWhere(filter.notLikeInsensitive, filter.notLikeInsensitiveAll, filter.notLikeInsensitiveAny) {
        ILikeEscapeOp.iNotLike(column, it)
    }

    opAnd.andWhere(filter.distinctFromInsensitive, filter.distinctFromInsensitiveAll, filter.distinctFromInsensitiveAny) {
        DistinctFromOp.distinctFrom(column.upperCase(), it.uppercase())
    }
    opAnd.andWhere(filter.notDistinctFromInsensitive) { DistinctFromOp.notDistinctFrom(column.upperCase(), it.uppercase()) }

    opAnd.andWhere(filter.inInsensitive) { column.upperCase() inList (it.map { it.uppercase() }) }
    opAnd.andWhere(filter.notInInsensitive) { column.upperCase() notInList (it.map { it.uppercase() }) }

    opAnd.andWhere(filter.lessThanInsensitive) { column.upperCase() less it.uppercase() }
    opAnd.andWhere(filter.lessThanOrEqualToInsensitive) { column.upperCase() lessEq it.uppercase() }
    opAnd.andWhere(filter.greaterThanInsensitive) { column.upperCase() greater it.uppercase() }
    opAnd.andWhere(filter.greaterThanOrEqualToInsensitive) { column.upperCase() greaterEq it.uppercase() }

    return opAnd.op
}

class OpAnd(
    var op: Op<Boolean>? = null,
) {
    fun andWhere(expr: Op<Boolean>?) {
        expr ?: return
        op = if (op == null) expr else (op!! and expr)
    }

    fun <T> andWhere(
        value: T?,
        andPart: (T & Any) -> Op<Boolean>,
    ) {
        value ?: return
        val expr = andPart(value)
        op = if (op == null) expr else (op!! and expr)
    }

    fun <T : Any> andWhere(
        values: List<T>?,
        andPart: (List<T>) -> Op<Boolean>,
    ) {
        @Suppress("UNCHECKED_CAST")
        return andWhere(values as T?, andPart as (Any) -> Op<Boolean>)
    }

    fun <T : Any> andWhere(
        valueDefault: T?,
        valueAll: List<T>?,
        valueAny: List<T>?,
        expr: (T) -> Op<Boolean>,
    ) {
        andWhere(valueDefault, expr)
        andWhereAll(valueAll, expr)
        andWhereAny(valueAny, expr)
    }

    fun <T : Any> andNotWhere(
        valueDefault: T?,
        valueAll: List<T>?,
        valueAny: List<T>?,
        expr: (T) -> Op<Boolean>,
    ) {
        andWhere(valueDefault, expr)
        andNotWhereAll(valueAll, expr)
        andNotWhereAny(valueAny, expr)
    }

    fun <T : Any> andWhereAll(
        values: List<T>?,
        andPart: (T) -> Op<Boolean>,
    ) {
        values?.map { andWhere(it, andPart) }
    }

    fun <T : Any> andNotWhereAll(
        values: List<T>?,
        andPart: (T) -> Op<Boolean>,
    ) {
        // Inversed all equals any
        andWhereAny(values, andPart)
    }

    fun <T : Any> andWhereAny(
        values: List<T>?,
        andPart: (T) -> Op<Boolean>,
    ) {
        values ?: return
        val expr = values.map { andPart(it) }.reduceOrNull { acc, op -> acc or op } ?: return
        op = if (op == null) expr else (op!! and expr)
    }

    fun <T : Any> andNotWhereAny(
        values: List<T>?,
        andPart: (T) -> Op<Boolean>,
    ) {
        // Inversed any equals all
        andWhereAll(values, andPart)
    }

    fun <T> eq(
        value: T?,
        column: ExpressionWithColumnType<T>,
    ) = andWhere(value) { column eq it }

    fun <T : Comparable<T>> eq(
        value: T?,
        column: Column<EntityID<T>>,
    ) = andWhere(value) { column eq it }
}

@Suppress("UNCHECKED_CAST")
fun <T : Comparable<T>, S : T?> andFilterWithCompare(
    column: ExpressionWithColumnType<S>,
    filter: ComparableScalarFilter<T>?,
): Op<Boolean>? {
    filter ?: return null
    val opAnd = OpAnd()

    opAnd.andWhere(filter.lessThan) { column less it }
    opAnd.andWhere(filter.lessThanOrEqualTo) { column lessEq it }
    opAnd.andWhere(filter.greaterThan) { column greater it }
    opAnd.andWhere(filter.greaterThanOrEqualTo) { column greaterEq it }

    opAnd.andWhere(filter.isNull) { if (it) column.isNull() else column.isNotNull() }

    opAnd.andWhere(filter.equalTo) { column eq it as S }
    opAnd.andNotWhere(filter.notEqualTo, filter.notEqualToAll, filter.notEqualToAny) { column neq it as S }
    opAnd.andWhere(filter.distinctFrom, filter.distinctFromAll, filter.distinctFromAny) { DistinctFromOp.distinctFrom(column, it as S) }
    opAnd.andWhere(filter.notDistinctFrom) { DistinctFromOp.notDistinctFrom(column, it as S) }
    if (!filter.`in`.isNullOrEmpty()) {
        opAnd.andWhere(filter.`in`) { column inList it as List<S> }
    }
    if (!filter.notIn.isNullOrEmpty()) {
        opAnd.andWhere(filter.notIn) { column notInList it as List<S> }
    }

    return opAnd.op
}

@Suppress("UNCHECKED_CAST")
fun <T : Enum<T>> andFilterWithCompareEnum(
    column: Column<Int>,
    filter: ComparableScalarFilter<T>?,
): Op<Boolean>? {
    filter ?: return null
    val opAnd = OpAnd()

    opAnd.andWhere(filter.lessThan) { column less it.ordinal }
    opAnd.andWhere(filter.lessThanOrEqualTo) { column lessEq it.ordinal }
    opAnd.andWhere(filter.greaterThan) { column greater it.ordinal }
    opAnd.andWhere(filter.greaterThanOrEqualTo) { column greaterEq it.ordinal }

    opAnd.andWhere(filter.isNull) { if (it) column.isNull() else column.isNotNull() }

    opAnd.andWhere(filter.equalTo) { column eq it.ordinal }
    opAnd.andNotWhere(filter.notEqualTo, filter.notEqualToAll, filter.notEqualToAny) { column neq it.ordinal }
    opAnd.andWhere(filter.distinctFrom, filter.distinctFromAll, filter.distinctFromAny) { DistinctFromOp.distinctFrom(column, it.ordinal) }
    opAnd.andWhere(filter.notDistinctFrom) { DistinctFromOp.notDistinctFrom(column, it.ordinal) }
    if (!filter.`in`.isNullOrEmpty()) {
        opAnd.andWhere(filter.`in`) { column inList it.map { it.ordinal } }
    }
    if (!filter.notIn.isNullOrEmpty()) {
        opAnd.andWhere(filter.notIn) { column notInList it.map { it.ordinal } }
    }

    return opAnd.op
}

@Suppress("UNCHECKED_CAST")
fun <T : Enum<T>> andFilterEnum(
    column: Column<String>,
    filter: ScalarFilter<T>?,
): Op<Boolean>? {
    filter ?: return null
    val opAnd = OpAnd()

    opAnd.andWhere(filter.isNull) { if (it) column.isNull() else column.isNotNull() }

    opAnd.andWhere(filter.equalTo) { column eq it.name }
    opAnd.andNotWhere(filter.notEqualTo, filter.notEqualToAll, filter.notEqualToAny) { column neq it.name }
    opAnd.andWhere(filter.distinctFrom, filter.distinctFromAll, filter.distinctFromAny) { DistinctFromOp.distinctFrom(column, it.name) }
    opAnd.andWhere(filter.notDistinctFrom) { DistinctFromOp.notDistinctFrom(column, it.name) }
    if (!filter.`in`.isNullOrEmpty()) {
        opAnd.andWhere(filter.`in`) { column inList it.map { it.name } }
    }
    if (!filter.notIn.isNullOrEmpty()) {
        opAnd.andWhere(filter.notIn) { column notInList it.map { it.name } }
    }

    return opAnd.op
}

fun <T : Comparable<T>> andFilterWithCompareEntity(
    column: Column<EntityID<T>>,
    filter: ComparableScalarFilter<T>?,
): Op<Boolean>? {
    filter ?: return null
    val opAnd = OpAnd()

    opAnd.andWhere(filter.lessThan) { column less it }
    opAnd.andWhere(filter.lessThanOrEqualTo) { column lessEq it }
    opAnd.andWhere(filter.greaterThan) { column greater it }
    opAnd.andWhere(filter.greaterThanOrEqualTo) { column greaterEq it }

    opAnd.andWhere(filter.isNull) { if (it) column.isNull() else column.isNotNull() }

    opAnd.andWhere(filter.equalTo) { column eq it }
    opAnd.andNotWhere(filter.notEqualTo, filter.notEqualToAll, filter.notEqualToAny) { column neq it }
    opAnd.andWhere(filter.distinctFrom, filter.distinctFromAll, filter.distinctFromAny) { DistinctFromOp.distinctFrom(column, it) }
    opAnd.andWhere(filter.notDistinctFrom) { DistinctFromOp.notDistinctFrom(column, it) }
    if (!filter.`in`.isNullOrEmpty()) {
        opAnd.andWhere(filter.`in`) { column inList it }
    }
    if (!filter.notIn.isNullOrEmpty()) {
        opAnd.andWhere(filter.notIn) { column notInList it }
    }

    return opAnd.op
}

fun <T : Any> coalesceDefault(
    column: Column<T>,
    default: T,
): ExpressionWithColumnType<T> = coalesce(column, column.wrap(default))

fun <T : HasGetOp<V>, V> andExistsWhere(
    userId: V,
    query: Query,
    correlation: Op<Boolean>,
    filter: T?,
    not: Boolean = false,
): Op<Boolean>? {
    filter ?: return null

    val filterOp = filter.getOp(userId)

    val subQuery =
        query.andWhere {
            correlation andIfNotNull (filterOp)
        }

    return if (not) notExists(subQuery) else exists(subQuery)
}
