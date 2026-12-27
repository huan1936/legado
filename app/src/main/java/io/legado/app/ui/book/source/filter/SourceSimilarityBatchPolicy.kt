package io.legado.app.ui.book.source.filter

import io.legado.app.constant.BookSourceType
import io.legado.app.help.source.BookSourceClusterRetentionGuard
import io.legado.app.help.source.BookSourceRevisionTarget
import io.legado.app.help.source.LiveBookSourceSnapshot
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterSessionState
import io.legado.app.model.similarity.SimilarityFilterStatus

enum class SimilarityFilterScope {
    ALL_TEXT,
    ENABLED_TEXT,
    DISABLED_TEXT,
    SELECTED_TEXT,
}

enum class SimilarityResultFilter {
    ALL,
    RECOMMEND_KEEP,
    RECOMMEND_DISABLE,
    NEEDS_REVIEW,
    CONTENT_MISMATCH,
    PASSED,
    BOOK_NOT_FOUND,
    CHAPTER_NOT_FOUND,
    LENGTH_MISMATCH,
    LOW_SIMILARITY,
    NETWORK_OR_ERROR,
    UNSUPPORTED_NO_SEARCH;

    fun matches(item: SimilarityFilterItemResult): Boolean = when (this) {
        ALL -> true
        RECOMMEND_KEEP -> item.status == SimilarityFilterStatus.PASSED &&
            !item.isDuplicate &&
            !isNeedsManualReview(item)
        RECOMMEND_DISABLE -> item.status == SimilarityFilterStatus.PASSED &&
            item.isDuplicate &&
            !isNeedsManualReview(item)
        NEEDS_REVIEW -> isNeedsManualReview(item)
        CONTENT_MISMATCH -> !isNeedsManualReview(item) && item.status.isContentMismatch
        PASSED -> item.status == SimilarityFilterStatus.PASSED
        BOOK_NOT_FOUND -> item.status == SimilarityFilterStatus.BOOK_NOT_FOUND
        CHAPTER_NOT_FOUND -> item.status == SimilarityFilterStatus.CHAPTER_NOT_FOUND
        LENGTH_MISMATCH -> item.status == SimilarityFilterStatus.LENGTH_MISMATCH
        LOW_SIMILARITY -> item.status == SimilarityFilterStatus.LOW_SIMILARITY
        NETWORK_OR_ERROR -> item.status == SimilarityFilterStatus.NETWORK_OR_ERROR
        UNSUPPORTED_NO_SEARCH -> item.status == SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
    }
}

/**
 * 超时/异常、需登录、找不到章节、无搜索规则、单节/分节粒度不一致，以及行内提示「待复核」的
 * 跨站单章相似/共用搜索域/同标识域名弱证据重复项，统一归入待复核分组。
 */
internal fun isNeedsManualReview(item: SimilarityFilterItemResult): Boolean {
    return item.source.hasLoginUrl ||
        (item.isDuplicate && item.duplicateMatchReason.isAdvisoryReview) ||
        item.status == SimilarityFilterStatus.NETWORK_OR_ERROR ||
        item.status == SimilarityFilterStatus.CHAPTER_NOT_FOUND ||
        item.status == SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
}

internal fun SimilarityFilterItemResult.isSameSiteClusterMember(): Boolean =
    status == SimilarityFilterStatus.PASSED &&
        duplicateClusterId > 0 &&
        source.bookSourceType == BookSourceType.default &&
        !duplicateMatchReason.isAdvisoryReview

internal val SimilarityFilterItemResult.isClusterBest: Boolean
    get() = status == SimilarityFilterStatus.PASSED &&
        !isDuplicate &&
        confirmedSameSiteClusterSize > 1

internal fun List<SimilarityFilterItemResult>.groupSameSiteClusters(): Map<Int, List<SimilarityFilterItemResult>> =
    filter { it.isSameSiteClusterMember() }.groupBy { it.duplicateClusterId }

data class SelectDuplicateResult(
    val added: Int,
    val skippedProtected: Int,
    val skippedKeepAvailable: Int = 0,
    val skippedCrossSiteAdvisory: Int = 0,
    val totalEligible: Int,
    val skippedRetainedChanged: Int = 0,
    val skippedStaleOrNonText: Int = 0,
)

data class ConfirmedBatchActionTarget(
    val bookSourceUrl: String,
    val expectedRevision: String,
    val status: SimilarityFilterStatus,
    val hasLoginUrl: Boolean,
)

data class ConfirmedBatchActionSnapshot(
    val sessionId: Long,
    val stateVersion: Long,
    val targets: List<ConfirmedBatchActionTarget>,
    val clusterGuards: List<BookSourceClusterRetentionGuard> = emptyList(),
    val confirmedActionableUrls: Set<String> = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl },
) {
    /** 完整已勾选目标集合（用于确认提交时的全选区一致性校验） */
    val targetUrls: Set<String> = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl }

    /** 确认弹窗已展示并获用户确认的有效目标上限（事务复查只可继续缩减，不得扩大） */
    val actionableTargets: List<ConfirmedBatchActionTarget> =
        targets.filter { it.bookSourceUrl in confirmedActionableUrls }

    val actionableTargetUrls: Set<String> =
        actionableTargets.mapTo(LinkedHashSet()) { it.bookSourceUrl }

    val previewExcludedUrls: Set<String> = targetUrls - actionableTargetUrls

    val revisionTargets: List<BookSourceRevisionTarget>
        get() = actionableTargets.map {
            BookSourceRevisionTarget(
                bookSourceUrl = it.bookSourceUrl,
                expectedRevision = it.expectedRevision,
            )
        }

    val actionableClusterGuards: List<BookSourceClusterRetentionGuard>
        get() = clusterGuards.mapNotNull { guard ->
            val filteredTargets = guard.guardedTargetUrls.filterTo(LinkedHashSet()) {
                it in actionableTargetUrls
            }
            if (filteredTargets.isEmpty()) null else guard.copy(guardedTargetUrls = filteredTargets)
        }
}

internal data class DisableConfirmationPreview(
    val snapshot: ConfirmedBatchActionSnapshot,
    val depletedClusterCount: Int,
    val actionableDepletedClusterCount: Int = depletedClusterCount,
    val retainedChangedClusterCount: Int,
    val staleTargetCount: Int,
    val nonTextRemovedCount: Int,
    val actionableTargetCount: Int,
    val retainedChangedTargetUrls: Set<String> = emptySet(),
    val staleTargetUrls: Set<String> = emptySet(),
)

private fun isItemLiveValidText(
    item: SimilarityFilterItemResult,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
): Boolean {
    if (item.source.bookSourceType != BookSourceType.default) return false
    if (liveSourcesByUrl == null) return true
    return liveSourcesByUrl[item.source.bookSourceUrl]?.isValidTextRevision(item.source.sourceRevision) == true
}

private fun isItemLiveEnabledRetained(
    item: SimilarityFilterItemResult,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
): Boolean {
    if (item.source.bookSourceType != BookSourceType.default) return false
    if (liveSourcesByUrl == null) return item.source.enabled
    return liveSourcesByUrl[item.source.bookSourceUrl]?.isUsableRetainedTextSource(item.source.sourceRevision) == true
}

/**
 * 判断同组保留源是否已在数据库中停用、删除、转为非文本或版本变更。
 * 若同组存在未勾选的代表源（`!isDuplicate`），以未勾选代表源为准，避免兄弟重复源已停用时误阻健康代表源下的清理；
 * 若代表源本身已被勾选，则校验剩余未勾选同伴（排除候选自身 [excludeUrl]）。
 */
private fun hasRetainedSourceChangedForPeers(
    peers: List<SimilarityFilterItemResult>,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
    excludeUrl: String? = null,
): Boolean {
    if (liveSourcesByUrl == null) return false
    val unselectedLeaders = peers.filter { peer ->
        !peer.isDuplicate &&
            peer.source.bookSourceUrl != excludeUrl &&
            peer.source.bookSourceUrl !in selectedUrls &&
            peer.source.bookSourceType == BookSourceType.default
    }
    val checkPool = if (unselectedLeaders.isNotEmpty()) {
        unselectedLeaders
    } else {
        peers.filter { peer ->
            peer.source.bookSourceUrl != excludeUrl &&
                peer.source.bookSourceUrl !in selectedUrls &&
                peer.source.bookSourceType == BookSourceType.default
        }
    }
    return checkPool.any { peer ->
        peer.source.enabled && !isItemLiveEnabledRetained(peer, liveSourcesByUrl)
    }
}

internal fun buildConfirmedBatchActionSnapshot(
    sessionState: SimilarityFilterSessionState,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): ConfirmedBatchActionSnapshot? {
    if (sessionState.running || sessionState.sessionId <= 0L || selectedUrls.isEmpty()) return null
    val targets = sessionState.results
        .filter {
            it.source.bookSourceUrl in selectedUrls &&
                it.source.bookSourceType == BookSourceType.default
        }
        .map { item ->
            ConfirmedBatchActionTarget(
                bookSourceUrl = item.source.bookSourceUrl,
                expectedRevision = item.source.sourceRevision,
                status = item.status,
                hasLoginUrl = item.source.hasLoginUrl,
            )
        }
    if (targets.isEmpty()) return null

    val targetUrlSet = targets.mapTo(LinkedHashSet()) { it.bookSourceUrl }
    val clusterGuards = ArrayList<BookSourceClusterRetentionGuard>()
    for ((clusterId, sameSiteMembers) in sessionState.results.groupSameSiteClusters()) {
        if (sameSiteMembers.size <= 1) continue
        val selectedMembers = sameSiteMembers.filter { it.source.bookSourceUrl in targetUrlSet }
        if (selectedMembers.isEmpty()) continue
        // 同时兼容过滤时已启用与过滤后在数据库中新启用的未选保留源，防止弹窗期间 TOCTOU 绕过守卫
        val retainedEnabled = sameSiteMembers.filter { member ->
            if (member.source.bookSourceUrl in targetUrlSet) return@filter false
            val liveEnabled = liveSourcesByUrl?.get(member.source.bookSourceUrl)
                ?.isUsableRetainedTextSource(member.source.sourceRevision) == true
            member.source.enabled || liveEnabled
        }
        if (retainedEnabled.isNotEmpty()) {
            clusterGuards.add(
                BookSourceClusterRetentionGuard(
                    clusterId = clusterId,
                    guardedTargetUrls = selectedMembers.mapTo(LinkedHashSet()) { it.source.bookSourceUrl },
                    retainedSources = retainedEnabled.map {
                        BookSourceRevisionTarget(
                            bookSourceUrl = it.source.bookSourceUrl,
                            expectedRevision = it.source.sourceRevision,
                        )
                    },
                )
            )
        }
    }

    return ConfirmedBatchActionSnapshot(
        sessionId = sessionState.sessionId,
        stateVersion = sessionState.stateVersion,
        targets = targets,
        clusterGuards = clusterGuards,
    )
}

internal fun isBatchActionSnapshotStillValid(
    snapshot: ConfirmedBatchActionSnapshot,
    currentState: SimilarityFilterSessionState,
    currentSelectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Boolean {
    if (currentState.running ||
        currentState.sessionId != snapshot.sessionId ||
        currentState.stateVersion != snapshot.stateVersion ||
        currentSelectedUrls != snapshot.targetUrls
    ) {
        return false
    }
    val currentByUrl = currentState.results.associateBy { it.source.bookSourceUrl }
    val allTargetsValidInState = snapshot.targets.all { target ->
        val currentItem = currentByUrl[target.bookSourceUrl] ?: return@all false
        currentItem.source.bookSourceType == BookSourceType.default &&
            currentItem.source.sourceRevision == target.expectedRevision
    }
    if (!allTargetsValidInState) return false
    if (liveSourcesByUrl != null) {
        val allTargetsLiveValid = snapshot.actionableTargets.all { target ->
            liveSourcesByUrl[target.bookSourceUrl]?.isValidTextRevision(target.expectedRevision) == true
        }
        if (!allTargetsLiveValid) return false
        val allRetainedLiveValid = snapshot.actionableClusterGuards.all { guard ->
            guard.areAllRetainedValid(liveSourcesByUrl::get)
        }
        if (!allRetainedLiveValid) return false
    }
    return true
}

/**
 * 统计选中目标操作后将会失去全部启用书源的通过同站聚类数量（提供 liveSourcesByUrl 时按数据库实时状态判定）。
 */
internal fun countDepletedEnabledClusters(
    allResults: List<SimilarityFilterItemResult>,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Int {
    if (selectedUrls.isEmpty()) return 0
    return allResults.groupSameSiteClusters().values.count { members ->
        if (members.size <= 1 || members.none { it.source.bookSourceUrl in selectedUrls }) {
            false
        } else {
            val enabledMembers = members.filter { isItemLiveEnabledRetained(it, liveSourcesByUrl) }
            enabledMembers.isNotEmpty() && enabledMembers.all { it.source.bookSourceUrl in selectedUrls }
        }
    }
}

internal fun evaluateDisableConfirmationPreview(
    sessionState: SimilarityFilterSessionState,
    selectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>,
    nonTextRemovedCount: Int = 0,
): DisableConfirmationPreview? {
    val snapshot = buildConfirmedBatchActionSnapshot(
        sessionState = sessionState,
        selectedUrls = selectedUrls,
        liveSourcesByUrl = liveSourcesByUrl,
    ) ?: return null
    val staleTargetUrls = LinkedHashSet<String>()
    for (target in snapshot.targets) {
        if (liveSourcesByUrl[target.bookSourceUrl]?.isValidTextRevision(target.expectedRevision) != true) {
            staleTargetUrls.add(target.bookSourceUrl)
        }
    }
    val retainedChangedTargetUrls = LinkedHashSet<String>()
    var retainedChangedClusterCount = 0
    for (guard in snapshot.clusterGuards) {
        if (!guard.areAllRetainedValid(liveSourcesByUrl::get)) {
            retainedChangedClusterCount++
            retainedChangedTargetUrls.addAll(guard.guardedTargetUrls)
        }
    }
    val actionableUrls = snapshot.targetUrls - staleTargetUrls - retainedChangedTargetUrls
    val boundedSnapshot = snapshot.copy(confirmedActionableUrls = actionableUrls)
    return DisableConfirmationPreview(
        snapshot = boundedSnapshot,
        depletedClusterCount = countDepletedEnabledClusters(sessionState.results, snapshot.targetUrls, liveSourcesByUrl),
        actionableDepletedClusterCount = countDepletedEnabledClusters(sessionState.results, actionableUrls, liveSourcesByUrl),
        retainedChangedClusterCount = retainedChangedClusterCount,
        staleTargetCount = staleTargetUrls.size,
        nonTextRemovedCount = nonTextRemovedCount,
        actionableTargetCount = actionableUrls.size,
        retainedChangedTargetUrls = retainedChangedTargetUrls,
        staleTargetUrls = staleTargetUrls,
    )
}

private class ClusterSelectionState(
    val members: List<SimilarityFilterItemResult>,
    val hasAnyEnabled: Boolean,
    var unselectedEnabled: Int,
    var unselectedValid: Int,
    val leaderRetainedBlocked: Boolean,
    val initialRetainedChanged: Boolean,
)

private fun buildClusterSelectionStates(
    sameSiteByCluster: Map<Int, List<SimilarityFilterItemResult>>,
    currentSelectedUrls: Set<String>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>?,
): Map<Int, ClusterSelectionState> {
    val states = HashMap<Int, ClusterSelectionState>(sameSiteByCluster.size * 4 / 3 + 1)
    for ((clusterId, members) in sameSiteByCluster) {
        var anyEnabled = false
        var unselEnabled = 0
        var unselValid = 0
        var hasUnselectedLeader = false
        for (m in members) {
            val enabledLive = isItemLiveEnabledRetained(m, liveSourcesByUrl)
            val validLive = isItemLiveValidText(m, liveSourcesByUrl)
            if (enabledLive) anyEnabled = true
            if (m.source.bookSourceUrl !in currentSelectedUrls) {
                if (!m.isDuplicate) hasUnselectedLeader = true
                if (enabledLive) unselEnabled++
                if (validLive) unselValid++
            }
        }
        val initialChanged = hasRetainedSourceChangedForPeers(
            peers = members,
            selectedUrls = currentSelectedUrls,
            liveSourcesByUrl = liveSourcesByUrl,
        )
        states[clusterId] = ClusterSelectionState(
            members = members,
            hasAnyEnabled = anyEnabled,
            unselectedEnabled = unselEnabled,
            unselectedValid = unselValid,
            // 勾选重复源只增选 isDuplicate 项，不会改变未勾选代表源状态，故未勾选代表源异常时整组可 O(1) 跳过
            leaderRetainedBlocked = initialChanged && hasUnselectedLeader,
            initialRetainedChanged = initialChanged,
        )
    }
    return states
}

internal fun computeDuplicateSelection(
    results: List<SimilarityFilterItemResult>,
    currentSelectedUrls: Set<String>,
    bookshelfCounts: Map<String, Int>,
    liveSourcesByUrl: Map<String, LiveBookSourceSnapshot>? = null,
): Pair<Set<String>, SelectDuplicateResult> {
    val dupItems = results
        .filter {
            it.status == SimilarityFilterStatus.PASSED &&
                it.isDuplicate &&
                it.source.bookSourceType == BookSourceType.default
        }
        // 优先勾选已停用/低分/较慢的重复项，若代表源已被手动勾选则优先保留次优启用源
        .sortedWith(
            compareBy<SimilarityFilterItemResult> { it.source.enabled }
                .thenBy { it.similarity }
                .thenByDescending { it.respondTime }
                .thenByDescending { it.source.bookSourceUrl }
        )
    if (dupItems.isEmpty()) {
        return currentSelectedUrls to SelectDuplicateResult(
            added = 0,
            skippedProtected = 0,
            totalEligible = 0,
        )
    }

    val clusterStates = buildClusterSelectionStates(
        sameSiteByCluster = results.groupSameSiteClusters(),
        currentSelectedUrls = currentSelectedUrls,
        liveSourcesByUrl = liveSourcesByUrl,
    )

    val next = LinkedHashSet(currentSelectedUrls)
    val retainedChangedClusterIds = HashSet<Int>()
    var added = 0
    var skippedProtected = 0
    var skippedKeepAvailable = 0
    var skippedCrossSiteAdvisory = 0
    var skippedStaleOrNonText = 0
    var totalEligible = 0

    for (item in dupItems) {
        if (item.duplicateMatchReason.isAdvisoryReview) {
            skippedCrossSiteAdvisory++
            continue
        }
        val url = item.source.bookSourceUrl
        val itemValid = isItemLiveValidText(item, liveSourcesByUrl)
        if (liveSourcesByUrl != null && !itemValid) {
            skippedStaleOrNonText++
            continue
        }
        val clusterId = item.duplicateClusterId
        val clusterState = if (clusterId > 0) clusterStates[clusterId] else null
        if (liveSourcesByUrl != null && clusterState != null) {
            val retainedChanged = when {
                clusterState.leaderRetainedBlocked -> true
                clusterState.initialRetainedChanged -> hasRetainedSourceChangedForPeers(
                    peers = clusterState.members,
                    selectedUrls = next,
                    liveSourcesByUrl = liveSourcesByUrl,
                    excludeUrl = url,
                )
                else -> false
            }
            if (retainedChanged) {
                retainedChangedClusterIds.add(clusterId)
                continue
            }
        }
        if (item.source.hasLoginUrl || (bookshelfCounts[url] ?: 0) > 0) {
            skippedProtected++
            continue
        }
        if (url in next) {
            totalEligible++
            continue
        }
        if (clusterId > 0) {
            val state = clusterState
            if (state == null || state.members.size <= 1) {
                skippedKeepAvailable++
                continue
            }
            val itemEnabled = isItemLiveEnabledRetained(item, liveSourcesByUrl)
            val canSelect = if (state.hasAnyEnabled) {
                state.unselectedEnabled - (if (itemEnabled) 1 else 0) > 0
            } else {
                state.unselectedValid - (if (itemValid) 1 else 0) > 0
            }
            if (!canSelect) {
                skippedKeepAvailable++
                continue
            }
            if (next.add(url)) {
                totalEligible++
                added++
                if (itemEnabled) state.unselectedEnabled--
                if (itemValid) state.unselectedValid--
            }
        } else {
            totalEligible++
            if (next.add(url)) added++
        }
    }

    return next to SelectDuplicateResult(
        added = added,
        skippedProtected = skippedProtected,
        skippedKeepAvailable = skippedKeepAvailable,
        skippedCrossSiteAdvisory = skippedCrossSiteAdvisory,
        totalEligible = totalEligible,
        skippedRetainedChanged = retainedChangedClusterIds.size,
        skippedStaleOrNonText = skippedStaleOrNonText,
    )
}
