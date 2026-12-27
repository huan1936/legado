package io.legado.app.service

import android.os.SystemClock
import com.script.ScriptException
import io.legado.app.constant.BookSourceType
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SearchBook
import io.legado.app.data.entities.SourceSimilarityFilterRecord
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.TocEmptyException
import io.legado.app.help.http.FailOnTransientHttpError
import io.legado.app.help.http.SubRequestConcurrencyLimit
import io.legado.app.help.http.findTransientHttpStatusException
import io.legado.app.help.source.SuppressSourceNavigation
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.model.similarity.ChapterCandidate
import io.legado.app.model.similarity.ChapterMatchResult
import io.legado.app.model.similarity.ChapterTitleMatcher
import io.legado.app.model.similarity.ContentNormalizer
import io.legado.app.model.similarity.GranularityMismatchReason
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SplitChapterAggregation
import io.legado.app.model.similarity.TextSimilarity
import io.legado.app.model.webBook.WebBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.htmlunit.corejs.javascript.WrappedException
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * 单书源相似度评估管线（独立于前台服务生命周期，负责缓存复用、同域限流、搜书/目录/正文抓取与相似度打分）。
 */
internal object SourceSimilarityEvaluator {

    private const val STAGE_CAP_SEARCH_MS = 10_000L
    private const val STAGE_CAP_INFO_MS = 8_000L
    private const val STAGE_CAP_TOC_MS = 10_000L
    private const val STAGE_CAP_CONTENT_MS = 12_000L
    private const val MIN_BUDGET_FOR_EXTRA_MS = 5_000L
    private const val MAX_IO_RETRIES = 1
    private const val MAX_BOOK_CANDIDATES = 2
    private const val PREVIEW_MAX_CHARS = 1500

    private sealed interface LoadedTextSource {
        data class Deleted(val hostKey: String) : LoadedTextSource
        data object NonText : LoadedTextSource
        data class NoSearch(val part: BookSourcePart, val source: BookSource, val hostKey: String) : LoadedTextSource
        data class Ready(val part: BookSourcePart, val source: BookSource, val hostKey: String) : LoadedTextSource
    }

    private data class PipelineEvaluationResult(
        val item: SimilarityFilterItemResult,
        val hasMultipleCandidates: Boolean = false,
    )

    private class SourceBudgetExceededException : Exception()

    /**
     * 按域名轮询交错待检书源，减少并发 > 1 时的同域队头阻塞。
     */
    fun interleaveTargetsByHost(targets: List<BookSourcePart>): List<BookSourcePart> {
        if (targets.size <= 2) return targets
        val buckets = LinkedHashMap<String, ArrayDeque<BookSourcePart>>()
        for (part in targets) {
            val host = BookSourceUrlNormalizer.extractHttpHost(part.bookSourceUrl) ?: part.bookSourceUrl
            buckets.getOrPut(host) { ArrayDeque() }.addLast(part)
        }
        if (buckets.size <= 1) return targets
        val result = ArrayList<BookSourcePart>(targets.size)
        val activeQueues = ArrayDeque(buckets.values)
        while (activeQueues.isNotEmpty()) {
            val queue = activeQueues.removeFirst()
            result.add(queue.removeFirst())
            if (queue.isNotEmpty()) {
                activeQueues.addLast(queue)
            }
        }
        return result
    }

    suspend fun evaluateOneSource(
        selected: BookSourcePart,
        benchmark: SimilarityFilterBenchmark,
        benchmarkHash: String,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        cachedRecord: SourceSimilarityFilterRecord?,
        globalSemaphore: Semaphore,
        hostSemaphores: ConcurrentHashMap<String, Semaphore>,
        perHostLimit: Int,
        db: AppDatabase = appDb,
    ): SimilarityFilterItemResult? {
        val initialHostFallback = BookSourceUrlNormalizer.extractRateLimitHostKey(null, selected.bookSourceUrl)
        val initialLoaded = loadTextSource(db, selected.bookSourceUrl, initialHostFallback)
        val initialReady = when (initialLoaded) {
            is LoadedTextSource.Deleted -> return deletedItem(selected, benchmarkCleanLen, initialLoaded.hostKey)
            LoadedTextSource.NonText -> return null
            is LoadedTextSource.NoSearch -> return handleNoSearchSource(
                db = db,
                loaded = initialLoaded,
                benchmark = benchmark,
                benchmarkHash = benchmarkHash,
                benchmarkCleanLen = benchmarkCleanLen,
                cachedRecord = cachedRecord,
            )
            is LoadedTextSource.Ready -> initialLoaded
        }

        // 增量模式复用判断（基于当前 sourceRevision + 当前阈值重算 + 内容指纹/多候选一致性校验）
        tryBuildCachedResult(
            part = initialReady.part,
            hostKey = initialReady.hostKey,
            benchmark = benchmark,
            benchmarkCleanLen = benchmarkCleanLen,
            cachedRecord = cachedRecord,
        )?.let { return it }

        // 按固定偏序先获取同域名信号量再获取全局信号量，消除同域名队头阻塞且无死锁风险；缓存命中与无搜索书源不占用槽位
        val hostSem = hostSemaphores.computeIfAbsent(initialReady.hostKey) { Semaphore(perHostLimit) }
        hostSem.acquire()
        return try {
            val result = run {
                globalSemaphore.acquire()
                try {
                    currentCoroutineContext().ensureActive()
                    val currentReady = when (val currentLoaded = loadTextSource(db, selected.bookSourceUrl, initialReady.hostKey)) {
                        is LoadedTextSource.Deleted -> return@run deletedItem(selected, benchmarkCleanLen, currentLoaded.hostKey)
                        LoadedTextSource.NonText -> return@run null
                        is LoadedTextSource.NoSearch -> return@run handleNoSearchSource(
                            db = db,
                            loaded = currentLoaded,
                            benchmark = benchmark,
                            benchmarkHash = benchmarkHash,
                            benchmarkCleanLen = benchmarkCleanLen,
                            cachedRecord = null,
                        )
                        is LoadedTextSource.Ready -> currentLoaded
                    }

                    val startAt = SystemClock.elapsedRealtime()
                    val deadline = startAt + benchmark.timeoutSeconds * 1000L
                    val pipelineResult = withContext(
                        SuppressSourceNavigation +
                            FailOnTransientHttpError +
                            SubRequestConcurrencyLimit(1)
                    ) {
                        runSingleSourcePipeline(
                            source = currentReady.source,
                            selected = currentReady.part,
                            benchmark = benchmark,
                            benchmarkClean = benchmarkClean,
                            benchmarkCleanLen = benchmarkCleanLen,
                            deadline = deadline,
                            startAt = startAt,
                            hostKey = currentReady.hostKey,
                        )
                    }

                    // 抓取完成后再次确认未被替换为非文本源，再落库与返回结果
                    val latestPartAfterFetch = withContext(Dispatchers.IO) {
                        db.bookSourceDao.getBookSourcePart(selected.bookSourceUrl)
                    }
                    if (latestPartAfterFetch != null &&
                        latestPartAfterFetch.bookSourceType != BookSourceType.default
                    ) {
                        return@run null
                    }
                    withContext(Dispatchers.IO) {
                        persistRecord(
                            db = db,
                            source = currentReady.source,
                            item = pipelineResult.item,
                            benchmark = benchmark,
                            benchmarkHash = benchmarkHash,
                            hasMultipleCandidates = pipelineResult.hasMultipleCandidates,
                        )
                    }
                    pipelineResult.item
                } finally {
                    globalSemaphore.release()
                }
            }
            // 同域名释放前的轻量抖动放在全局信号量外：不占全局并发槽，取消时直接跳过进入 finally 释放 hostSem
            if (result != null) {
                delay(150L)
            }
            result
        } finally {
            hostSem.release()
        }
    }

    private suspend fun loadTextSource(
        db: AppDatabase,
        bookSourceUrl: String,
        fallbackHostKey: String,
    ): LoadedTextSource = withContext(Dispatchers.IO) {
        val (part, source) = db.runInTransaction(Callable {
            val p = db.bookSourceDao.getBookSourcePart(bookSourceUrl)
            val s = if (p != null) db.bookSourceDao.getBookSource(bookSourceUrl) else null
            p to s
        })
        if (part == null || source == null) {
            return@withContext LoadedTextSource.Deleted(fallbackHostKey)
        }
        if (part.bookSourceType != BookSourceType.default ||
            source.bookSourceType != BookSourceType.default
        ) {
            return@withContext LoadedTextSource.NonText
        }
        val hostKey = BookSourceUrlNormalizer.extractRateLimitHostKey(source.searchUrl, source.bookSourceUrl)
        if (!source.isJsSource() && source.searchUrl.isNullOrBlank()) {
            LoadedTextSource.NoSearch(part, source, hostKey)
        } else {
            LoadedTextSource.Ready(part, source, hostKey)
        }
    }

    private fun deletedItem(
        selected: BookSourcePart,
        benchmarkCleanLen: Int,
        hostKey: String,
    ) = SimilarityFilterItemResult(
        source = selected.copy(sourceRevision = ""),
        status = SimilarityFilterStatus.NETWORK_OR_ERROR,
        benchmarkCleanLength = benchmarkCleanLen,
        detail = "书源已被删除",
        hostKey = hostKey,
    )

    private suspend fun handleNoSearchSource(
        db: AppDatabase,
        loaded: LoadedTextSource.NoSearch,
        benchmark: SimilarityFilterBenchmark,
        benchmarkHash: String,
        benchmarkCleanLen: Int,
        cachedRecord: SourceSimilarityFilterRecord?,
    ): SimilarityFilterItemResult {
        val fromCache = benchmark.incrementalOnly &&
            cachedRecord != null &&
            loaded.part.sourceRevision.isNotEmpty() &&
            cachedRecord.sourceRevision == loaded.part.sourceRevision &&
            SimilarityFilterStatus.fromNameOrDefault(cachedRecord.status) == SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
        val item = SimilarityFilterItemResult(
            source = loaded.part,
            status = SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH,
            benchmarkCleanLength = benchmarkCleanLen,
            detail = "无搜索规则",
            fromCache = fromCache,
            hostKey = loaded.hostKey,
        )
        if (!fromCache) {
            withContext(Dispatchers.IO) {
                persistRecord(
                    db = db,
                    source = loaded.source,
                    item = item,
                    benchmark = benchmark,
                    benchmarkHash = benchmarkHash,
                    hasMultipleCandidates = false,
                )
            }
        }
        return item
    }

    private fun tryBuildCachedResult(
        part: BookSourcePart,
        hostKey: String,
        benchmark: SimilarityFilterBenchmark,
        benchmarkCleanLen: Int,
        cachedRecord: SourceSimilarityFilterRecord?,
    ): SimilarityFilterItemResult? {
        if (!benchmark.incrementalOnly ||
            cachedRecord == null ||
            part.sourceRevision.isEmpty() ||
            cachedRecord.sourceRevision != part.sourceRevision
        ) {
            return null
        }
        val cachedStatus = SimilarityFilterStatus.fromNameOrDefault(cachedRecord.status)
        val reclassified = TextSimilarity.reclassifyWithThresholds(
            cachedStatus = cachedStatus,
            candidateCleanLength = cachedRecord.candidateCleanLength,
            lengthRatio = cachedRecord.lengthRatio,
            similarity = cachedRecord.similarity,
            minLengthRatio = benchmark.minLengthRatio,
            maxLengthRatio = benchmark.maxLengthRatio,
            minSimilarity = benchmark.minSimilarity,
            hasContentFingerprint = cachedRecord.contentFingerprint != null,
            hasMultipleCandidates = cachedRecord.hasMultipleCandidates,
            evaluatedMinLengthRatio = cachedRecord.evaluatedMinLengthRatio,
            evaluatedMaxLengthRatio = cachedRecord.evaluatedMaxLengthRatio,
            evaluatedMinSimilarity = cachedRecord.evaluatedMinSimilarity,
        ) ?: return null

        return SimilarityFilterItemResult(
            source = part,
            status = reclassified,
            similarity = cachedRecord.similarity,
            jaccard = cachedRecord.jaccard,
            containment = cachedRecord.containment,
            lengthRatio = cachedRecord.lengthRatio,
            candidateCleanLength = cachedRecord.candidateCleanLength,
            benchmarkCleanLength = benchmarkCleanLen,
            respondTime = cachedRecord.respondTime,
            matchedBookName = cachedRecord.matchedBookName,
            matchedAuthor = cachedRecord.matchedAuthor,
            matchedChapterTitle = cachedRecord.matchedChapterTitle,
            contentPreview = cachedRecord.contentPreview,
            contentFingerprint = cachedRecord.contentFingerprint,
            detail = buildStatusDetail(
                status = reclassified,
                similarity = cachedRecord.similarity,
                candidateCleanLength = cachedRecord.candidateCleanLength,
                benchmarkCleanLength = benchmarkCleanLen,
                lengthRatio = cachedRecord.lengthRatio,
                fallbackDetail = cachedRecord.detail,
            ),
            fromCache = true,
            hostKey = hostKey,
        )
    }

    private suspend fun runSingleSourcePipeline(
        source: BookSource,
        selected: BookSourcePart,
        benchmark: SimilarityFilterBenchmark,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        deadline: Long,
        startAt: Long,
        hostKey: String,
    ): PipelineEvaluationResult {
        fun elapsed() = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(1L)
        fun quickResult(status: SimilarityFilterStatus, detail: String) = SimilarityFilterItemResult(
            source = selected,
            status = status,
            benchmarkCleanLength = benchmarkCleanLen,
            respondTime = elapsed(),
            detail = detail,
            hostKey = hostKey,
        )

        try {
            // 1. 搜索书名（预算内最多 1 次轻量 IO 重试，使用与 benchmarkHash 一致的去空白搜索词）
            val searchBooks = runStageWithRetry(deadline, STAGE_CAP_SEARCH_MS) {
                WebBook.searchBookAwait(source, benchmark.searchKeyword)
            }
            val matchedBooks = selectCandidateBooks(searchBooks, benchmark)
            if (matchedBooks.isEmpty()) {
                return PipelineEvaluationResult(quickResult(SimilarityFilterStatus.BOOK_NOT_FOUND, "未搜到匹配书名"))
            }
            val hasMultipleCandidates = matchedBooks.size > 1

            var bestFallback: SimilarityFilterItemResult? = null
            var firstNetworkError: SimilarityFilterItemResult? = null
            for ((candIdx, searchBook) in matchedBooks.withIndex()) {
                if (candIdx > 0 && remainingBudget(deadline) < MIN_BUDGET_FOR_EXTRA_MS) {
                    if (firstNetworkError == null) {
                        firstNetworkError = quickResult(
                            SimilarityFilterStatus.NETWORK_OR_ERROR,
                            "剩余超时预算不足，未完成全部候选核验",
                        )
                    }
                    break
                }
                val attempt = try {
                    evaluateBookCandidate(
                        source = source,
                        selected = selected,
                        book = searchBook.toBook(),
                        benchmark = benchmark,
                        benchmarkClean = benchmarkClean,
                        benchmarkCleanLen = benchmarkCleanLen,
                        deadline = deadline,
                        startAt = startAt,
                        hostKey = hostKey,
                    )
                } catch (e: SourceBudgetExceededException) {
                    throw e
                } catch (e: TimeoutCancellationException) {
                    if (candIdx < matchedBooks.lastIndex && remainingBudget(deadline) >= MIN_BUDGET_FOR_EXTRA_MS) {
                        quickResult(SimilarityFilterStatus.NETWORK_OR_ERROR, "候选书抓取超时")
                    } else {
                        throw e
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    mapThrowableToResult(e, selected, benchmarkCleanLen, elapsed(), hostKey)
                }
                if (attempt.status == SimilarityFilterStatus.PASSED) {
                    return PipelineEvaluationResult(attempt, hasMultipleCandidates)
                }
                if (attempt.status == SimilarityFilterStatus.NETWORK_OR_ERROR && firstNetworkError == null) {
                    firstNetworkError = attempt
                }
                if (bestFallback == null || shouldPreferFallback(attempt, bestFallback)) {
                    bestFallback = attempt
                }
            }
            // 无候选通过时若任一候选遭遇 429/5xx/超时/缺节等待复核状态，优先返回待复核避免被其他候选的“不符”覆盖
            val finalItem = firstNetworkError
                ?: bestFallback
                ?: quickResult(SimilarityFilterStatus.BOOK_NOT_FOUND, "未搜到匹配书名")
            return PipelineEvaluationResult(finalItem, hasMultipleCandidates)
        } catch (e: Throwable) {
            if (e is SourceBudgetExceededException || e is TimeoutCancellationException) {
                return PipelineEvaluationResult(
                    quickResult(
                        SimilarityFilterStatus.NETWORK_OR_ERROR,
                        "抓取超时（>${benchmark.timeoutSeconds}s）",
                    )
                )
            }
            if (e is CancellationException) throw e
            currentCoroutineContext().ensureActive()
            return PipelineEvaluationResult(
                mapThrowableToResult(e, selected, benchmarkCleanLen, elapsed(), hostKey)
            )
        }
    }

    private fun fallbackStatusPriority(status: SimilarityFilterStatus): Int = when (status) {
        SimilarityFilterStatus.NETWORK_OR_ERROR -> 5
        SimilarityFilterStatus.LOW_SIMILARITY -> 4
        SimilarityFilterStatus.LENGTH_MISMATCH -> 3
        SimilarityFilterStatus.CHAPTER_NOT_FOUND -> 2
        SimilarityFilterStatus.BOOK_NOT_FOUND -> 1
        else -> 0
    }

    fun shouldPreferFallback(
        candidate: SimilarityFilterItemResult,
        currentBest: SimilarityFilterItemResult,
    ): Boolean {
        val candPriority = fallbackStatusPriority(candidate.status)
        val bestPriority = fallbackStatusPriority(currentBest.status)
        if (candPriority != bestPriority) {
            return candPriority > bestPriority
        }
        if (candidate.similarity != currentBest.similarity) {
            return candidate.similarity > currentBest.similarity
        }
        if (candidate.status == SimilarityFilterStatus.LENGTH_MISMATCH) {
            val candValid = candidate.candidateCleanLength > 0 && candidate.lengthRatio > 0f
            val bestValid = currentBest.candidateCleanLength > 0 && currentBest.lengthRatio > 0f
            if (candValid != bestValid) return candValid
            if (candValid && bestValid) {
                val candDist = abs(ln(candidate.lengthRatio.toDouble()))
                val bestDist = abs(ln(currentBest.lengthRatio.toDouble()))
                if (candDist != bestDist) return candDist < bestDist
            }
        }
        return candidate.candidateCleanLength > currentBest.candidateCleanLength
    }

    private fun mapThrowableToResult(
        throwable: Throwable,
        selected: BookSourcePart,
        benchmarkCleanLen: Int,
        elapsedMs: Long,
        hostKey: String,
    ): SimilarityFilterItemResult {
        val transientHttp = throwable.findTransientHttpStatusException()
        val (status, detail) = when {
            transientHttp != null -> {
                val msg = when (transientHttp.code) {
                    401, 403, 407, 451 -> "HTTP ${transientHttp.code} 访问受限，保留待复核"
                    429 -> "HTTP 429 请求限流，保留待复核"
                    else -> "HTTP ${transientHttp.code} 请求异常"
                }
                SimilarityFilterStatus.NETWORK_OR_ERROR to msg
            }
            throwable is TocEmptyException ->
                SimilarityFilterStatus.CHAPTER_NOT_FOUND to (throwable.localizedMessage ?: "目录为空")
            throwable is ContentEmptyException ->
                SimilarityFilterStatus.LENGTH_MISMATCH to "正文为空（0/$benchmarkCleanLen 字）"
            throwable is NoStackTraceException -> {
                val msg = throwable.localizedMessage.orEmpty()
                val mappedStatus = if (msg.contains("搜索url不能为空")) {
                    SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
                } else {
                    SimilarityFilterStatus.NETWORK_OR_ERROR
                }
                mappedStatus to msg.ifBlank { "书源规则异常" }
            }
            throwable is ScriptException ->
                SimilarityFilterStatus.NETWORK_OR_ERROR to "JS 脚本异常: ${throwable.localizedMessage.orEmpty().take(80)}"
            throwable is WrappedException ->
                SimilarityFilterStatus.NETWORK_OR_ERROR to "JS 异常: ${throwable.localizedMessage.orEmpty().take(80)}"
            else ->
                SimilarityFilterStatus.NETWORK_OR_ERROR to "网络/请求异常: ${throwable.localizedMessage.orEmpty().take(80)}"
        }
        return SimilarityFilterItemResult(
            source = selected,
            status = status,
            benchmarkCleanLength = benchmarkCleanLen,
            respondTime = elapsedMs,
            detail = detail,
            hostKey = hostKey,
        )
    }

    private suspend fun evaluateBookCandidate(
        source: BookSource,
        selected: BookSourcePart,
        book: Book,
        benchmark: SimilarityFilterBenchmark,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        deadline: Long,
        startAt: Long,
        hostKey: String,
    ): SimilarityFilterItemResult {
        fun elapsed() = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(1L)
        fun chapterNotFound(detail: String) = SimilarityFilterItemResult(
            source = selected,
            status = SimilarityFilterStatus.CHAPTER_NOT_FOUND,
            benchmarkCleanLength = benchmarkCleanLen,
            respondTime = elapsed(),
            matchedBookName = book.name,
            matchedAuthor = book.author,
            detail = detail,
            hostKey = hostKey,
        )

        // 2. 若 tocUrl 为空，先拉取详情页补全 tocUrl
        if (book.tocUrl.isBlank()) {
            runStageWithRetry(deadline, STAGE_CAP_INFO_MS) {
                WebBook.getBookInfoAwait(source, book)
            }
        }

        // 3. 拉取目录并定位目标章
        val chapters = runStageWithRetry(deadline, STAGE_CAP_TOC_MS) {
            WebBook.getChapterListAwait(source, book).getOrThrow()
        }
        if (chapters.isEmpty()) {
            return chapterNotFound("目录为空")
        }

        val candidates = chapters.mapIndexed { idx, ch ->
            ChapterCandidate(index = idx, title = ch.title, url = ch.url, isVolume = ch.isVolume)
        }
        val matchResult = ChapterTitleMatcher.matchTargetChaptersWithInfo(candidates, benchmark.chapterTitle)
        val matched = matchResult.chapters
        if (matched.isEmpty()) {
            return chapterNotFound("目录共 ${chapters.size} 章，未找到目标章节")
        }

        // 4. 抓取正文（必传 nextChapterUrl 与 needSave = false，每节独立清洗后再合并，并检测清洗后无正文的分节）
        val fetchedParts = ArrayList<Pair<String, String>>(matched.size)
        for (matchItem in matched) {
            val chapter = chapters[matchItem.index]
            val nextUrl = chapters.getOrNull(matchItem.index + 1)?.url ?: chapter.url
            val partContent = try {
                runStageWithRetry(deadline, STAGE_CAP_CONTENT_MS) {
                    WebBook.getContentAwait(
                        bookSource = source,
                        book = book,
                        bookChapter = chapter,
                        nextChapterUrl = nextUrl,
                        needSave = false,
                    )
                }
            } catch (e: ContentEmptyException) {
                // 多分节或已知分节不完整/未对齐（如目录仅含 (1/2)）时，空正文不按确定字数不符落库，继续走待复核分支允许恢复后增量重查
                if (matched.size > 1 || matchResult.granularityMismatch) "" else throw e
            }
            fetchedParts.add(matchItem.title to partContent)
        }

        val aggregation = ContentNormalizer.aggregateChapterParts(fetchedParts)

        // 5. 字数比初筛 + 3-gram 相似度计算 + 64-bit SimHash
        val eval = TextSimilarity.evaluate(
            benchmarkCleanText = benchmarkClean,
            candidateCleanText = aggregation.combinedClean,
            minLengthRatio = benchmark.minLengthRatio,
            maxLengthRatio = benchmark.maxLengthRatio,
            minSimilarity = benchmark.minSimilarity,
        )

        val baseDetail = buildStatusDetail(
            status = eval.status,
            similarity = eval.similarity,
            candidateCleanLength = eval.candidateCleanLength,
            benchmarkCleanLength = eval.benchmarkCleanLength,
            lengthRatio = eval.lengthRatio,
            fallbackDetail = "",
        )
        val needsManualReview = matchResult.granularityMismatch || aggregation.hasEmptySplitPart
        val finalStatus = if (needsManualReview) SimilarityFilterStatus.NETWORK_OR_ERROR else eval.status
        val detail = if (needsManualReview) {
            "${formatGranularityMismatchPrefix(matchResult, aggregation)} · $baseDetail"
        } else {
            baseDetail
        }

        return SimilarityFilterItemResult(
            source = selected,
            status = finalStatus,
            similarity = eval.similarity,
            jaccard = eval.jaccard,
            containment = eval.containment,
            lengthRatio = eval.lengthRatio,
            candidateCleanLength = eval.candidateCleanLength,
            benchmarkCleanLength = eval.benchmarkCleanLength,
            respondTime = elapsed(),
            matchedBookName = book.name,
            matchedAuthor = book.author,
            matchedChapterTitle = aggregation.matchedChapterTitle,
            contentPreview = aggregation.combinedBody.take(PREVIEW_MAX_CHARS),
            contentFingerprint = eval.contentFingerprint,
            detail = detail,
            hostKey = hostKey,
        )
    }

    private fun formatGranularityMismatchPrefix(
        matchResult: ChapterMatchResult,
        aggregation: SplitChapterAggregation,
    ): String = when {
        aggregation.hasEmptySplitPart && matchResult.granularityMismatch ->
            "章节分节不完整（${aggregation.emptyCleanPartTitles.size}/${aggregation.totalPartCount} 节清洗后无正文且目录分节未对齐），保留待复核"
        aggregation.hasEmptySplitPart ->
            if (aggregation.emptyCleanPartTitles.size == 1) {
                "章节分节不完整（${aggregation.emptyCleanPartTitles.first()} 清洗后无正文），保留待复核"
            } else {
                "章节分节不完整（${aggregation.emptyCleanPartTitles.size}/${aggregation.totalPartCount} 节清洗后无正文），保留待复核"
            }
        matchResult.granularityMismatchReason == GranularityMismatchReason.INCOMPLETE_SPLIT_PARTS ->
            "章节分节不完整（缺少部分分节），保留待复核"
        matchResult.granularityMismatchReason == GranularityMismatchReason.SPLIT_TOTAL_MISMATCH ->
            "同章分节总数不一致（无法对齐分节范围），保留待复核"
        else ->
            "单节与整章缺乏可比性，保留待复核"
    }

    private fun selectCandidateBooks(
        searchBooks: List<SearchBook>,
        benchmark: SimilarityFilterBenchmark,
    ): List<SearchBook> = ChapterTitleMatcher.selectCandidateBooks(
        candidates = searchBooks,
        benchmarkBookName = benchmark.bookName,
        benchmarkAuthor = benchmark.author,
        maxCandidates = MAX_BOOK_CANDIDATES,
        bookNameSelector = { it.name },
        authorSelector = { it.author },
    )

    private fun remainingBudget(deadline: Long): Long = deadline - SystemClock.elapsedRealtime()

    private suspend fun <T> runStageWithRetry(
        deadline: Long,
        stageCapMs: Long,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        while (true) {
            val remaining = remainingBudget(deadline)
            if (remaining <= 0L) {
                throw SourceBudgetExceededException()
            }
            val stageTimeout = min(stageCapMs, remaining)
            try {
                return withTimeout(stageTimeout) { block() }
            } catch (e: Throwable) {
                // 访问受限(401/403/407/451)、限流(429)与临时服务错误(5xx)直接转待复核，不立即连发加重限流（含 JS 包装异常）
                if (e.findTransientHttpStatusException() != null) throw e
                if (e !is IOException) throw e
                attempt++
                if (attempt > MAX_IO_RETRIES || remainingBudget(deadline) < MIN_BUDGET_FOR_EXTRA_MS) {
                    throw e
                }
                delay(200L)
            }
        }
    }

    private fun buildStatusDetail(
        status: SimilarityFilterStatus,
        similarity: Float,
        candidateCleanLength: Int,
        benchmarkCleanLength: Int,
        lengthRatio: Float,
        fallbackDetail: String,
    ): String {
        val pct = (similarity * 100f).toInt()
        val ratioStr = String.format(Locale.ROOT, "%.2fx", lengthRatio)
        return when (status) {
            SimilarityFilterStatus.PASSED ->
                "相似度 $pct% · $candidateCleanLength/$benchmarkCleanLength 字 ($ratioStr)"
            SimilarityFilterStatus.LENGTH_MISMATCH ->
                if (candidateCleanLength == 0 && fallbackDetail.startsWith("正文为空")) {
                    fallbackDetail
                } else {
                    "字数不符 · $candidateCleanLength/$benchmarkCleanLength 字 ($ratioStr)"
                }
            SimilarityFilterStatus.LOW_SIMILARITY ->
                "相似度过低 $pct% · $candidateCleanLength/$benchmarkCleanLength 字 ($ratioStr)"
            else -> fallbackDetail
        }
    }

    private fun persistRecord(
        db: AppDatabase,
        source: BookSource,
        item: SimilarityFilterItemResult,
        benchmark: SimilarityFilterBenchmark,
        benchmarkHash: String,
        hasMultipleCandidates: Boolean,
    ) {
        val isEvaluated = item.status != SimilarityFilterStatus.UNSUPPORTED_NO_SEARCH
        runCatching {
            db.sourceSimilarityFilterRecordDao.upsertIfSourceExists(
                SourceSimilarityFilterRecord(
                    bookSourceUrl = source.bookSourceUrl,
                    benchmarkHash = benchmarkHash,
                    sourceRevision = item.source.sourceRevision,
                    sourceUpdateTime = source.lastUpdateTime,
                    status = item.status.name,
                    similarity = item.similarity,
                    jaccard = item.jaccard,
                    containment = item.containment,
                    lengthRatio = item.lengthRatio,
                    candidateCleanLength = item.candidateCleanLength,
                    respondTime = item.respondTime,
                    matchedBookName = item.matchedBookName,
                    matchedAuthor = item.matchedAuthor,
                    matchedChapterTitle = item.matchedChapterTitle,
                    contentPreview = item.contentPreview.take(PREVIEW_MAX_CHARS),
                    contentFingerprint = item.contentFingerprint,
                    detail = item.detail,
                    checkedAt = System.currentTimeMillis(),
                    hasMultipleCandidates = hasMultipleCandidates,
                    evaluatedMinLengthRatio = if (isEvaluated) benchmark.minLengthRatio else 0f,
                    evaluatedMaxLengthRatio = if (isEvaluated) benchmark.maxLengthRatio else 0f,
                    evaluatedMinSimilarity = if (isEvaluated) benchmark.minSimilarity else 0f,
                )
            )
        }
    }
}
