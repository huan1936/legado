package io.legado.app.model.similarity

import android.content.Context
import android.os.SystemClock
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.IntentAction
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.IntentData
import io.legado.app.service.SourceSimilarityFilterService
import io.legado.app.utils.startService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

enum class DuplicateMatchReason(val isCrossSiteAdvisory: Boolean) {
    NONE(false),
    CONTENT_FINGERPRINT(true),
    SHARED_SEARCH_HOST(true),
    SAME_HOST_ADVISORY(true),
    SAME_HOST(false),
    CONTENT_AND_HOST(false);

    /** 跨站单章相似或同标识域名证据不足时仅提示人工复核，不参与自动勾选重复源。 */
    val isAdvisoryReview: Boolean
        get() = isCrossSiteAdvisory
}

data class SimilarityFilterItemResult(
    val source: BookSourcePart,
    val status: SimilarityFilterStatus,
    val similarity: Float = 0f,
    val jaccard: Float = 0f,
    val containment: Float = 0f,
    val lengthRatio: Float = 0f,
    val candidateCleanLength: Int = 0,
    val benchmarkCleanLength: Int = 0,
    val respondTime: Long = 0L,
    val matchedBookName: String = "",
    val matchedAuthor: String = "",
    val matchedChapterTitle: String = "",
    val contentPreview: String = "",
    val contentFingerprint: Long? = null,
    val detail: String = "",
    val fromCache: Boolean = false,
    val hostKey: String = "",
    val duplicateHint: String = "",
    val isDuplicate: Boolean = false,
    val duplicateClusterId: Int = 0,
    val duplicateClusterSize: Int = 0,
    val confirmedSameSiteClusterSize: Int = 0,
    val duplicateMatchReason: DuplicateMatchReason = DuplicateMatchReason.NONE,
    val duplicateOfSourceUrl: String = "",
    val duplicateOfSourceName: String = "",
)

data class SimilarityFilterSessionState(
    val sessionId: Long = 0L,
    val running: Boolean = false,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val benchmark: SimilarityFilterBenchmark? = null,
    val totalCount: Int = 0,
    val completedCount: Int = 0,
    val skippedNonTextCount: Int = 0,
    val currentSourceName: String = "",
    val results: List<SimilarityFilterItemResult> = emptyList(),
    val stateVersion: Long = 0L,
)

/**
 * 书源相似度过滤的全局会话管理器（独立于 Debug.isChecking，内部受锁累加 + 节流发射快照 + 后台无锁聚类）。
 */
object SourceSimilarityFilterManager {

    internal const val EXTRA_SESSION_ID = "similarityFilterSessionId"
    internal const val EXTRA_TARGETS_KEY = "similarityFilterTargetsKey"
    internal const val EXTRA_BENCHMARK_KEY = "similarityFilterBenchmarkKey"
    private const val EMIT_THROTTLE_MS = 180L

    private val sessionIdGen = AtomicLong(1L)
    private val lock = Any()
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val accumulatedResults = ArrayList<SimilarityFilterItemResult>()
    private var accumulationVersion = 0L
    private var finishingSessionId = 0L
    private var pendingSkippedNonTextDelta = 0
    private var lastEmitElapsedMs = 0L

    private val _state = MutableStateFlow(SimilarityFilterSessionState())
    val state: StateFlow<SimilarityFilterSessionState> = _state.asStateFlow()

    val isRunning: Boolean
        get() = _state.value.running

    fun start(
        context: Context,
        benchmark: SimilarityFilterBenchmark,
        targets: List<BookSourcePart>,
        skippedNonTextCount: Int = 0,
    ): Boolean {
        val sessionId: Long
        synchronized(lock) {
            if (_state.value.running) return false
            sessionId = sessionIdGen.incrementAndGet()
            accumulatedResults.clear()
            accumulatedResults.ensureCapacity(targets.size)
            accumulationVersion++
            finishingSessionId = 0L
            pendingSkippedNonTextDelta = 0
            lastEmitElapsedMs = 0L
            _state.value = SimilarityFilterSessionState(
                sessionId = sessionId,
                running = true,
                finished = false,
                cancelled = false,
                benchmark = benchmark,
                totalCount = targets.size,
                completedCount = 0,
                skippedNonTextCount = skippedNonTextCount,
                currentSourceName = "",
                results = emptyList(),
            )
        }

        val targetsKey = IntentData.put(targets)
        val benchmarkKey = IntentData.put(benchmark)
        try {
            context.startService<SourceSimilarityFilterService> {
                action = IntentAction.start
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_TARGETS_KEY, targetsKey)
                putExtra(EXTRA_BENCHMARK_KEY, benchmarkKey)
            }
        } catch (e: Exception) {
            IntentData.get<Any>(targetsKey)
            IntentData.get<Any>(benchmarkKey)
            synchronized(lock) {
                accumulatedResults.clear()
                accumulationVersion++
                if (finishingSessionId == sessionId) {
                    finishingSessionId = 0L
                }
                _state.value = _state.value.copy(running = false, finished = false)
            }
            throw e
        }
        return true
    }

    fun stop(context: Context) {
        val current = _state.value
        if (current.sessionId <= 0L || !current.running) return
        context.startService<SourceSimilarityFilterService> {
            action = IntentAction.stop
            putExtra(EXTRA_SESSION_ID, current.sessionId)
        }
    }

    private data class MutationOutcome(
        val changed: Boolean,
        val skippedNonTextDelta: Int = 0,
        val needsReannotate: Boolean = true,
    )

    private data class PendingReannotate(
        val sessionId: Long,
        val version: Long,
        val snapshot: List<SimilarityFilterItemResult>,
    )

    private inline fun mutateResultsAndSync(
        expectedSessionId: Long,
        mutate: (MutableList<SimilarityFilterItemResult>) -> MutationOutcome,
    ): Int {
        var skippedDeltaOut = 0
        val pending: PendingReannotate? = synchronized(lock) {
            val current = _state.value
            if (current.sessionId != expectedSessionId) return 0
            val outcome = mutate(accumulatedResults)
            if (!outcome.changed) return 0
            skippedDeltaOut = outcome.skippedNonTextDelta
            accumulationVersion++
            if (current.finished && outcome.needsReannotate) {
                pendingSkippedNonTextDelta += outcome.skippedNonTextDelta
                PendingReannotate(current.sessionId, accumulationVersion, accumulatedResults.toList())
            } else {
                val remaining = accumulatedResults.size
                val nextTotal = (current.totalCount - outcome.skippedNonTextDelta).coerceAtLeast(remaining)
                val nextCompleted = if (outcome.skippedNonTextDelta > 0) {
                    current.completedCount.coerceAtMost(remaining)
                } else {
                    current.completedCount
                }
                // BookSourcePart.equals 仅比较 bookSourceUrl，必须递增 stateVersion 避免 StateFlow 吞掉本次发射
                _state.value = current.copy(
                    totalCount = nextTotal,
                    completedCount = nextCompleted,
                    skippedNonTextCount = current.skippedNonTextCount + outcome.skippedNonTextDelta,
                    results = accumulatedResults.toList(),
                    stateVersion = current.stateVersion + 1L,
                )
                null
            }
        }
        if (pending != null) {
            reannotateFinishedSessionLockFree(pending.sessionId, pending.version, pending.snapshot)
        }
        return skippedDeltaOut
    }

    /**
     * 在一次锁内合并应用批量操作后的禁用、删除、非文本排除与过期标注，
     * 最多只执行一次无锁重聚类并发射一次 StateFlow（应在后台线程调用）。
     */
    internal fun applyPostActionUpdates(
        expectedSessionId: Long,
        disabledUrls: Set<String> = emptySet(),
        deletedUrls: Set<String> = emptySet(),
        nonTextUrls: Set<String> = emptySet(),
        staleUrls: Set<String> = emptySet(),
        retainedChangedUrls: Set<String> = emptySet(),
        retainedChangedTag: String = "同组保留源已变更，请刷新",
    ): Int {
        if (disabledUrls.isEmpty() && deletedUrls.isEmpty() && nonTextUrls.isEmpty() &&
            staleUrls.isEmpty() && retainedChangedUrls.isEmpty()
        ) {
            return 0
        }
        return mutateResultsAndSync(expectedSessionId = expectedSessionId) { list ->
            var changed = false
            var needsReannotate = false
            if (disabledUrls.isNotEmpty() && applyDisableInPlace(list, disabledUrls)) {
                changed = true
                needsReannotate = true
            }
            if (deletedUrls.isNotEmpty() && list.removeAll { it.source.bookSourceUrl in deletedUrls }) {
                changed = true
                needsReannotate = true
            }
            var nonTextRemoved = 0
            if (nonTextUrls.isNotEmpty()) {
                val before = list.size
                list.removeAll { it.source.bookSourceUrl in nonTextUrls }
                nonTextRemoved = before - list.size
                if (nonTextRemoved > 0) {
                    changed = true
                    needsReannotate = true
                }
            }
            if (staleUrls.isNotEmpty() && applyStaleTagInPlace(list, staleUrls, "书源已变更，请重测")) {
                changed = true
            }
            if (retainedChangedUrls.isNotEmpty() && applyStaleTagInPlace(list, retainedChangedUrls, retainedChangedTag)) {
                changed = true
            }
            MutationOutcome(
                changed = changed,
                skippedNonTextDelta = nonTextRemoved,
                needsReannotate = needsReannotate,
            )
        }
    }

    private fun applyDisableInPlace(
        list: MutableList<SimilarityFilterItemResult>,
        disabledUrls: Set<String>,
    ): Boolean {
        var changed = false
        for (i in list.indices) {
            val item = list[i]
            if (item.source.bookSourceUrl in disabledUrls && item.source.enabled) {
                list[i] = item.copy(source = item.source.copy(enabled = false))
                changed = true
            }
        }
        return changed
    }

    private fun applyStaleTagInPlace(
        list: MutableList<SimilarityFilterItemResult>,
        changedUrls: Set<String>,
        staleTag: String,
    ): Boolean {
        var changed = false
        for (i in list.indices) {
            val item = list[i]
            if (item.source.bookSourceUrl in changedUrls) {
                val updatedDetail = when {
                    item.detail.contains(staleTag) -> item.detail
                    item.detail.isBlank() -> staleTag
                    else -> "${item.detail} · $staleTag"
                }
                if (updatedDetail != item.detail) {
                    list[i] = item.copy(detail = updatedDetail)
                    changed = true
                }
            }
        }
        return changed
    }

    private fun reannotateFinishedSessionLockFree(
        expectedSessionId: Long,
        initialVersion: Long,
        initialSnapshot: List<SimilarityFilterItemResult>,
    ) {
        var version = initialVersion
        var snapshot = initialSnapshot
        while (true) {
            val annotated = annotateDuplicatePassedSources(snapshot)
            val retryState: Pair<Long, List<SimilarityFilterItemResult>>? = synchronized(lock) {
                val current = _state.value
                if (current.sessionId != expectedSessionId || !current.finished) return
                if (accumulationVersion != version) {
                    accumulationVersion to accumulatedResults.toList()
                } else {
                    accumulatedResults.clear()
                    accumulatedResults.addAll(annotated)
                    accumulationVersion++
                    val skippedDelta = pendingSkippedNonTextDelta
                    pendingSkippedNonTextDelta = 0
                    val nextTotal = (current.totalCount - skippedDelta).coerceAtLeast(annotated.size)
                    val nextCompleted = current.completedCount.coerceAtMost(annotated.size)
                    _state.value = current.copy(
                        totalCount = nextTotal,
                        completedCount = nextCompleted,
                        skippedNonTextCount = current.skippedNonTextCount + skippedDelta,
                        results = annotated,
                        stateVersion = current.stateVersion + 1L,
                    )
                    null
                }
            }
            if (retryState == null) return
            version = retryState.first
            snapshot = retryState.second
        }
    }

    internal fun onItemExcludedNonText(sessionId: Long) {
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId || !current.running) return
            accumulationVersion++
            val nextTotal = (current.totalCount - 1).coerceAtLeast(accumulatedResults.size)
            _state.value = current.copy(
                totalCount = nextTotal,
                completedCount = accumulatedResults.size,
                skippedNonTextCount = current.skippedNonTextCount + 1,
                results = accumulatedResults.toList(),
                stateVersion = current.stateVersion + 1L,
            )
        }
    }

    internal fun onItemCompleted(sessionId: Long, item: SimilarityFilterItemResult) {
        if (item.source.bookSourceType != BookSourceType.default) {
            onItemExcludedNonText(sessionId)
            return
        }
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId || !current.running) return
            accumulatedResults.add(item)
            accumulationVersion++
            val now = SystemClock.elapsedRealtime()
            val shouldEmit = accumulatedResults.size == 1 ||
                accumulatedResults.size >= current.totalCount ||
                now - lastEmitElapsedMs >= EMIT_THROTTLE_MS
            if (shouldEmit) {
                lastEmitElapsedMs = now
                _state.value = current.copy(
                    completedCount = accumulatedResults.size,
                    currentSourceName = item.source.bookSourceName,
                    results = accumulatedResults.toList(),
                )
            }
        }
    }

    internal fun onSessionStartDenied(sessionId: Long) {
        synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId) return
            accumulatedResults.clear()
            accumulationVersion++
            if (finishingSessionId == sessionId) {
                finishingSessionId = 0L
            }
            _state.value = current.copy(
                running = false,
                finished = false,
                cancelled = true,
                completedCount = 0,
                currentSourceName = "",
                results = emptyList(),
            )
        }
    }

    /**
     * 在后台线程完成聚类并发布会话结束状态，避免大合集结束/取消时阻塞主线程；
     * 锁内仅做快照与会话复查，聚类计算全程无锁执行。
     */
    internal fun onSessionFinishedAsync(
        sessionId: Long,
        cancelled: Boolean,
        onCompleted: (() -> Unit)? = null,
    ) {
        val shouldLaunch = synchronized(lock) {
            val current = _state.value
            if (current.sessionId != sessionId || !current.running || finishingSessionId == sessionId) {
                false
            } else {
                finishingSessionId = sessionId
                true
            }
        }
        if (!shouldLaunch) {
            onCompleted?.invoke()
            return
        }
        managerScope.launch {
            try {
                onSessionFinished(sessionId = sessionId, cancelled = cancelled)
            } catch (_: Throwable) {
                synchronized(lock) {
                    val current = _state.value
                    if (current.sessionId == sessionId && current.running) {
                        _state.value = current.copy(
                            running = false,
                            finished = true,
                            cancelled = true,
                            completedCount = accumulatedResults.size,
                            currentSourceName = "",
                            results = accumulatedResults.toList(),
                            stateVersion = current.stateVersion + 1L,
                        )
                    }
                }
            } finally {
                synchronized(lock) {
                    if (finishingSessionId == sessionId) {
                        finishingSessionId = 0L
                    }
                }
                onCompleted?.invoke()
            }
        }
    }

    internal fun onSessionFinished(sessionId: Long, cancelled: Boolean) {
        while (true) {
            val (snapshot, expectedVersion) = synchronized(lock) {
                val current = _state.value
                if (current.sessionId != sessionId || !current.running) return
                accumulatedResults.toList() to accumulationVersion
            }
            val annotated = annotateDuplicatePassedSources(snapshot)
            val published = synchronized(lock) {
                val current = _state.value
                if (current.sessionId != sessionId || !current.running) return
                if (accumulationVersion != expectedVersion) {
                    false
                } else {
                    accumulatedResults.clear()
                    accumulatedResults.addAll(annotated)
                    accumulationVersion++
                    if (finishingSessionId == sessionId) {
                        finishingSessionId = 0L
                    }
                    _state.value = current.copy(
                        running = false,
                        finished = true,
                        cancelled = cancelled,
                        completedCount = accumulatedResults.size,
                        currentSourceName = "",
                        results = annotated,
                        stateVersion = current.stateVersion + 1L,
                    )
                    true
                }
            }
            if (published) return
        }
    }

    internal fun annotateDuplicatePassedSources(
        items: List<SimilarityFilterItemResult>,
        maxHammingDistance: Int = TextSimilarity.DEFAULT_SIMHASH_MAX_HAMMING_DISTANCE,
    ): List<SimilarityFilterItemResult> = DuplicateSourceClusterer.annotate(items, maxHammingDistance)
}
