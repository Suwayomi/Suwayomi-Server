package suwayomi.tachidesk.graphql.types

import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated
import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import com.expediagroup.graphql.server.extensions.getValueFromDataLoader
import com.expediagroup.graphql.server.extensions.getValuesFromDataLoader
import graphql.schema.DataFetchingEnvironment
import suwayomi.tachidesk.graphql.types.CategoryNodeList.Companion.toNodeList
import suwayomi.tachidesk.graphql.types.MangaNodeList.Companion.toNodeList
import suwayomi.tachidesk.manga.impl.update.CategoryUpdateJob
import suwayomi.tachidesk.manga.impl.update.CategoryUpdateStatus
import suwayomi.tachidesk.manga.impl.update.JobStatus
import suwayomi.tachidesk.manga.impl.update.UpdateJob
import suwayomi.tachidesk.manga.model.dataclass.MangaDataClass
import java.util.concurrent.CompletableFuture
import suwayomi.tachidesk.manga.impl.update.UpdateStatus as UpdateStatusModel
import suwayomi.tachidesk.manga.impl.update.UpdateUpdates as UpdateUpdatesModel

private val jobStatusToMangaIdsToCacheClearedStatus = mutableMapOf<JobStatus, MutableMap<Int, Boolean>>()

class UpdateStatus(
    val isRunning: Boolean,
    val skippedCategories: UpdateStatusCategoryType,
    val updatingCategories: UpdateStatusCategoryType,
    val pendingJobs: UpdateStatusType,
    val runningJobs: UpdateStatusType,
    val completeJobs: UpdateStatusType,
    val failedJobs: UpdateStatusType,
    val skippedJobs: UpdateStatusType,
) {
    constructor(
        status: UpdateStatusModel,
        visibleMangaIds: Set<Int>,
    ) : this(
        isRunning = status.running,
        skippedCategories = UpdateStatusCategoryType(status.categoryStatusMap[CategoryUpdateStatus.SKIPPED]?.map { it.id }.orEmpty()),
        updatingCategories = UpdateStatusCategoryType(status.categoryStatusMap[CategoryUpdateStatus.UPDATING]?.map { it.id }.orEmpty()),
        pendingJobs = UpdateStatusType(status.mangaStatusMap[JobStatus.PENDING].visibleIds(visibleMangaIds)),
        runningJobs = UpdateStatusType(status.mangaStatusMap[JobStatus.RUNNING].visibleIds(visibleMangaIds)),
        completeJobs =
            UpdateStatusType(
                status.mangaStatusMap[JobStatus.COMPLETE].visibleIds(visibleMangaIds),
                JobStatus.COMPLETE,
                status.running,
                true,
            ),
        failedJobs =
            UpdateStatusType(
                status.mangaStatusMap[JobStatus.FAILED].visibleIds(visibleMangaIds),
                JobStatus.FAILED,
                status.running,
                true,
            ),
        skippedJobs = UpdateStatusType(status.mangaStatusMap[JobStatus.SKIPPED].visibleIds(visibleMangaIds)),
    )
}

private fun List<MangaDataClass>?.visibleIds(visibleMangaIds: Set<Int>): List<Int> =
    this?.map { it.id }.orEmpty().filter { it in visibleMangaIds }

fun UpdateStatusModel.mangaIds(): List<Int> = mangaStatusMap.values.flatten().map { it.id }

fun UpdateUpdatesModel.mangaIds(): List<Int> = (mangaUpdates + initial?.mangaUpdates.orEmpty()).map { it.manga.id }

class UpdateStatusType(
    @get:GraphQLIgnore
    val mangaIds: List<Int>,
    private val jobStatus: JobStatus? = null,
    private val isRunning: Boolean = false,
    private val clearCache: Boolean = false,
) {
    fun mangas(dataFetchingEnvironment: DataFetchingEnvironment): CompletableFuture<MangaNodeList> {
        val resetClearedMangaIds = !isRunning && clearCache && jobStatus != null
        if (resetClearedMangaIds) {
            jobStatusToMangaIdsToCacheClearedStatus[jobStatus]?.clear()
        }

        if (isRunning && clearCache && jobStatus != null) {
            val cacheClearedForMangaIds =
                jobStatusToMangaIdsToCacheClearedStatus.getOrPut(
                    jobStatus,
                ) { emptyMap<Int, Boolean>().toMutableMap() }

            mangaIds.forEach {
                if (cacheClearedForMangaIds[it] == true) {
                    return@forEach
                }

                MangaType.clearCacheFor(it, dataFetchingEnvironment)

                cacheClearedForMangaIds[it] = true
            }
        }

        return dataFetchingEnvironment
            .getValuesFromDataLoader<Int, MangaType>(
                "MangaDataLoader",
                mangaIds,
            ).thenApply { it.toNodeList() }
    }
}

class UpdateStatusCategoryType(
    @get:GraphQLIgnore
    val categoryIds: List<Int>,
) {
    fun categories(dataFetchingEnvironment: DataFetchingEnvironment): CompletableFuture<CategoryNodeList> =
        dataFetchingEnvironment.getValuesFromDataLoader<Int, CategoryType>("CategoryDataLoader", categoryIds).thenApply { it.toNodeList() }
}

class LibraryUpdateStatus(
    val categoryUpdates: List<CategoryUpdateType>,
    val mangaUpdates: List<MangaUpdateType>,
    val jobsInfo: UpdaterJobsInfoType,
) {
    constructor(
        updates: UpdateUpdatesModel,
        visibleMangaIds: Set<Int>,
    ) : this(
        categoryUpdates = updates.categoryUpdates.map(::CategoryUpdateType),
        mangaUpdates = updates.mangaUpdates.filter { it.manga.id in visibleMangaIds }.map(::MangaUpdateType),
        jobsInfo =
            UpdaterJobsInfoType(
                isRunning = updates.isRunning,
                totalJobs = updates.totalJobs,
                finishedJobs = updates.finishedJobs,
                skippedCategoriesCount = updates.skippedCategoriesCount,
                skippedMangasCount = updates.skippedMangasCount,
            ),
    )
}

enum class MangaJobStatus {
    PENDING,
    RUNNING,
    COMPLETE,
    FAILED,
    SKIPPED,
}

enum class CategoryJobStatus {
    UPDATING,
    SKIPPED,
}

class MangaUpdateType(
    @get:GraphQLIgnore
    val mangaId: Int,
    val status: MangaJobStatus,
) {
    constructor(job: UpdateJob) : this(
        job.manga.id,
        when (job.status) {
            JobStatus.PENDING -> MangaJobStatus.PENDING
            JobStatus.RUNNING -> MangaJobStatus.RUNNING
            JobStatus.COMPLETE -> MangaJobStatus.COMPLETE
            JobStatus.FAILED -> MangaJobStatus.FAILED
            JobStatus.SKIPPED -> MangaJobStatus.SKIPPED
        },
    )

    fun manga(dataFetchingEnvironment: DataFetchingEnvironment): CompletableFuture<MangaType> {
        // Clearing the data loader cache here everytime should be fine, because a manga gets sent only once for each status
        val clearCache = status === MangaJobStatus.COMPLETE || status === MangaJobStatus.FAILED
        if (clearCache) {
            MangaType.clearCacheFor(mangaId, dataFetchingEnvironment)
        }

        return dataFetchingEnvironment.getValueFromDataLoader("MangaDataLoader", mangaId)
    }
}

class CategoryUpdateType(
    val category: CategoryType,
    val status: CategoryJobStatus,
) {
    constructor(job: CategoryUpdateJob) : this(
        CategoryType(job.category),
        when (job.status) {
            CategoryUpdateStatus.UPDATING -> CategoryJobStatus.UPDATING
            CategoryUpdateStatus.SKIPPED -> CategoryJobStatus.SKIPPED
        },
    )
}

// wrap this info in a data class so that the update subscription updates the date of the update status in the clients cache
data class UpdaterJobsInfoType(
    val isRunning: Boolean,
    val totalJobs: Int,
    val finishedJobs: Int,
    val skippedCategoriesCount: Int,
    val skippedMangasCount: Int,
)

data class UpdaterUpdates(
    val categoryUpdates: List<CategoryUpdateType>,
    val mangaUpdates: List<MangaUpdateType>,
    @GraphQLDescription("The current update status at the time of sending the initial message. Is null for all following messages")
    val initial: LibraryUpdateStatus?,
    val jobsInfo: UpdaterJobsInfoType,
    @GraphQLDeprecated("Removed - has no effect anymore, is always false")
    @GraphQLDescription(
        "Indicates whether updates have been omitted based on the \"maxUpdates\" subscription variable. " +
            "In case updates have been omitted, the \"updateStatus\" query should be re-fetched.",
    )
    val omittedUpdates: Boolean = false,
) {
    constructor(
        updates: UpdateUpdatesModel,
        visibleMangaIds: Set<Int>,
    ) : this(
        categoryUpdates = updates.categoryUpdates.map(::CategoryUpdateType),
        mangaUpdates = updates.mangaUpdates.filter { it.manga.id in visibleMangaIds }.map(::MangaUpdateType),
        initial = updates.initial?.let { LibraryUpdateStatus(updates.initial, visibleMangaIds) },
        jobsInfo =
            UpdaterJobsInfoType(
                isRunning = updates.isRunning,
                totalJobs = updates.totalJobs,
                finishedJobs = updates.finishedJobs,
                skippedCategoriesCount = updates.skippedCategoriesCount,
                skippedMangasCount = updates.skippedMangasCount,
            ),
    )
}
