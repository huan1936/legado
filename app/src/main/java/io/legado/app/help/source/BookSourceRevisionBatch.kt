package io.legado.app.help.source

import io.legado.app.constant.BookSourceType
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BOOK_SOURCE_QUERY_CHUNK_SIZE

data class BookSourceRevisionTarget(
    val bookSourceUrl: String,
    val expectedRevision: String,
)

data class BookSourceClusterRetentionGuard(
    val clusterId: Int,
    val guardedTargetUrls: Set<String>,
    val retainedSources: List<BookSourceRevisionTarget>,
) {
    /**
     * 检查该组内所有保留源是否仍存在、启用、为文本源且版本未变，且均未被列入本次禁用的目标集合。
     */
    fun areAllRetainedValid(
        resolve: (String) -> LiveBookSourceSnapshot?,
        excludedUrls: Set<String> = emptySet(),
    ): Boolean = retainedSources.all { retained ->
        retained.bookSourceUrl !in excludedUrls &&
            resolve(retained.bookSourceUrl)?.isUsableRetainedTextSource(retained.expectedRevision) == true
    }
}

data class LiveBookSourceSnapshot(
    val bookSourceUrl: String,
    val enabled: Boolean,
    val bookSourceType: Int,
    val sourceRevision: String,
) {
    fun isValidTextRevision(expectedRevision: String): Boolean {
        return bookSourceType == BookSourceType.default &&
            expectedRevision.isNotBlank() &&
            sourceRevision.isNotBlank() &&
            sourceRevision == expectedRevision
    }

    fun isUsableRetainedTextSource(expectedRevision: String): Boolean {
        return enabled && isValidTextRevision(expectedRevision)
    }
}

data class RevisionCheckedBatchResult(
    val succeededUrls: Set<String> = emptySet(),
    val skippedInvalidRevisionUrls: Set<String> = emptySet(),
    val skippedChangedUrls: Set<String> = emptySet(),
    val skippedMissingUrls: Set<String> = emptySet(),
    val skippedNonTextUrls: Set<String> = emptySet(),
    val skippedRetainedChangedUrls: Set<String> = emptySet(),
    val skippedPreviewExcludedUrls: Set<String> = emptySet(),
) {
    val succeededCount: Int get() = succeededUrls.size
    val skippedUrls: Set<String>
        get() = skippedInvalidRevisionUrls +
            skippedChangedUrls +
            skippedMissingUrls +
            skippedNonTextUrls +
            skippedRetainedChangedUrls +
            skippedPreviewExcludedUrls
    val skippedCount: Int
        get() = skippedUrls.size
}

internal fun loadLiveBookSourceSnapshotsChunked(
    urls: Collection<String>,
    db: AppDatabase,
): Map<String, LiveBookSourceSnapshot> {
    val uniqueUrls = urls.asSequence().filter { it.isNotEmpty() }.distinct().toList()
    if (uniqueUrls.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, LiveBookSourceSnapshot>(uniqueUrls.size * 4 / 3 + 1)
    for (chunk in uniqueUrls.chunked(BOOK_SOURCE_QUERY_CHUNK_SIZE)) {
        for (snapshot in db.bookSourceDao.getLiveBookSourceSnapshots(chunk)) {
            result[snapshot.bookSourceUrl] = snapshot
        }
    }
    return result
}

internal fun executeRevisionCheckedDisableCore(
    targets: List<BookSourceRevisionTarget>,
    runInTransaction: (() -> RevisionCheckedBatchResult) -> RevisionCheckedBatchResult,
    getCurrentSource: (url: String) -> LiveBookSourceSnapshot?,
    disableSource: (url: String) -> Unit,
    clusterGuards: List<BookSourceClusterRetentionGuard> = emptyList(),
): RevisionCheckedBatchResult {
    if (targets.isEmpty()) return RevisionCheckedBatchResult()
    val uniqueTargets = LinkedHashMap<String, BookSourceRevisionTarget>(targets.size)
    for (target in targets) {
        if (target.bookSourceUrl.isNotEmpty() && target.bookSourceUrl !in uniqueTargets) {
            uniqueTargets[target.bookSourceUrl] = target
        }
    }
    if (uniqueTargets.isEmpty()) return RevisionCheckedBatchResult()

    return runInTransaction {
        val succeeded = LinkedHashSet<String>()
        val skippedInvalid = LinkedHashSet<String>()
        val skippedChanged = LinkedHashSet<String>()
        val skippedMissing = LinkedHashSet<String>()
        val skippedNonText = LinkedHashSet<String>()
        val skippedRetainedChanged = LinkedHashSet<String>()

        // 先在事务内统一校验受影响通过聚类的保留源是否仍存在、启用、为文本源且版本未变
        val blockedByRetainedChange = HashSet<String>()
        for (guard in clusterGuards) {
            if (guard.guardedTargetUrls.isEmpty() || guard.retainedSources.isEmpty()) continue
            if (!guard.areAllRetainedValid(getCurrentSource, excludedUrls = uniqueTargets.keys)) {
                blockedByRetainedChange.addAll(guard.guardedTargetUrls)
            }
        }

        for ((url, target) in uniqueTargets) {
            if (target.expectedRevision.isBlank()) {
                skippedInvalid.add(url)
                continue
            }
            val current = getCurrentSource(url)
            when {
                current == null -> skippedMissing.add(url)
                current.bookSourceType != BookSourceType.default -> skippedNonText.add(url)
                current.sourceRevision.isBlank() -> skippedInvalid.add(url)
                current.sourceRevision != target.expectedRevision -> skippedChanged.add(url)
                url in blockedByRetainedChange -> skippedRetainedChanged.add(url)
                else -> {
                    disableSource(url)
                    succeeded.add(url)
                }
            }
        }

        RevisionCheckedBatchResult(
            succeededUrls = succeeded,
            skippedInvalidRevisionUrls = skippedInvalid,
            skippedChangedUrls = skippedChanged,
            skippedMissingUrls = skippedMissing,
            skippedNonTextUrls = skippedNonText,
            skippedRetainedChangedUrls = skippedRetainedChanged,
        )
    }
}
