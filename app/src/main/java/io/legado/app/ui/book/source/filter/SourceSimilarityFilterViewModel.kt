package io.legado.app.ui.book.source.filter

import android.app.Application
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.BookSourceType
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.help.IntentData
import io.legado.app.help.source.LiveBookSourceSnapshot
import io.legado.app.help.source.RevisionCheckedBatchResult
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterSessionState
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SourceSimilarityFilterViewModel(application: Application) : BaseViewModel(application) {

    var preselectedTextSources: List<BookSourcePart>? = null
        private set
    var skippedNonTextFromSelection: Int = 0
        private set
    private var preselectionConsumed = false

    // 跨旋转保留 UI 状态
    var activeFilter: SimilarityResultFilter = SimilarityResultFilter.ALL
    var resultSearchQuery: String = ""
    var showConfigForce: Boolean = false
    var advancedExpanded: Boolean = false

    private val _bookshelfCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val bookshelfCounts: StateFlow<Map<String, Int>> = _bookshelfCounts.asStateFlow()

    private val _selectedActionUrls = MutableStateFlow<Set<String>>(emptySet())
    val selectedActionUrls: StateFlow<Set<String>> = _selectedActionUrls.asStateFlow()

    private val _actionInProgress = MutableStateFlow(false)
    val actionInProgress: StateFlow<Boolean> = _actionInProgress.asStateFlow()

    private var lastSyncedSessionId: Long = -1L

    @Volatile
    private var startInProgress = false

    fun consumePreselectedSources(intentDataKey: String?, forceReplace: Boolean = false): Boolean {
        if (intentDataKey.isNullOrBlank()) return false
        if (preselectionConsumed && !forceReplace) return false
        val raw = IntentData.get<List<BookSourcePart>>(intentDataKey) ?: return false
        preselectionConsumed = true
        val (textOnly, skipped) = partitionTextSources(raw)
        skippedNonTextFromSelection = skipped
        preselectedTextSources = textOnly
        return true
    }

    fun updateBookshelfCounts(counts: Map<String, Int>) {
        _bookshelfCounts.value = counts
    }

    /**
     * 第一版仅提供预览分组与人工选择，不按阈值自动勾选任何书源；
     * 仅在切换过滤会话时清空旧选择，并移除已不在当前结果中或已转为非文本的无效勾选。
     */
    fun syncSessionSelection(
        sessionId: Long,
        results: List<SimilarityFilterItemResult>,
    ) {
        if (sessionId != lastSyncedSessionId) {
            lastSyncedSessionId = sessionId
            _selectedActionUrls.value = emptySet()
            return
        }
        val current = _selectedActionUrls.value
        if (current.isEmpty()) return
        val validUrls = results
            .filter { it.source.bookSourceType == BookSourceType.default }
            .mapTo(HashSet(results.size * 4 / 3 + 1)) { it.source.bookSourceUrl }
        val retained = current.filterTo(LinkedHashSet()) { it in validUrls }
        if (retained.size != current.size) {
            _selectedActionUrls.value = retained
        }
    }

    fun toggleActionSelection(url: String, checked: Boolean) {
        if (checked) {
            val existing = SourceSimilarityFilterManager.state.value.results
                .firstOrNull { it.source.bookSourceUrl == url }
            if (existing != null && existing.source.bookSourceType != BookSourceType.default) {
                return
            }
        }
        val next = LinkedHashSet(_selectedActionUrls.value)
        if (checked) next.add(url) else next.remove(url)
        _selectedActionUrls.value = next
    }

    fun toggleSelectAllVisible(visibleItems: List<SimilarityFilterItemResult>) {
        val selectableItems = visibleItems.filter { it.source.bookSourceType == BookSourceType.default }
        if (selectableItems.isEmpty()) return
        val visibleUrls = selectableItems.map { it.source.bookSourceUrl }
        val current = _selectedActionUrls.value
        val allSelected = visibleUrls.all { it in current }
        val next = LinkedHashSet(current)
        if (allSelected) visibleUrls.forEach { next.remove(it) } else visibleUrls.forEach { next.add(it) }
        _selectedActionUrls.value = next
    }

    fun clearActionSelection() {
        if (_selectedActionUrls.value.isEmpty()) return
        _selectedActionUrls.value = emptySet()
    }

    fun filterAndSortVisibleItems(
        results: List<SimilarityFilterItemResult>,
        filter: SimilarityResultFilter = activeFilter,
        searchQuery: String = resultSearchQuery,
    ): List<SimilarityFilterItemResult> {
        val visible = results.filter { item ->
            if (!filter.matches(item)) return@filter false
            if (searchQuery.isEmpty()) return@filter true
            item.source.bookSourceName.contains(searchQuery, ignoreCase = true) ||
                item.source.bookSourceUrl.contains(searchQuery, ignoreCase = true) ||
                item.hostKey.contains(searchQuery, ignoreCase = true) ||
                item.matchedBookName.contains(searchQuery, ignoreCase = true) ||
                item.matchedAuthor.contains(searchQuery, ignoreCase = true) ||
                item.matchedChapterTitle.contains(searchQuery, ignoreCase = true) ||
                item.duplicateHint.contains(searchQuery, ignoreCase = true)
        }
        return when (filter) {
            SimilarityResultFilter.PASSED,
            SimilarityResultFilter.RECOMMEND_KEEP,
            SimilarityResultFilter.RECOMMEND_DISABLE -> visible.sortedWith(
                compareBy<SimilarityFilterItemResult> {
                    if (it.duplicateClusterId > 0) it.duplicateClusterId else Int.MAX_VALUE
                }
                    .thenBy { it.isDuplicate }
                    .thenByDescending { it.source.enabled }
                    .thenByDescending { it.similarity }
                    .thenBy { it.respondTime }
            )
            else -> visible
        }
    }

    private data class NonTextPrunePlan(
        val nonTextUrls: Set<String>,
        val affectedClusterIds: Set<Int>,
        val affectedPeerUrls: Set<String>,
        val removedNonTextCount: Int = 0,
    ) {
        val urlsToDeselect: Set<String>
            get() = nonTextUrls + affectedPeerUrls
    }

    /**
     * 在后台线程排除已转为非文本类型的书源；若该非文本源曾属于通过的同站聚类，
     * 同步标记同组剩余书源过期并返回待取消勾选的 URL 集合，避免主线程重聚类。
     */
    private fun pruneNonTextSourcesInBackground(
        expectedSessionId: Long,
        currentResults: List<SimilarityFilterItemResult>,
        liveByUrl: Map<String, LiveBookSourceSnapshot>,
    ): NonTextPrunePlan {
        val nonTextUrls = liveByUrl.values
            .filter { it.bookSourceType != BookSourceType.default }
            .mapTo(LinkedHashSet()) { it.bookSourceUrl }
        if (nonTextUrls.isEmpty()) {
            return NonTextPrunePlan(emptySet(), emptySet(), emptySet(), 0)
        }
        val affectedClusterIds = currentResults
            .filter { it.isSameSiteClusterMember() && it.source.bookSourceUrl in nonTextUrls }
            .mapTo(HashSet()) { it.duplicateClusterId }
        val affectedPeerUrls = if (affectedClusterIds.isEmpty()) {
            emptySet()
        } else {
            currentResults
                .filter {
                    it.isSameSiteClusterMember() &&
                        it.duplicateClusterId in affectedClusterIds &&
                        it.source.bookSourceUrl !in nonTextUrls
                }
                .mapTo(LinkedHashSet()) { it.source.bookSourceUrl }
        }
        val actualRemoved = SourceSimilarityFilterManager.applyPostActionUpdates(
            expectedSessionId = expectedSessionId,
            nonTextUrls = nonTextUrls,
            retainedChangedUrls = affectedPeerUrls,
            retainedChangedTag = "同组书源已转为非文本，请刷新",
        )
        return NonTextPrunePlan(
            nonTextUrls = nonTextUrls,
            affectedClusterIds = if (affectedPeerUrls.isNotEmpty()) affectedClusterIds else emptySet(),
            affectedPeerUrls = affectedPeerUrls,
            removedNonTextCount = actualRemoved,
        )
    }

    private data class FreshDuplicateSelectionOutcome(
        val deselectUrls: Set<String>,
        val baseSelected: Set<String>,
        val addedUrls: Set<String>,
        val latestResults: List<SimilarityFilterItemResult>,
        val liveByUrl: Map<String, LiveBookSourceSnapshot>,
        val prunedAffectedClusterCount: Int,
        val prunedRemovedNonTextCount: Int,
        val result: SelectDuplicateResult,
    )

    private fun mergePruneCounts(
        base: SelectDuplicateResult,
        affectedClusterCount: Int,
        removedNonTextCount: Int,
    ): SelectDuplicateResult = if (removedNonTextCount > 0 || affectedClusterCount > 0) {
        base.copy(
            skippedRetainedChanged = base.skippedRetainedChanged + affectedClusterCount,
            skippedStaleOrNonText = base.skippedStaleOrNonText + removedNonTextCount,
        )
    } else {
        base
    }

    fun selectDuplicatePassedSourcesFresh(
        sessionState: SimilarityFilterSessionState,
        onDone: (SelectDuplicateResult) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
        db: AppDatabase = appDb,
    ) {
        if (sessionState.running || _actionInProgress.value || sessionState.results.isEmpty()) {
            onDone(SelectDuplicateResult(added = 0, skippedProtected = 0, totalEligible = 0))
            onFinally()
            return
        }
        val expectedSessionId = sessionState.sessionId
        val initialSelected = _selectedActionUrls.value
        val bookshelf = _bookshelfCounts.value
        val urls = sessionState.results.map { it.source.bookSourceUrl }
        execute {
            val liveByUrl = SourceHelp.loadLiveBookSourceSnapshots(urls, db)
            val currentState = SourceSimilarityFilterManager.state.value
            if (currentState.running || currentState.sessionId != expectedSessionId) return@execute null
            val pruned = pruneNonTextSourcesInBackground(expectedSessionId, currentState.results, liveByUrl)
            val baseSelected = initialSelected - pruned.urlsToDeselect
            val latestResults = SourceSimilarityFilterManager.state.value.results
                .filterNot { it.source.bookSourceUrl in pruned.affectedPeerUrls }
            val (nextSelected, baseResult) = computeDuplicateSelection(
                results = latestResults,
                currentSelectedUrls = baseSelected,
                bookshelfCounts = bookshelf,
                liveSourcesByUrl = liveByUrl,
            )
            FreshDuplicateSelectionOutcome(
                deselectUrls = pruned.urlsToDeselect,
                baseSelected = baseSelected,
                addedUrls = nextSelected - baseSelected,
                latestResults = latestResults,
                liveByUrl = liveByUrl,
                prunedAffectedClusterCount = pruned.affectedClusterIds.size,
                prunedRemovedNonTextCount = pruned.removedNonTextCount,
                result = mergePruneCounts(baseResult, pruned.affectedClusterIds.size, pruned.removedNonTextCount),
            )
        }.onSuccess { outcome ->
            if (outcome == null || SourceSimilarityFilterManager.state.value.sessionId != expectedSessionId) {
                return@onSuccess
            }
            val currentAfterPrune = _selectedActionUrls.value - outcome.deselectUrls
            val liveBookshelf = _bookshelfCounts.value
            if (currentAfterPrune == outcome.baseSelected && liveBookshelf == bookshelf) {
                val finalSelected = currentAfterPrune + outcome.addedUrls
                if (finalSelected != _selectedActionUrls.value) {
                    _selectedActionUrls.value = finalSelected
                }
                onDone(outcome.result)
            } else {
                // 后台预检期间用户改动了勾选或书架计数更新：基于最新实时选区重算，严守每组保留可用源不变量
                val (recomputedSelected, recomputedBase) = computeDuplicateSelection(
                    results = outcome.latestResults,
                    currentSelectedUrls = currentAfterPrune,
                    bookshelfCounts = liveBookshelf,
                    liveSourcesByUrl = outcome.liveByUrl,
                )
                if (recomputedSelected != _selectedActionUrls.value) {
                    _selectedActionUrls.value = recomputedSelected
                }
                onDone(
                    mergePruneCounts(
                        recomputedBase,
                        outcome.prunedAffectedClusterCount,
                        outcome.prunedRemovedNonTextCount,
                    )
                )
            }
        }.onError {
            onError(it)
        }.onFinally {
            onFinally()
        }
    }

    fun refreshNonTextExclusions(
        sessionState: SimilarityFilterSessionState,
        db: AppDatabase = appDb,
    ) {
        if (sessionState.running || !sessionState.finished || sessionState.results.isEmpty()) return
        val expectedSessionId = sessionState.sessionId
        val urls = sessionState.results.map { it.source.bookSourceUrl }
        execute {
            val liveByUrl = SourceHelp.loadLiveBookSourceSnapshots(urls, db)
            val currentState = SourceSimilarityFilterManager.state.value
            if (currentState.running || currentState.sessionId != expectedSessionId) return@execute emptySet()
            pruneNonTextSourcesInBackground(expectedSessionId, currentState.results, liveByUrl).urlsToDeselect
        }.onSuccess { urlsToDeselect ->
            if (urlsToDeselect.isNotEmpty() &&
                SourceSimilarityFilterManager.state.value.sessionId == expectedSessionId
            ) {
                _selectedActionUrls.value = _selectedActionUrls.value - urlsToDeselect
            }
        }
    }

    private data class PrepareConfirmationOutcome(
        val deselectUrls: Set<String>,
        val preview: DisableConfirmationPreview?,
    )

    internal fun prepareDisableConfirmation(
        sessionState: SimilarityFilterSessionState,
        onReady: (DisableConfirmationPreview?) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit = {},
        db: AppDatabase = appDb,
    ) {
        if (sessionState.running || _actionInProgress.value || _selectedActionUrls.value.isEmpty()) {
            onReady(null)
            onFinally()
            return
        }
        val expectedSessionId = sessionState.sessionId
        val initialSelected = _selectedActionUrls.value
        val urls = sessionState.results.map { it.source.bookSourceUrl }
        execute {
            val liveByUrl = SourceHelp.loadLiveBookSourceSnapshots(urls, db)
            val currentState = SourceSimilarityFilterManager.state.value
            if (currentState.running || currentState.sessionId != expectedSessionId) {
                return@execute PrepareConfirmationOutcome(emptySet(), null)
            }
            // 先基于剪除非文本源前的完整聚类做预检，确保“保留源转为非文本”被准确识别为保留源变化而非静默清空守卫
            val prePrunePreview = evaluateDisableConfirmationPreview(
                sessionState = currentState,
                selectedUrls = initialSelected,
                liveSourcesByUrl = liveByUrl,
            )
            val pruned = pruneNonTextSourcesInBackground(expectedSessionId, currentState.results, liveByUrl)
            val effectiveSelected = initialSelected - pruned.urlsToDeselect
            val nonTextRemoved = pruned.removedNonTextCount
            val updatedState = SourceSimilarityFilterManager.state.value
            val postPrunePreview = evaluateDisableConfirmationPreview(
                sessionState = updatedState,
                selectedUrls = effectiveSelected,
                liveSourcesByUrl = liveByUrl,
                nonTextRemovedCount = nonTextRemoved,
            )
            if (postPrunePreview == null) {
                val blockedFallback = prePrunePreview?.copy(
                    nonTextRemovedCount = nonTextRemoved,
                    actionableTargetCount = 0,
                )
                return@execute PrepareConfirmationOutcome(pruned.urlsToDeselect, blockedFallback)
            }
            if (postPrunePreview.retainedChangedTargetUrls.isNotEmpty() ||
                postPrunePreview.staleTargetUrls.isNotEmpty()
            ) {
                SourceSimilarityFilterManager.applyPostActionUpdates(
                    expectedSessionId = expectedSessionId,
                    staleUrls = postPrunePreview.staleTargetUrls,
                    retainedChangedUrls = postPrunePreview.retainedChangedTargetUrls,
                )
            }
            val latestState = SourceSimilarityFilterManager.state.value
            if (latestState.running || latestState.sessionId != expectedSessionId) {
                return@execute PrepareConfirmationOutcome(pruned.urlsToDeselect, null)
            }
            val refreshedPreview = if (latestState.stateVersion != postPrunePreview.snapshot.stateVersion) {
                evaluateDisableConfirmationPreview(
                    sessionState = latestState,
                    selectedUrls = effectiveSelected,
                    liveSourcesByUrl = liveByUrl,
                    nonTextRemovedCount = nonTextRemoved,
                )
            } else {
                postPrunePreview
            }
            val mergedRetainedChanged = maxOf(
                refreshedPreview?.retainedChangedClusterCount ?: 0,
                prePrunePreview?.retainedChangedClusterCount ?: 0,
            )
            PrepareConfirmationOutcome(
                deselectUrls = pruned.urlsToDeselect,
                preview = refreshedPreview?.copy(retainedChangedClusterCount = mergedRetainedChanged),
            )
        }.onSuccess { outcome ->
            val currentState = SourceSimilarityFilterManager.state.value
            if (currentState.running || currentState.sessionId != expectedSessionId) {
                onReady(null)
                return@onSuccess
            }
            val selectionChangedDuringPrecheck = _selectedActionUrls.value != initialSelected
            if (outcome.deselectUrls.isNotEmpty()) {
                _selectedActionUrls.value = _selectedActionUrls.value - outcome.deselectUrls
            }
            val preview = outcome.preview
            val isStaleActionablePreview = preview != null &&
                preview.actionableTargetCount > 0 &&
                (currentState.stateVersion != preview.snapshot.stateVersion ||
                    _selectedActionUrls.value != preview.snapshot.targetUrls)
            if (selectionChangedDuringPrecheck || isStaleActionablePreview) {
                onReady(null)
                return@onSuccess
            }
            onReady(preview)
        }.onError {
            onError(it)
        }.onFinally {
            onFinally()
        }
    }

    private fun partitionTextSources(parts: List<BookSourcePart>): Pair<List<BookSourcePart>, Int> {
        val text = parts.filter { it.bookSourceType == BookSourceType.default }
        return text to (parts.size - text.size)
    }

    fun resolveTargetsAndStart(
        scope: SimilarityFilterScope,
        onPrepared: (targets: List<BookSourcePart>, skippedNonText: Int) -> Unit,
        onError: (Throwable) -> Unit,
        onFinally: () -> Unit,
    ) {
        if (startInProgress) {
            onFinally()
            return
        }
        startInProgress = true
        execute {
            when (scope) {
                SimilarityFilterScope.SELECTED_TEXT -> {
                    val cached = preselectedTextSources.orEmpty()
                    val partByUrl = appDb.bookSourceDao.allPart.associateBy { it.bookSourceUrl }
                    val newlyNonText = cached.count { prev ->
                        val cur = partByUrl[prev.bookSourceUrl]
                        cur != null && cur.bookSourceType != BookSourceType.default
                    }
                    val fresh = cached.mapNotNull { prev ->
                        partByUrl[prev.bookSourceUrl]?.takeIf { it.bookSourceType == BookSourceType.default }
                    }
                    fresh to (skippedNonTextFromSelection + newlyNonText)
                }
                SimilarityFilterScope.ALL_TEXT -> partitionTextSources(appDb.bookSourceDao.allPart)
                SimilarityFilterScope.ENABLED_TEXT -> partitionTextSources(appDb.bookSourceDao.allEnabledPart)
                SimilarityFilterScope.DISABLED_TEXT ->
                    partitionTextSources(appDb.bookSourceDao.allPart.filter { !it.enabled })
            }
        }.onSuccess { (targets, skipped) ->
            if (scope == SimilarityFilterScope.SELECTED_TEXT) {
                preselectedTextSources = targets
            }
            onPrepared(targets, skipped)
        }.onError {
            onError(it)
        }.onFinally {
            startInProgress = false
            onFinally()
        }
    }

    fun disableSelected(
        snapshot: ConfirmedBatchActionSnapshot,
        onScopeChanged: () -> Unit,
        onDone: (result: RevisionCheckedBatchResult) -> Unit,
        onError: (Throwable) -> Unit,
        db: AppDatabase = appDb,
    ) {
        if (_actionInProgress.value || SourceSimilarityFilterManager.isRunning) return
        if (!isBatchActionSnapshotStillValid(
                snapshot = snapshot,
                currentState = SourceSimilarityFilterManager.state.value,
                currentSelectedUrls = _selectedActionUrls.value,
            )
        ) {
            onScopeChanged()
            return
        }
        val actionableRevisionTargets = snapshot.revisionTargets
        if (actionableRevisionTargets.isEmpty()) {
            val emptyResult = RevisionCheckedBatchResult(
                skippedPreviewExcludedUrls = snapshot.previewExcludedUrls,
            )
            if (SourceSimilarityFilterManager.state.value.sessionId == snapshot.sessionId) {
                _selectedActionUrls.value = _selectedActionUrls.value - emptyResult.skippedUrls
            }
            onDone(emptyResult)
            return
        }
        _actionInProgress.value = true
        execute {
            val txResult = SourceHelp.disableBookSourcesIfRevisionMatches(
                targets = actionableRevisionTargets,
                db = db,
                clusterGuards = snapshot.actionableClusterGuards,
            )
            val previewExcluded = snapshot.previewExcludedUrls -
                txResult.succeededUrls -
                txResult.skippedUrls
            val batchResult = if (previewExcluded.isEmpty()) {
                txResult
            } else {
                txResult.copy(skippedPreviewExcludedUrls = previewExcluded)
            }
            // 在后台线程一次性合并更新管理器并至多执行一次无锁重聚类，避免主线程连续卡顿与多次整表重绘
            SourceSimilarityFilterManager.applyPostActionUpdates(
                expectedSessionId = snapshot.sessionId,
                disabledUrls = batchResult.succeededUrls,
                deletedUrls = batchResult.skippedMissingUrls,
                nonTextUrls = batchResult.skippedNonTextUrls,
                staleUrls = batchResult.skippedChangedUrls + batchResult.skippedInvalidRevisionUrls,
                retainedChangedUrls = batchResult.skippedRetainedChangedUrls,
            )
            batchResult
        }.onSuccess { batchResult ->
            val removedFromSelection = batchResult.skippedMissingUrls + batchResult.skippedNonTextUrls
            if (removedFromSelection.isNotEmpty()) {
                preselectedTextSources = preselectedTextSources?.filterNot {
                    it.bookSourceUrl in removedFromSelection
                }
            }
            if (SourceSimilarityFilterManager.state.value.sessionId == snapshot.sessionId) {
                _selectedActionUrls.value = _selectedActionUrls.value - (batchResult.succeededUrls + batchResult.skippedUrls)
            }
            onDone(batchResult)
        }.onError {
            onError(it)
        }.onFinally {
            _actionInProgress.value = false
        }
    }
}
