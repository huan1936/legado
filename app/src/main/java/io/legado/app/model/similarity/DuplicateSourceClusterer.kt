package io.legado.app.model.similarity

/**
 * 通过书源的两阶段索引化去重聚类引擎（无状态纯函数，可在后台线程无锁执行）：
 * 1. 第一阶段（同站强聚类优先）：按 `(sourceHost, searchHost)` 二级建桶，并在单桶规模达到阈值时自动启用
 *    4×16-bit SimHash 鸽巢分桶索引，仅归并真实同站重复源（`CONTENT_AND_HOST` / `SAME_HOST`）；
 * 2. 第二阶段（跨簇待复核提示）：复用同一 4×16-bit SimHash 索引与 `sourceHost`/`searchHost` 首项映射，
 *    近线性完成 `CONTENT_FINGERPRINT` / `SAME_HOST_ADVISORY` / `SHARED_SEARCH_HOST` 归类，严格保持与顺序全量扫描一致的平局决胜。
 */
internal object DuplicateSourceClusterer {

    private const val SIMHASH_BAND_MASK = 0xFFFFL
    private const val SIMHASH_BAND_COUNT = 4
    private const val STAGE1_BAND_INDEX_THRESHOLD = 32

    private class DuplicateCluster(
        var id: Int,
        val orderIndex: Int,
        val leader: SimilarityFilterItemResult,
        val leaderSourceHost: String,
        val leaderSearchHost: String,
        var confirmedSize: Int = 1,
        var totalSize: Int = 1,
        var absorbed: Boolean = false,
        var parentCluster: DuplicateCluster? = null,
    ) {
        fun rootCluster(): DuplicateCluster {
            var cur = this
            while (cur.parentCluster != null) {
                cur = cur.parentCluster!!
            }
            return cur
        }
    }

    /**
     * 64-bit SimHash 4×16-bit 鸽巢分桶索引（适用于 `maxHammingDistance in 0..3`），
     * 同一指纹仅索引首次出现的最小 `orderIndex`（平局必胜），防止相同指纹桶退化为 O(N²)。
     */
    private class SimHashBandIndex(initialCapacity: Int = 16) {
        private val bandTables = Array(SIMHASH_BAND_COUNT) { HashMap<Int, ArrayList<Int>>() }
        private val seenFingerprints = HashSet<Long>(initialCapacity * 4 / 3 + 1)

        fun add(orderIndex: Int, fingerprint: Long) {
            if (!seenFingerprints.add(fingerprint)) return
            for (band in 0 until SIMHASH_BAND_COUNT) {
                val key = ((fingerprint ushr (band * 16)) and SIMHASH_BAND_MASK).toInt()
                bandTables[band].getOrPut(key) { ArrayList(2) }.add(orderIndex)
            }
        }

        fun forEachCandidate(
            fingerprint: Long,
            stamp: Int,
            visitedStamp: IntArray,
            action: (orderIndex: Int) -> Unit,
        ) {
            for (band in 0 until SIMHASH_BAND_COUNT) {
                val key = ((fingerprint ushr (band * 16)) and SIMHASH_BAND_MASK).toInt()
                val bucket = bandTables[band][key] ?: continue
                for (k in bucket.indices) {
                    val idx = bucket[k]
                    if (visitedStamp[idx] == stamp) continue
                    visitedStamp[idx] = stamp
                    action(idx)
                }
            }
        }
    }

    /**
     * 第一阶段子桶：小桶直接线性扫描（零额外分配），达到阈值后懒升级为 [SimHashBandIndex]，
     * 同时维护首项与首个无指纹簇实现 `SAME_HOST` 的 O(1) 定位。
     */
    private class IndexedClusterList(private val allowBandIndex: Boolean) {
        val clusters = ArrayList<DuplicateCluster>(2)
        var firstNullFingerprintCluster: DuplicateCluster? = null
            private set
        private var bandIndex: SimHashBandIndex? = null

        fun add(cluster: DuplicateCluster) {
            clusters.add(cluster)
            val fp = cluster.leader.contentFingerprint
            if (fp == null) {
                if (firstNullFingerprintCluster == null) firstNullFingerprintCluster = cluster
            } else {
                val existingIndex = bandIndex
                if (existingIndex != null) {
                    existingIndex.add(cluster.orderIndex, fp)
                } else if (allowBandIndex && clusters.size >= STAGE1_BAND_INDEX_THRESHOLD) {
                    val newIndex = SimHashBandIndex(clusters.size)
                    for (c in clusters) {
                        c.leader.contentFingerprint?.let { newIndex.add(c.orderIndex, it) }
                    }
                    bandIndex = newIndex
                }
            }
        }

        fun forEachFingerprintCandidate(
            fp: Long,
            allClusters: List<DuplicateCluster>,
            stamp: Int,
            visitedStamp: IntArray,
            action: (DuplicateCluster) -> Unit,
        ) {
            val idx = bandIndex
            if (idx != null) {
                idx.forEachCandidate(fp, stamp, visitedStamp) { orderIdx ->
                    action(allClusters[orderIdx])
                }
            } else {
                for (c in clusters) {
                    if (c.leader.contentFingerprint != null) action(c)
                }
            }
        }
    }

    private class SourceHostClusterBucket(private val allowBandIndex: Boolean) {
        val allClusters = IndexedClusterList(allowBandIndex)
        val emptySearchHostClusters = IndexedClusterList(allowBandIndex)
        val bySearchHost = HashMap<String, IndexedClusterList>(2)

        fun add(cluster: DuplicateCluster) {
            allClusters.add(cluster)
            if (cluster.leaderSearchHost.isEmpty()) {
                emptySearchHostClusters.add(cluster)
            } else {
                bySearchHost.getOrPut(cluster.leaderSearchHost) { IndexedClusterList(allowBandIndex) }.add(cluster)
            }
        }

        inline fun forEachCompatibleList(searchHost: String, action: (IndexedClusterList) -> Unit) {
            if (searchHost.isEmpty()) {
                action(allClusters)
            } else {
                bySearchHost[searchHost]?.let(action)
                if (emptySearchHostClusters.clusters.isNotEmpty()) action(emptySearchHostClusters)
            }
        }
    }

    private data class AssignedClusterEntry(
        val item: SimilarityFilterItemResult,
        val cluster: DuplicateCluster,
        val peer: SimilarityFilterItemResult,
        val reason: DuplicateMatchReason,
    )

    private data class DuplicateAnnotation(
        val isDuplicate: Boolean,
        val clusterId: Int,
        val clusterSize: Int,
        val confirmedSameSiteClusterSize: Int,
        val matchReason: DuplicateMatchReason,
        val leaderUrl: String,
        val leaderName: String,
        val hint: String,
    ) {
        companion object {
            val EMPTY = DuplicateAnnotation(
                isDuplicate = false,
                clusterId = 0,
                clusterSize = 0,
                confirmedSameSiteClusterSize = 0,
                matchReason = DuplicateMatchReason.NONE,
                leaderUrl = "",
                leaderName = "",
                hint = "",
            )
        }
    }

    private fun SimilarityFilterItemResult.withAnnotation(ann: DuplicateAnnotation): SimilarityFilterItemResult {
        if (isDuplicate == ann.isDuplicate &&
            duplicateClusterId == ann.clusterId &&
            duplicateClusterSize == ann.clusterSize &&
            confirmedSameSiteClusterSize == ann.confirmedSameSiteClusterSize &&
            duplicateMatchReason == ann.matchReason &&
            duplicateOfSourceUrl == ann.leaderUrl &&
            duplicateOfSourceName == ann.leaderName &&
            duplicateHint == ann.hint
        ) {
            return this
        }
        return copy(
            duplicateHint = ann.hint,
            isDuplicate = ann.isDuplicate,
            duplicateClusterId = ann.clusterId,
            duplicateClusterSize = ann.clusterSize,
            confirmedSameSiteClusterSize = ann.confirmedSameSiteClusterSize,
            duplicateMatchReason = ann.matchReason,
            duplicateOfSourceUrl = ann.leaderUrl,
            duplicateOfSourceName = ann.leaderName,
        )
    }

    private fun describeDuplicateAdvantage(
        item: SimilarityFilterItemResult,
        leader: SimilarityFilterItemResult,
    ): String = when {
        leader.source.enabled && !item.source.enabled -> "已停用"
        leader.similarity > item.similarity -> "相似度较低"
        leader.respondTime < item.respondTime -> "响应较慢"
        else -> ""
    }

    private fun formatDuplicateHint(
        reason: DuplicateMatchReason,
        advantage: String,
        leaderName: String,
    ): String {
        val advPrefix = if (advantage.isNotEmpty()) "$advantage，" else ""
        return when (reason) {
            DuplicateMatchReason.NONE -> ""
            DuplicateMatchReason.CONTENT_AND_HOST -> "同站内容重复（${advPrefix}保留 $leaderName）"
            DuplicateMatchReason.CONTENT_FINGERPRINT -> "跨站单章相似·待复核（代表 $leaderName）"
            DuplicateMatchReason.SHARED_SEARCH_HOST -> "共用搜索域·待复核（代表 $leaderName）"
            DuplicateMatchReason.SAME_HOST_ADVISORY -> "同标识域名·待复核（${advPrefix}代表 $leaderName）"
            DuplicateMatchReason.SAME_HOST -> "同站重复（${advPrefix}保留 $leaderName）"
        }
    }

    fun annotate(
        items: List<SimilarityFilterItemResult>,
        maxHammingDistance: Int = TextSimilarity.DEFAULT_SIMHASH_MAX_HAMMING_DISTANCE,
    ): List<SimilarityFilterItemResult> {
        val passedSorted = items
            .filter { it.status == SimilarityFilterStatus.PASSED }
            .sortedWith(
                compareByDescending<SimilarityFilterItemResult> { it.source.enabled }
                    .thenByDescending { it.similarity }
                    .thenBy { it.respondTime }
                    .thenBy { it.source.bookSourceUrl }
            )
        if (passedSorted.isEmpty()) {
            return items.map { it.withAnnotation(DuplicateAnnotation.EMPTY) }
        }

        val useBandIndex = maxHammingDistance in 0 until SIMHASH_BAND_COUNT
        val (clusters, assigned) = clusterSameSite(passedSorted, maxHammingDistance, useBandIndex)
        absorbCrossSiteAdvisories(clusters, assigned, maxHammingDistance, useBandIndex)
        return applyAnnotations(items, clusters, assigned)
    }

    private fun clusterSameSite(
        passedSorted: List<SimilarityFilterItemResult>,
        maxHammingDistance: Int,
        useBandIndex: Boolean,
    ): Pair<List<DuplicateCluster>, HashMap<String, AssignedClusterEntry>> {
        val clusters = ArrayList<DuplicateCluster>(passedSorted.size)
        val clustersBySourceHost = HashMap<String, SourceHostClusterBucket>(passedSorted.size)
        val assigned = HashMap<String, AssignedClusterEntry>(passedSorted.size * 4 / 3 + 1)
        val visitedStamp = IntArray(passedSorted.size)
        var stamp = 0

        for (item in passedSorted) {
            val url = item.source.bookSourceUrl
            val fp = item.contentFingerprint
            val sourceHost = BookSourceUrlNormalizer.extractHttpHost(url).orEmpty()
            val searchHost = item.hostKey

            var matchedCluster: DuplicateCluster? = null
            var matchReason = DuplicateMatchReason.NONE

            val hostBucket = if (sourceHost.isNotEmpty()) clustersBySourceHost[sourceHost] else null
            if (hostBucket != null) {
                if (fp != null) {
                    var bestDistance = maxHammingDistance + 1
                    var bestOrder = Int.MAX_VALUE
                    val queryStamp = ++stamp
                    hostBucket.forEachCompatibleList(searchHost) { list ->
                        list.forEachFingerprintCandidate(fp, clusters, queryStamp, visitedStamp) { cluster ->
                            val leaderFp = cluster.leader.contentFingerprint ?: return@forEachFingerprintCandidate
                            val dist = TextSimilarity.hammingDistance(fp, leaderFp)
                            if (dist <= maxHammingDistance &&
                                (dist < bestDistance || (dist == bestDistance && cluster.orderIndex < bestOrder))
                            ) {
                                bestDistance = dist
                                bestOrder = cluster.orderIndex
                                matchedCluster = cluster
                            }
                        }
                    }
                    if (matchedCluster != null) {
                        matchReason = DuplicateMatchReason.CONTENT_AND_HOST
                    }
                }

                if (matchedCluster == null) {
                    var bestSameHost: DuplicateCluster? = null
                    hostBucket.forEachCompatibleList(searchHost) { list ->
                        val candidate = if (fp == null) list.clusters.firstOrNull() else list.firstNullFingerprintCluster
                        if (candidate != null && (bestSameHost == null || candidate.orderIndex < bestSameHost!!.orderIndex)) {
                            bestSameHost = candidate
                        }
                    }
                    if (bestSameHost != null) {
                        matchedCluster = bestSameHost
                        matchReason = DuplicateMatchReason.SAME_HOST
                    }
                }
            }

            val matched = matchedCluster
            if (matched != null) {
                matched.confirmedSize++
                matched.totalSize++
                assigned[url] = AssignedClusterEntry(item, matched, matched.leader, matchReason)
            } else {
                val newCluster = DuplicateCluster(
                    id = clusters.size + 1,
                    orderIndex = clusters.size,
                    leader = item,
                    leaderSourceHost = sourceHost,
                    leaderSearchHost = searchHost,
                )
                clusters.add(newCluster)
                if (sourceHost.isNotEmpty()) {
                    clustersBySourceHost.getOrPut(sourceHost) { SourceHostClusterBucket(useBandIndex) }.add(newCluster)
                }
                assigned[url] = AssignedClusterEntry(item, newCluster, item, DuplicateMatchReason.NONE)
            }
        }
        return clusters to assigned
    }

    private fun absorbCrossSiteAdvisories(
        clusters: List<DuplicateCluster>,
        assigned: HashMap<String, AssignedClusterEntry>,
        maxHammingDistance: Int,
        useBandIndex: Boolean,
    ) {
        val bandIndex = if (useBandIndex) SimHashBandIndex(clusters.size) else null
        val visitedStamp = if (useBandIndex) IntArray(clusters.size) else null
        val firstClusterBySourceHost = HashMap<String, DuplicateCluster>(clusters.size)
        val firstClusterBySearchHost = HashMap<String, DuplicateCluster>(clusters.size)

        for (i in clusters.indices) {
            val cluster = clusters[i]
            if (!cluster.absorbed && cluster.confirmedSize == 1) {
                val fp = cluster.leader.contentFingerprint
                var matchedEarlier: DuplicateCluster? = null
                var advisoryReason = DuplicateMatchReason.NONE

                if (fp != null) {
                    var bestDistance = maxHammingDistance + 1
                    var bestIndex = Int.MAX_VALUE
                    if (bandIndex != null && visitedStamp != null) {
                        bandIndex.forEachCandidate(fp, i + 1, visitedStamp) { j ->
                            val earlier = clusters[j]
                            val earlierFp = earlier.leader.contentFingerprint ?: return@forEachCandidate
                            val dist = TextSimilarity.hammingDistance(fp, earlierFp)
                            if (dist <= maxHammingDistance &&
                                (dist < bestDistance || (dist == bestDistance && j < bestIndex))
                            ) {
                                bestDistance = dist
                                bestIndex = j
                                matchedEarlier = earlier
                            }
                        }
                    } else {
                        for (j in 0 until i) {
                            val earlier = clusters[j]
                            val earlierFp = earlier.leader.contentFingerprint ?: continue
                            val dist = TextSimilarity.hammingDistance(fp, earlierFp)
                            if (dist <= maxHammingDistance && dist < bestDistance) {
                                bestDistance = dist
                                matchedEarlier = earlier
                            }
                        }
                    }
                    if (matchedEarlier != null) {
                        advisoryReason = DuplicateMatchReason.CONTENT_FINGERPRINT
                    }
                }

                if (matchedEarlier == null && cluster.leaderSourceHost.isNotEmpty()) {
                    firstClusterBySourceHost[cluster.leaderSourceHost]?.let {
                        matchedEarlier = it
                        advisoryReason = DuplicateMatchReason.SAME_HOST_ADVISORY
                    }
                }

                if (matchedEarlier == null && cluster.leaderSearchHost.isNotEmpty()) {
                    firstClusterBySearchHost[cluster.leaderSearchHost]?.let {
                        matchedEarlier = it
                        advisoryReason = DuplicateMatchReason.SHARED_SEARCH_HOST
                    }
                }

                val targetEarlier = matchedEarlier
                if (targetEarlier != null) {
                    val rootCluster = targetEarlier.rootCluster()
                    cluster.absorbed = true
                    cluster.parentCluster = rootCluster
                    rootCluster.totalSize++
                    assigned[cluster.leader.source.bookSourceUrl] = AssignedClusterEntry(
                        item = cluster.leader,
                        cluster = rootCluster,
                        peer = targetEarlier.leader,
                        reason = advisoryReason,
                    )
                }
            }

            // 按原始顺序纳入前序索引供后续簇检索
            if (bandIndex != null) {
                cluster.leader.contentFingerprint?.let { bandIndex.add(i, it) }
            }
            if (cluster.leaderSourceHost.isNotEmpty()) {
                firstClusterBySourceHost.putIfAbsent(cluster.leaderSourceHost, cluster)
            }
            if (cluster.leaderSearchHost.isNotEmpty()) {
                firstClusterBySearchHost.putIfAbsent(cluster.leaderSearchHost, cluster)
            }
        }
    }

    private fun applyAnnotations(
        items: List<SimilarityFilterItemResult>,
        clusters: List<DuplicateCluster>,
        assigned: Map<String, AssignedClusterEntry>,
    ): List<SimilarityFilterItemResult> {
        var nextClusterId = 1
        for (cluster in clusters) {
            if (!cluster.absorbed) {
                cluster.id = nextClusterId++
            }
        }

        val annotationByUrl = HashMap<String, DuplicateAnnotation>(assigned.size * 4 / 3 + 1)
        for ((url, entry) in assigned) {
            val isDup = entry.reason != DuplicateMatchReason.NONE
            val leaderUrl = if (isDup) entry.peer.source.bookSourceUrl else ""
            val leaderName = if (isDup) entry.peer.source.bookSourceName.ifBlank { leaderUrl } else ""
            val advantage = if (isDup) describeDuplicateAdvantage(entry.item, entry.peer) else ""
            annotationByUrl[url] = DuplicateAnnotation(
                isDuplicate = isDup,
                clusterId = entry.cluster.id,
                clusterSize = entry.cluster.totalSize,
                confirmedSameSiteClusterSize = if (entry.reason.isAdvisoryReview) 1 else entry.cluster.confirmedSize,
                matchReason = entry.reason,
                leaderUrl = leaderUrl,
                leaderName = leaderName,
                hint = formatDuplicateHint(entry.reason, advantage, leaderName),
            )
        }

        return items.map { item ->
            val ann = if (item.status == SimilarityFilterStatus.PASSED) {
                annotationByUrl[item.source.bookSourceUrl] ?: DuplicateAnnotation.EMPTY
            } else {
                DuplicateAnnotation.EMPTY
            }
            item.withAnnotation(ann)
        }
    }
}
