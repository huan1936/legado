package io.legado.app.ui.book.source.filter

import android.content.Context
import io.legado.app.R
import io.legado.app.help.source.RevisionCheckedBatchResult
import io.legado.app.model.similarity.BenchmarkValidationError
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterStatus
import java.util.EnumMap
import java.util.Locale

/**
 * 单趟 O(N) 汇总全部状态与四大预览分组计数，消除 UI 反复全量扫描结果列表。
 */
internal data class SimilarityResultSummary(
    val totalCount: Int,
    val statusCounts: Map<SimilarityFilterStatus, Int>,
    val recommendKeepCount: Int,
    val recommendDisableCount: Int,
    val needsReviewCount: Int,
    val contentMismatchCount: Int,
) {
    fun countFor(filter: SimilarityResultFilter): Int = when (filter) {
        SimilarityResultFilter.ALL -> totalCount
        SimilarityResultFilter.RECOMMEND_KEEP -> recommendKeepCount
        SimilarityResultFilter.RECOMMEND_DISABLE -> recommendDisableCount
        SimilarityResultFilter.NEEDS_REVIEW -> needsReviewCount
        SimilarityResultFilter.CONTENT_MISMATCH -> contentMismatchCount
        SimilarityResultFilter.PASSED -> statusCounts[SimilarityFilterStatus.PASSED] ?: 0
        SimilarityResultFilter.BOOK_NOT_FOUND -> statusCounts[SimilarityFilterStatus.BOOK_NOT_FOUND] ?: 0
        SimilarityResultFilter.CHAPTER_NOT_FOUND -> statusCounts[SimilarityFilterStatus.CHAPTER_NOT_FOUND] ?: 0
        SimilarityResultFilter.LENGTH_MISMATCH -> statusCounts[SimilarityFilterStatus.LENGTH_MISMATCH] ?: 0
        SimilarityResultFilter.LOW_SIMILARITY -> statusCounts[SimilarityFilterStatus.LOW_SIMILARITY] ?: 0
        SimilarityResultFilter.NETWORK_OR_ERROR -> statusCounts[SimilarityFilterStatus.NETWORK_OR_ERROR] ?: 0
        SimilarityResultFilter.UNSUPPORTED_NO_SEARCH -> statusCounts[SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH] ?: 0
    }

    fun formatSummaryLine(finished: Boolean): String {
        val passed = statusCounts[SimilarityFilterStatus.PASSED] ?: 0
        val noBook = statusCounts[SimilarityFilterStatus.BOOK_NOT_FOUND] ?: 0
        val noChapter = statusCounts[SimilarityFilterStatus.CHAPTER_NOT_FOUND] ?: 0
        val badLen = statusCounts[SimilarityFilterStatus.LENGTH_MISMATCH] ?: 0
        val lowSim = statusCounts[SimilarityFilterStatus.LOW_SIMILARITY] ?: 0
        val err = statusCounts[SimilarityFilterStatus.NETWORK_OR_ERROR] ?: 0
        val noSearch = statusCounts[SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH] ?: 0
        return if (finished) {
            buildString {
                append("保留 $recommendKeepCount · 重复 $recommendDisableCount · 待复核 $needsReviewCount · 不符 $contentMismatchCount（通过 $passed")
                if (noSearch > 0) append(" · 无搜索 $noSearch")
                append("）")
            }
        } else {
            buildString {
                append("通过 $passed · 无书 $noBook · 缺章 $noChapter · 字数不符 $badLen · 相似度低 $lowSim · 异常 $err")
                if (noSearch > 0) append(" · 无搜索 $noSearch")
            }
        }
    }

    companion object {
        fun from(results: List<SimilarityFilterItemResult>): SimilarityResultSummary {
            val statusCounts = EnumMap<SimilarityFilterStatus, Int>(SimilarityFilterStatus::class.java)
            var keep = 0
            var disable = 0
            var review = 0
            var mismatch = 0
            for (item in results) {
                statusCounts[item.status] = (statusCounts[item.status] ?: 0) + 1
                val needsReview = isNeedsManualReview(item)
                when {
                    needsReview -> review++
                    item.status == SimilarityFilterStatus.PASSED && !item.isDuplicate -> keep++
                    item.status == SimilarityFilterStatus.PASSED && item.isDuplicate -> disable++
                    item.status.isContentMismatch -> mismatch++
                }
            }
            return SimilarityResultSummary(
                totalCount = results.size,
                statusCounts = statusCounts,
                recommendKeepCount = keep,
                recommendDisableCount = disable,
                needsReviewCount = review,
                contentMismatchCount = mismatch,
            )
        }
    }
}

internal object SourceSimilarityFilterFormatter {

    fun filterChipLabel(context: Context, filter: SimilarityResultFilter, count: Int): String {
        val base = when (filter) {
            SimilarityResultFilter.ALL -> "全部"
            SimilarityResultFilter.RECOMMEND_KEEP -> context.getString(R.string.similarity_filter_group_keep)
            SimilarityResultFilter.RECOMMEND_DISABLE -> context.getString(R.string.similarity_filter_group_disable)
            SimilarityResultFilter.NEEDS_REVIEW -> context.getString(R.string.similarity_filter_group_review)
            SimilarityResultFilter.CONTENT_MISMATCH -> context.getString(R.string.similarity_filter_group_mismatch)
            SimilarityResultFilter.PASSED -> SimilarityFilterStatus.PASSED.label(context)
            SimilarityResultFilter.BOOK_NOT_FOUND -> SimilarityFilterStatus.BOOK_NOT_FOUND.label(context)
            SimilarityResultFilter.CHAPTER_NOT_FOUND -> SimilarityFilterStatus.CHAPTER_NOT_FOUND.label(context)
            SimilarityResultFilter.LENGTH_MISMATCH -> SimilarityFilterStatus.LENGTH_MISMATCH.label(context)
            SimilarityResultFilter.LOW_SIMILARITY -> SimilarityFilterStatus.LOW_SIMILARITY.label(context)
            SimilarityResultFilter.NETWORK_OR_ERROR -> SimilarityFilterStatus.NETWORK_OR_ERROR.label(context)
            SimilarityResultFilter.UNSUPPORTED_NO_SEARCH -> SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH.label(context)
        }
        return "$base($count)"
    }

    fun formatValidationError(error: BenchmarkValidationError): String = when (error) {
        BenchmarkValidationError.EMPTY_BOOK_NAME -> "请输入书名"
        BenchmarkValidationError.INVALID_BOOK_NAME -> "书名缺少有效文字，无法匹配搜索结果"
        BenchmarkValidationError.EMPTY_CHAPTER_TITLE -> "请输入章节名"
        BenchmarkValidationError.INVALID_CHAPTER_TITLE -> "章节名缺少有效文字或章号，无法定位目录"
        BenchmarkValidationError.CONTENT_TOO_SHORT -> "基准正文有效字数过少（至少 20 字）"
    }

    fun formatMatchedBookTag(bookName: String, author: String, separator: String = "/"): String {
        if (bookName.isBlank()) return ""
        return if (author.isNotBlank()) "《$bookName》$separator$author" else "《$bookName》"
    }

    fun formatSelectDuplicatesToast(result: SelectDuplicateResult): String {
        val skipNotes = buildList {
            if (result.skippedRetainedChanged > 0) add("${result.skippedRetainedChanged} 个保留源已变更/停用的分组")
            if (result.skippedStaleOrNonText > 0) add("${result.skippedStaleOrNonText} 个已变更/非文本源")
            if (result.skippedProtected > 0) add("${result.skippedProtected} 个书架在用/需登录源")
            if (result.skippedKeepAvailable > 0) add("${result.skippedKeepAvailable} 个每组最后可用源")
            if (result.skippedCrossSiteAdvisory > 0) add("${result.skippedCrossSiteAdvisory} 个跨站/证据不足待复核源")
        }
        val skipSuffix = if (skipNotes.isNotEmpty()) "（已跳过 ${skipNotes.joinToString("、")}）" else ""
        val refreshHint = if (result.skippedRetainedChanged > 0 || result.skippedStaleOrNonText > 0) {
            "，请重新过滤刷新"
        } else {
            ""
        }
        return when {
            result.added > 0 -> "已勾选 ${result.added} 个同站重复源$skipSuffix$refreshHint"
            result.totalEligible > 0 -> "所有可自动勾选的同站重复源均已勾选$skipSuffix$refreshHint"
            skipNotes.isNotEmpty() -> "未自动勾选重复源$skipSuffix$refreshHint"
            else -> "暂无可勾选的重复源"
        }
    }

    fun formatDisableConfirmMessage(
        context: Context,
        preview: DisableConfirmationPreview,
        bookshelfCounts: Map<String, Int>,
    ): String {
        val snapshot = preview.snapshot
        val actionableTargets = snapshot.actionableTargets
        val skippedCount = snapshot.targets.size - actionableTargets.size
        val statusCounts = actionableTargets.groupingBy { it.status }.eachCount()
        val breakdownParts = SimilarityFilterStatus.entries.mapNotNull { status ->
            val count = statusCounts[status] ?: 0
            if (count > 0) "${status.label(context)} $count" else null
        }
        val inShelfCount = actionableTargets.count { (bookshelfCounts[it.bookSourceUrl] ?: 0) > 0 }
        val loginCount = actionableTargets.count { it.hasLoginUrl }
        val warnings = buildList {
            if (preview.retainedChangedClusterCount > 0) {
                add("⚠️ 注意：有 ${preview.retainedChangedClusterCount} 个通过聚类的保留源已停用、变更或转为非文本，已跳过对应分组，请重新过滤刷新！")
            }
            if (preview.staleTargetCount > 0) {
                add("⚠️ 注意：有 ${preview.staleTargetCount} 个所选书源已变更、删除或转为非文本源，执行时将跳过！")
            }
            if (inShelfCount > 0) {
                add("⚠️ 注意：包含 $inShelfCount 个书架书籍正在使用的书源！")
            }
            if (preview.actionableDepletedClusterCount > 0) {
                add("⚠️ 注意：有 ${preview.actionableDepletedClusterCount} 个通过同站聚类在本次操作后将没有剩余启用书源！")
            }
            if (loginCount > 0) {
                add("⚠️ 注意：包含 $loginCount 个需要登录的书源。")
            }
        }
        return buildString {
            if (skippedCount > 0) {
                append("将禁用 ${actionableTargets.size} 个有效书源（已选 ${snapshot.targets.size} 个，其中 $skippedCount 个因变更或保留源变化将跳过；不会删除书源）。")
            } else {
                append("将禁用已勾选的 ${actionableTargets.size} 个书源（不会删除书源）。")
            }
            if (breakdownParts.isNotEmpty()) {
                append("\n包含：${breakdownParts.joinToString(" · ")}")
            }
            if (warnings.isNotEmpty()) {
                append("\n\n").append(warnings.joinToString("\n"))
            }
        }
    }

    fun formatDisableResultToast(result: RevisionCheckedBatchResult): String {
        if (result.skippedCount == 0) {
            return "已禁用 ${result.succeededCount} 个书源"
        }
        val reasons = buildList {
            if (result.skippedRetainedChangedUrls.isNotEmpty()) {
                add("${result.skippedRetainedChangedUrls.size} 个保留源已停用/变更的分组书源")
            }
            if (result.skippedNonTextUrls.isNotEmpty()) {
                add("${result.skippedNonTextUrls.size} 个已转为非文本的书源")
            }
            val otherSkipped = result.skippedChangedUrls.size +
                result.skippedInvalidRevisionUrls.size +
                result.skippedMissingUrls.size
            if (otherSkipped > 0) {
                add("$otherSkipped 个已变更/不存在的书源")
            }
            if (result.skippedPreviewExcludedUrls.isNotEmpty()) {
                add("${result.skippedPreviewExcludedUrls.size} 个确认前已排除的书源")
            }
        }.joinToString("、")
        return if (result.succeededCount == 0) {
            "未禁用书源，已跳过 $reasons，请重新过滤刷新"
        } else {
            "已禁用 ${result.succeededCount} 个书源，已跳过 $reasons，请重新过滤刷新"
        }
    }

    fun formatCompareHeader(context: Context, item: SimilarityFilterItemResult): String {
        val statusLabel = item.status.label(context)
        val matchedBookInfo = formatMatchedBookTag(item.matchedBookName, item.matchedAuthor, separator = " / ")
        return buildList {
            add(item.source.bookSourceName.ifBlank { item.source.bookSourceUrl })
            if (matchedBookInfo.isNotBlank()) add(matchedBookInfo)
            add(item.matchedChapterTitle.ifBlank { statusLabel })
        }.joinToString(" · ")
    }

    fun formatCompareMetrics(context: Context, item: SimilarityFilterItemResult): String {
        val statusLabel = item.status.label(context)
        val ratio = String.format(Locale.ROOT, " (%.2fx)", item.lengthRatio)
        return when (item.status) {
            SimilarityFilterStatus.PASSED,
            SimilarityFilterStatus.LOW_SIMILARITY -> buildString {
                append("综合相似度 ${(item.similarity * 100f).toInt()}%")
                append("（双向重合 ${(item.jaccard * 100f).toInt()}% / 包含率 ${(item.containment * 100f).toInt()}%）\n")
                append("字数 ${item.candidateCleanLength}/${item.benchmarkCleanLength}$ratio · 耗时 ${item.respondTime}ms")
                if (item.status == SimilarityFilterStatus.PASSED &&
                    (item.isDuplicate || item.isClusterBest)
                ) {
                    append("\n聚类 #${item.duplicateClusterId} · ")
                    if (item.isDuplicate) {
                        append(item.duplicateHint)
                    } else {
                        append(context.getString(R.string.similarity_filter_cluster_best_badge, item.confirmedSameSiteClusterSize))
                    }
                }
            }
            SimilarityFilterStatus.LENGTH_MISMATCH ->
                "$statusLabel · 字数 ${item.candidateCleanLength}/${item.benchmarkCleanLength}$ratio · 耗时 ${item.respondTime}ms"
            else -> buildString {
                append(statusLabel)
                if (item.candidateCleanLength > 0) {
                    append(" · 字数 ${item.candidateCleanLength}/${item.benchmarkCleanLength}$ratio")
                    if (item.similarity > 0f) append(" · 相似度 ${(item.similarity * 100f).toInt()}%")
                }
                if (item.respondTime > 0L) append(" · 耗时 ${item.respondTime}ms")
                if (item.detail.isNotBlank()) append("\n${item.detail}")
            }
        }
    }
}
