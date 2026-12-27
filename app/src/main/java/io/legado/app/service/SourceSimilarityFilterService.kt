package io.legado.app.service

import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SourceSimilarityFilterRecord
import io.legado.app.help.IntentData
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SourceSimilarityFilterConfig
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import io.legado.app.model.similarity.validateBenchmarkInputs
import io.legado.app.ui.book.source.filter.SourceSimilarityFilterActivity
import io.legado.app.utils.ChineseUtils
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * 书源相似度过滤前台服务（独立于 CheckSourceService，使用 dataSync 类型与 Host 级限流）。
 */
class SourceSimilarityFilterService : BaseService() {

    private var workerDispatcher: ExecutorCoroutineDispatcher? = null
    private var filterJob: Job? = null

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var latestStartId = 0

    @Volatile
    private var cancelledByUser = false

    @Volatile
    private var destroyed = false

    private val notificationLock = Any()
    private var lastNotifyElapsedMs = 0L
    private var notificationMsg = appCtx.getString(R.string.service_starting)

    private val notificationBuilder by lazy {
        NotificationCompat.Builder(this, AppConst.channelIdReadAloud)
            .setSmallIcon(R.drawable.ic_network_check)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.source_similarity_filter))
            .setContentIntent(
                activityPendingIntent<SourceSimilarityFilterActivity>("similarityFilterActivity")
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val superResult = super.onStartCommand(intent, flags, startId)
        if (superResult == START_NOT_STICKY) {
            handleForegroundStartDenied(intent)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            IntentAction.start -> {
                val sessionId = intent.getLongExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, 0L)
                val targets = IntentData.get<List<BookSourcePart>>(
                    intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_TARGETS_KEY)
                )
                val benchmark = IntentData.get<SimilarityFilterBenchmark>(
                    intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_BENCHMARK_KEY)
                )
                if (sessionId > 0L && targets != null && benchmark != null) {
                    startFilter(sessionId, targets, benchmark)
                } else {
                    if (sessionId > 0L) {
                        SourceSimilarityFilterManager.onSessionFinishedAsync(sessionId, cancelled = true)
                    }
                    if (filterJob?.isCompleted != false) {
                        stopSelf(startId)
                    }
                }
            }

            IntentAction.stop -> {
                val sessionId = intent.getLongExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, 0L)
                if (sessionId == 0L || sessionId == activeSessionId) {
                    cancelledByUser = true
                    val job = filterJob
                    if (job != null && !job.isCompleted) {
                        job.cancel()
                    } else {
                        val targetSid = if (activeSessionId > 0L) activeSessionId else sessionId
                        if (targetSid > 0L) {
                            SourceSimilarityFilterManager.onSessionFinishedAsync(targetSid, cancelled = true)
                        }
                        stopSelf(startId)
                    }
                } else if (filterJob?.isCompleted != false) {
                    if (activeSessionId == 0L && sessionId > 0L) {
                        SourceSimilarityFilterManager.onSessionFinishedAsync(sessionId, cancelled = true)
                    }
                    stopSelf(startId)
                }
            }

            else -> {
                if (filterJob?.isCompleted != false) {
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleForegroundStartDenied(intent: Intent?) {
        intent ?: return
        intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_TARGETS_KEY)?.let {
            IntentData.get<Any>(it)
        }
        intent.getStringExtra(SourceSimilarityFilterManager.EXTRA_BENCHMARK_KEY)?.let {
            IntentData.get<Any>(it)
        }
        val sessionId = intent.getLongExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, 0L)
        if (intent.action == IntentAction.start) {
            if (sessionId > 0L) {
                SourceSimilarityFilterManager.onSessionStartDenied(sessionId)
            }
            toastOnUi(getString(R.string.similarity_filter_foreground_denied))
        } else if (sessionId > 0L) {
            SourceSimilarityFilterManager.onSessionFinished(sessionId, cancelled = true)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        synchronized(notificationLock) {
            destroyed = true
            notificationManager.cancel(NotificationId.SourceSimilarityFilterService)
        }
        filterJob?.cancel()
        workerDispatcher?.close()
        workerDispatcher = null
        val sid = activeSessionId
        if (sid > 0L && SourceSimilarityFilterManager.state.value.running &&
            SourceSimilarityFilterManager.state.value.sessionId == sid
        ) {
            SourceSimilarityFilterManager.onSessionFinishedAsync(sid, cancelled = true)
        }
    }

    override fun startForegroundNotification() {
        synchronized(notificationLock) {
            notificationBuilder.setContentText(notificationMsg)
            startForeground(NotificationId.SourceSimilarityFilterService, notificationBuilder.build())
        }
    }

    private fun updateNotification(sessionId: Long, msg: String, force: Boolean = false) {
        synchronized(notificationLock) {
            if (destroyed || activeSessionId != sessionId) return
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastNotifyElapsedMs < NOTIFY_THROTTLE_MS) {
                return
            }
            lastNotifyElapsedMs = now
            notificationMsg = msg
            notificationBuilder.setContentText(msg)
            notificationManager.notify(
                NotificationId.SourceSimilarityFilterService,
                notificationBuilder.build(),
            )
        }
    }

    private fun startFilter(
        sessionId: Long,
        targets: List<BookSourcePart>,
        benchmark: SimilarityFilterBenchmark,
    ) {
        if (filterJob?.isCompleted == false) {
            toastOnUi(getString(R.string.similarity_filter_already_running))
            return
        }
        activeSessionId = sessionId
        cancelledByUser = false

        val concurrency = benchmark.concurrency.coerceIn(SourceSimilarityFilterConfig.CONCURRENCY_RANGE)
        val perHostLimit = benchmark.perHostLimit.coerceIn(SourceSimilarityFilterConfig.PER_HOST_LIMIT_RANGE)

        // 懒创建匹配本次并发的有界线程池
        workerDispatcher?.close()
        val dispatcher = Executors.newFixedThreadPool(min(concurrency, AppConst.MAX_THREAD))
            .asCoroutineDispatcher()
        workerDispatcher = dispatcher

        synchronized(notificationLock) {
            notificationBuilder.clearActions()
            notificationBuilder.addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<SourceSimilarityFilterService>(IntentAction.stop, sessionId.hashCode()) {
                    putExtra(SourceSimilarityFilterManager.EXTRA_SESSION_ID, sessionId)
                }
            )
        }

        val total = targets.size
        val completed = AtomicInteger(0)
        updateNotification(sessionId, getString(R.string.progress_show, "", 0, total), force = true)

        val globalSemaphore = Semaphore(concurrency)
        val hostSemaphores = ConcurrentHashMap<String, Semaphore>()
        val abortedInvalidInput = AtomicBoolean(false)

        val job = lifecycleScope.launch(dispatcher) {
            // 并发启动前单线程预热繁简词典，消除首次并发初始化竞态
            ChineseUtils.fixT2sDict()
            if (validateBenchmarkInputs(
                    bookName = benchmark.bookName,
                    chapterTitle = benchmark.chapterTitle,
                    rawContent = benchmark.rawContent,
                ) != null
            ) {
                abortedInvalidInput.set(true)
                return@launch
            }
            withContext(Dispatchers.IO) {
                runCatching { SourceSimilarityFilterConfig.saveFromBenchmark(benchmark) }
            }
            val benchmarkHash = benchmark.benchmarkHash
            val benchmarkClean = benchmark.normalizedContent.cleanText
            val benchmarkCleanLen = benchmarkClean.length

            val cachedRecords = if (benchmark.incrementalOnly) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        appDb.sourceSimilarityFilterRecordDao.getByBenchmarkHash(benchmarkHash)
                            .associateBy { it.bookSourceUrl }
                    }.getOrDefault(emptyMap())
                }
            } else {
                emptyMap()
            }

            if (targets.isEmpty()) return@launch
            runFilterWorkers(
                sessionId = sessionId,
                orderedTargets = SourceSimilarityEvaluator.interleaveTargetsByHost(targets),
                benchmark = benchmark,
                benchmarkHash = benchmarkHash,
                benchmarkClean = benchmarkClean,
                benchmarkCleanLen = benchmarkCleanLen,
                cachedRecords = cachedRecords,
                concurrency = concurrency,
                globalSemaphore = globalSemaphore,
                hostSemaphores = hostSemaphores,
                perHostLimit = perHostLimit,
                completed = completed,
                total = total,
            )
        }

        filterJob = job
        job.invokeOnCompletion { cause ->
            val wasCancelled = cancelledByUser || cause is CancellationException
            if (abortedInvalidInput.get()) {
                SourceSimilarityFilterManager.onSessionStartDenied(sessionId)
                lifecycleScope.launch(Dispatchers.Main.immediate) {
                    if (activeSessionId == sessionId) {
                        stopSelf(latestStartId)
                    }
                }
            } else {
                // 在后台线程完成去重聚类后再回主线程 stopSelf，避免大合集结束/取消时阻塞主线程
                SourceSimilarityFilterManager.onSessionFinishedAsync(
                    sessionId = sessionId,
                    cancelled = wasCancelled,
                ) {
                    lifecycleScope.launch(Dispatchers.Main.immediate) {
                        if (activeSessionId == sessionId) {
                            stopSelf(latestStartId)
                        }
                    }
                }
            }
        }
    }

    private suspend fun runFilterWorkers(
        sessionId: Long,
        orderedTargets: List<BookSourcePart>,
        benchmark: SimilarityFilterBenchmark,
        benchmarkHash: String,
        benchmarkClean: String,
        benchmarkCleanLen: Int,
        cachedRecords: Map<String, SourceSimilarityFilterRecord>,
        concurrency: Int,
        globalSemaphore: Semaphore,
        hostSemaphores: ConcurrentHashMap<String, Semaphore>,
        perHostLimit: Int,
        completed: AtomicInteger,
        total: Int,
    ) {
        // 域名交错 + 有界工人数：单线程时仅 1 个工人避免大批量任务排队饿死正在等待响应的协程，高并发时用 2× 工人消解同域阻塞
        val workerCount = minOf(if (concurrency <= 1) 1 else concurrency * 2, orderedTargets.size)
        val nextIndex = AtomicInteger(0)
        coroutineScope {
            repeat(workerCount) {
                launch {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= orderedTargets.size) break
                        val part = orderedTargets[idx]
                        val itemResult = try {
                            evaluateOneSource(
                                selected = part,
                                benchmark = benchmark,
                                benchmarkHash = benchmarkHash,
                                benchmarkClean = benchmarkClean,
                                benchmarkCleanLen = benchmarkCleanLen,
                                cachedRecord = cachedRecords[part.bookSourceUrl],
                                globalSemaphore = globalSemaphore,
                                hostSemaphores = hostSemaphores,
                                perHostLimit = perHostLimit,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            currentCoroutineContext().ensureActive()
                            SimilarityFilterItemResult(
                                source = part.copy(sourceRevision = ""),
                                status = SimilarityFilterStatus.NETWORK_OR_ERROR,
                                benchmarkCleanLength = benchmarkCleanLen,
                                detail = "处理异常: ${t.localizedMessage.orEmpty().take(80)}",
                                hostKey = BookSourceUrlNormalizer.extractRateLimitHostKey(null, part.bookSourceUrl),
                            )
                        }
                        val done = completed.incrementAndGet()
                        val displayName = itemResult?.source?.bookSourceName ?: part.bookSourceName
                        updateNotification(
                            sessionId,
                            getString(R.string.progress_show, displayName, done, total),
                            force = done == total,
                        )
                        if (itemResult == null) {
                            SourceSimilarityFilterManager.onItemExcludedNonText(sessionId)
                        } else {
                            SourceSimilarityFilterManager.onItemCompleted(sessionId, itemResult)
                        }
                    }
                }
            }
        }
    }

    internal suspend fun evaluateOneSource(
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
    ): SimilarityFilterItemResult? = SourceSimilarityEvaluator.evaluateOneSource(
        selected = selected,
        benchmark = benchmark,
        benchmarkHash = benchmarkHash,
        benchmarkClean = benchmarkClean,
        benchmarkCleanLen = benchmarkCleanLen,
        cachedRecord = cachedRecord,
        globalSemaphore = globalSemaphore,
        hostSemaphores = hostSemaphores,
        perHostLimit = perHostLimit,
        db = db,
    )

    companion object {
        private const val NOTIFY_THROTTLE_MS = 300L
    }
}
