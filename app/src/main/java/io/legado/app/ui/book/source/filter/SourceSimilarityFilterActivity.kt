package io.legado.app.ui.book.source.filter

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.databinding.ActivitySourceSimilarityFilterBinding
import io.legado.app.databinding.DialogSimilarityContentCompareBinding
import io.legado.app.help.IntentData
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isPdf
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.isWebFile
import io.legado.app.lib.dialogs.alert
import io.legado.app.model.similarity.ContentNormalizer
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterSessionState
import io.legado.app.model.similarity.SourceSimilarityFilterConfig
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import io.legado.app.model.similarity.TextSimilarity
import io.legado.app.model.similarity.validateBenchmarkInputs
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.EncodingDetect
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.getClipText
import io.legado.app.utils.gone
import io.legado.app.utils.hideSoftInput
import io.legado.app.utils.inputStream
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * 书源相似度过滤专属页面（第一版聚焦同章相似度打分、差异预览与人工选择后仅禁用）。
 */
class SourceSimilarityFilterActivity :
    VMBaseActivity<ActivitySourceSimilarityFilterBinding, SourceSimilarityFilterViewModel>(),
    SourceSimilarityResultAdapter.Callback {

    override val binding by viewBinding(ActivitySourceSimilarityFilterBinding::inflate)
    override val viewModel by viewModels<SourceSimilarityFilterViewModel>()
    private val adapter by lazy { SourceSimilarityResultAdapter(this, this) }

    private val filterChips: List<Pair<TextView, SimilarityResultFilter>> by lazy {
        listOf(
            binding.chipAll to SimilarityResultFilter.ALL,
            binding.chipRecommendKeep to SimilarityResultFilter.RECOMMEND_KEEP,
            binding.chipRecommendDisable to SimilarityResultFilter.RECOMMEND_DISABLE,
            binding.chipNeedsReview to SimilarityResultFilter.NEEDS_REVIEW,
            binding.chipContentMismatch to SimilarityResultFilter.CONTENT_MISMATCH,
            binding.chipPassed to SimilarityResultFilter.PASSED,
            binding.chipBookNotFound to SimilarityResultFilter.BOOK_NOT_FOUND,
            binding.chipChapterNotFound to SimilarityResultFilter.CHAPTER_NOT_FOUND,
            binding.chipLengthMismatch to SimilarityResultFilter.LENGTH_MISMATCH,
            binding.chipLowSimilarity to SimilarityResultFilter.LOW_SIMILARITY,
            binding.chipNetworkError to SimilarityResultFilter.NETWORK_OR_ERROR,
            binding.chipUnsupported to SimilarityResultFilter.UNSUPPORTED_NO_SEARCH,
        )
    }

    private var scopeOptions: List<SimilarityFilterScope> = emptyList()
    private var lastSessionState: SimilarityFilterSessionState = SimilarityFilterSessionState()
    private var cachedVisibleItems: List<SimilarityFilterItemResult> = emptyList()
    private var statsJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var lastShowingResults: Boolean? = null
    private var batchPrecheckInProgress = false

    private val runningBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            isEnabled = false
            toastOnUi(R.string.similarity_filter_running_in_background)
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private val importTxtFile = registerForActivityResult(HandleFileContract()) { result ->
        result.uri?.let { importContentFromUri(it) }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        onBackPressedDispatcher.addCallback(this, runningBackCallback)
        binding.titleBar.post {
            binding.titleBar.setNavigationOnClickListener {
                onBackPressedDispatcher.onBackPressed()
            }
        }

        val hadNewSelection = viewModel.consumePreselectedSources(
            intent.getStringExtra(EXTRA_SELECTED_SOURCES_KEY),
            forceReplace = false,
        )
        if (savedInstanceState == null && !SourceSimilarityFilterManager.isRunning) {
            if (hadNewSelection || intent.getBooleanExtra(EXTRA_PREFILL_FROM_DRAFT, false)) {
                viewModel.showConfigForce = true
            }
        }

        binding.svConfig.clipToPadding = false
        binding.svConfig.applyNavigationBarPadding(withInitialPadding = true)
        binding.llActionBar.applyNavigationBarPadding(withInitialPadding = true)
        setupConfigForm(loadDraftAsync = savedInstanceState == null)
        setupResultViews()
        observeFlows()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val replacedSelection = viewModel.consumePreselectedSources(
            intent.getStringExtra(EXTRA_SELECTED_SOURCES_KEY),
            forceReplace = true,
        )
        val prefillFromDraft = intent.getBooleanExtra(EXTRA_PREFILL_FROM_DRAFT, false)
        if (replacedSelection) {
            bindScopeSpinner()
            updateNonTextSelectionBanner()
        }
        if (prefillFromDraft) {
            loadDraftIntoFormAsync()
        }
        if ((replacedSelection || prefillFromDraft) && !SourceSimilarityFilterManager.isRunning) {
            viewModel.showConfigForce = true
            renderUiState(lastSessionState)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!lastSessionState.running && lastSessionState.finished) {
            viewModel.refreshNonTextExclusions(lastSessionState)
        }
    }

    private fun setupConfigForm(loadDraftAsync: Boolean) {
        if (loadDraftAsync) loadDraftIntoFormAsync() else scheduleContentStatsUpdate()

        binding.etContent.doAfterTextChanged { scheduleContentStatsUpdate() }
        binding.etChapterTitle.doAfterTextChanged { scheduleContentStatsUpdate() }

        binding.tvImportTxt.setOnClickListener {
            importTxtFile.launch {
                mode = HandleFileContract.FILE
                allowExtensions = arrayOf("txt")
            }
        }
        binding.tvPasteContent.setOnClickListener {
            val clip = getClipText()
            if (clip.isNullOrBlank()) {
                toastOnUi("剪贴板为空")
                return@setOnClickListener
            }
            if (clip.length > SourceSimilarityFilterConfig.MAX_CONTENT_CHARS) {
                binding.etContent.setText(clip.take(SourceSimilarityFilterConfig.MAX_CONTENT_CHARS))
                toastOnUi("剪贴板内容过长，已截取前 ${SourceSimilarityFilterConfig.MAX_CONTENT_CHARS / 10000} 万字")
            } else {
                binding.etContent.setText(clip)
                toastOnUi("已粘贴 ${clip.length} 字符")
            }
        }
        binding.tvClearContent.setOnClickListener {
            if (!binding.etContent.text.isNullOrEmpty()) binding.etContent.setText("")
        }

        bindScopeSpinner()
        updateNonTextSelectionBanner()
        updateAdvancedSectionVisibility()

        binding.tvToggleAdvanced.setOnClickListener {
            viewModel.advancedExpanded = !viewModel.advancedExpanded
            updateAdvancedSectionVisibility()
        }
        binding.btnStartFilter.setOnClickListener { startFilterFromForm() }
        binding.btnBackToResults.setOnClickListener {
            clearFocusAndHideKeyboard()
            viewModel.showConfigForce = false
            renderUiState(lastSessionState)
        }
    }

    private fun updateAdvancedSectionVisibility() {
        val expanded = viewModel.advancedExpanded
        binding.llAdvanced.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.tvToggleAdvanced.text =
            (if (expanded) "▾ " else "▸ ") + getString(R.string.similarity_filter_advanced)
    }

    private fun importContentFromUri(uri: Uri) {
        lifecycleScope.launch {
            try {
                val (text, truncated) = withContext(IO) { readBoundedText(uri) }
                if (text.isBlank()) {
                    toastOnUi("文件内容为空")
                    return@launch
                }
                binding.etContent.setText(text)
                toastOnUi(if (truncated) "文件较大，已导入前 ${text.length} 字符" else "已导入 ${text.length} 字符")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toastOnUi("读取文件失败: ${e.localizedMessage}")
            }
        }
    }

    private fun readBoundedText(uri: Uri): Pair<String, Boolean> {
        val limit = MAX_IMPORT_BYTES + 1
        val rawBytes = uri.inputStream(this).getOrThrow().use { input ->
            val out = ByteArrayOutputStream(minOf(limit, 32 * 1024))
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (total < limit) {
                val read = input.read(buffer, 0, minOf(buffer.size, limit - total))
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
            out.toByteArray()
        }
        if (rawBytes.isEmpty()) return "" to false
        val truncatedByBytes = rawBytes.size > MAX_IMPORT_BYTES
        val effectiveBytes = if (truncatedByBytes) rawBytes.copyOf(MAX_IMPORT_BYTES) else rawBytes
        val probeBytes = if (effectiveBytes.size <= ENCODING_PROBE_BYTES) {
            effectiveBytes
        } else {
            effectiveBytes.copyOf(ENCODING_PROBE_BYTES)
        }
        val charset = runCatching { Charset.forName(EncodingDetect.getEncode(probeBytes)) }
            .getOrDefault(Charsets.UTF_8)
        var decoded = String(effectiveBytes, charset).removePrefix("\uFEFF")
        if (truncatedByBytes && decoded.endsWith('\uFFFD')) {
            decoded = decoded.dropLast(1)
        }
        val truncatedByChars = decoded.length > SourceSimilarityFilterConfig.MAX_CONTENT_CHARS
        if (truncatedByChars) {
            decoded = decoded.take(SourceSimilarityFilterConfig.MAX_CONTENT_CHARS)
        }
        return decoded to (truncatedByBytes || truncatedByChars)
    }

    private fun loadDraftIntoFormAsync() {
        lifecycleScope.launch {
            val draft = withContext(IO) { SourceSimilarityFilterConfig.loadDraft() }
            binding.etBookName.setText(draft.bookName)
            binding.etAuthor.setText(draft.author)
            binding.etChapterTitle.setText(draft.chapterTitle)
            binding.etContent.setText(draft.rawContent)
            binding.cbIncremental.isChecked = draft.incrementalOnly
            binding.etMinSimilarity.setText(draft.minSimilarity.toString())
            binding.etMinLengthRatio.setText(draft.minLengthRatio.toString())
            binding.etMaxLengthRatio.setText(draft.maxLengthRatio.toString())
            binding.etTimeoutSec.setText(draft.timeoutSeconds.toString())
            binding.etConcurrency.setText(draft.concurrency.toString())
            binding.etPerHostLimit.setText(draft.perHostLimit.toString())
            scheduleContentStatsUpdate()
        }
    }

    private fun bindScopeSpinner(preserveSelection: Boolean = false) {
        val previousScope = if (preserveSelection) {
            scopeOptions.getOrNull(binding.spScope.selectedItemPosition)
        } else {
            null
        }
        val preselected = viewModel.preselectedTextSources
        scopeOptions = buildList {
            if (preselected != null) add(SimilarityFilterScope.SELECTED_TEXT)
            add(SimilarityFilterScope.ALL_TEXT)
            add(SimilarityFilterScope.ENABLED_TEXT)
            add(SimilarityFilterScope.DISABLED_TEXT)
        }
        val scopeLabels = scopeOptions.map { scope ->
            when (scope) {
                SimilarityFilterScope.SELECTED_TEXT ->
                    getString(R.string.similarity_filter_scope_selected, preselected?.size ?: 0)
                SimilarityFilterScope.ALL_TEXT -> getString(R.string.similarity_filter_scope_all)
                SimilarityFilterScope.ENABLED_TEXT -> getString(R.string.similarity_filter_scope_enabled)
                SimilarityFilterScope.DISABLED_TEXT -> getString(R.string.similarity_filter_scope_disabled)
            }
        }
        binding.spScope.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            scopeLabels,
        )
        previousScope?.let { scope ->
            val idx = scopeOptions.indexOf(scope)
            if (idx >= 0) binding.spScope.setSelection(idx, false)
        }
    }

    private fun updateSkippedNonTextBanner(count: Int) {
        if (count > 0) {
            binding.tvSkippedNonTextBanner.text = getString(R.string.similarity_filter_skipped_non_text, count)
            binding.tvSkippedNonTextBanner.visible()
        } else {
            binding.tvSkippedNonTextBanner.gone()
        }
    }

    private fun updateNonTextSelectionBanner() {
        updateSkippedNonTextBanner(viewModel.skippedNonTextFromSelection)
    }

    private fun setupResultViews() {
        binding.rvResults.addItemDecoration(VerticalDivider(this))
        binding.rvResults.adapter = adapter

        if (viewModel.resultSearchQuery.isNotEmpty()) {
            binding.etResultSearch.setText(viewModel.resultSearchQuery)
            binding.tvClearResultSearch.visible()
        }
        binding.etResultSearch.doAfterTextChanged { editable ->
            val query = editable?.toString()?.trim().orEmpty()
            binding.tvClearResultSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
            if (viewModel.resultSearchQuery != query) {
                viewModel.resultSearchQuery = query
                searchDebounceJob?.cancel()
                searchDebounceJob = lifecycleScope.launch {
                    if (query.isNotEmpty() && lastSessionState.results.size > 200) {
                        delay(SEARCH_DEBOUNCE_MS)
                    }
                    refreshResultList()
                }
            }
        }
        binding.etResultSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                v.hideSoftInput()
                v.clearFocus()
                true
            } else {
                false
            }
        }
        binding.tvClearResultSearch.setOnClickListener {
            binding.etResultSearch.setText("")
            binding.etResultSearch.clearFocus()
            binding.etResultSearch.hideSoftInput()
        }

        fun updateChipSelection() {
            filterChips.forEach { (view, filter) -> view.isSelected = filter == viewModel.activeFilter }
        }
        updateChipSelection()
        filterChips.forEach { (view, filter) ->
            view.setOnClickListener {
                if (viewModel.activeFilter != filter) {
                    viewModel.activeFilter = filter
                    updateChipSelection()
                    refreshResultList()
                }
            }
        }

        binding.btnStopOrReconfig.setOnClickListener {
            if (lastSessionState.running) {
                SourceSimilarityFilterManager.stop(this)
            } else {
                clearFocusAndHideKeyboard()
                viewModel.showConfigForce = true
                bindScopeSpinner(preserveSelection = true)
                renderUiState(lastSessionState)
            }
        }

        binding.tvSelectDupSources.setOnClickListener { selectDuplicateSources() }
        binding.tvSelectTabAll.setOnClickListener { viewModel.toggleSelectAllVisible(cachedVisibleItems) }
        binding.tvClearSelection.setOnClickListener { viewModel.clearActionSelection() }
        binding.btnDisableSelected.setOnClickListener { confirmDisableSelected() }
    }

    private fun selectDuplicateSources() {
        if (batchPrecheckInProgress || lastSessionState.running || viewModel.actionInProgress.value) return
        batchPrecheckInProgress = true
        viewModel.selectDuplicatePassedSourcesFresh(
            sessionState = lastSessionState,
            onDone = { result ->
                if (isFinishing || isDestroyed) return@selectDuplicatePassedSourcesFresh
                toastOnUi(SourceSimilarityFilterFormatter.formatSelectDuplicatesToast(result))
            },
            onError = {
                if (!isFinishing && !isDestroyed) {
                    toastOnUi("读取书源实时状态失败: ${it.localizedMessage}")
                }
            },
            onFinally = { batchPrecheckInProgress = false },
        )
    }

    private fun clearFocusAndHideKeyboard() {
        currentFocus?.hideSoftInput()
        binding.etResultSearch.clearFocus()
        binding.root.requestFocus()
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            appDb.bookDao.flowBookshelfSourceOrigins()
                .map { origins -> origins.groupingBy { it }.eachCount() }
                .distinctUntilChanged()
                .flowOn(IO)
                .flowWithLifecycle(lifecycle)
                .collect { counts ->
                    viewModel.updateBookshelfCounts(counts)
                    adapter.updateSelectionAndBadges(viewModel.selectedActionUrls.value, counts)
                }
        }

        lifecycleScope.launch {
            viewModel.selectedActionUrls
                .flowWithLifecycle(lifecycle)
                .collect { selected ->
                    adapter.updateSelectionAndBadges(selected, viewModel.bookshelfCounts.value)
                    updateActionButtons(selected, cachedVisibleItems)
                }
        }

        lifecycleScope.launch {
            viewModel.actionInProgress
                .flowWithLifecycle(lifecycle)
                .collect {
                    updateActionButtons(viewModel.selectedActionUrls.value, cachedVisibleItems)
                }
        }

        lifecycleScope.launch {
            SourceSimilarityFilterManager.state
                .flowWithLifecycle(lifecycle)
                .collect { state ->
                    lastSessionState = state
                    if (state.sessionId > 0L) {
                        viewModel.syncSessionSelection(state.sessionId, state.results)
                    }
                    renderUiState(state)
                }
        }
    }

    private fun scheduleContentStatsUpdate() {
        val raw = binding.etContent.text?.toString().orEmpty()
        val chapterTitle = binding.etChapterTitle.text?.toString().orEmpty()
        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            delay(250L)
            val cleanLen = withContext(Dispatchers.Default) {
                ContentNormalizer.normalize(raw, chapterTitle).cleanLength
            }
            binding.tvContentStats.text = "原文 ${raw.length} 字符 · 有效 $cleanLen 字"
        }
    }

    private fun parseFiniteFloat(text: CharSequence?, range: ClosedFloatingPointRange<Float>, fallback: Float): Float {
        return text?.toString()?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(range) ?: fallback
    }

    private fun parseClampedInt(text: CharSequence?, range: IntRange, fallback: Int): Int {
        return text?.toString()?.toIntOrNull()?.coerceIn(range) ?: fallback
    }

    private fun parseFormBenchmark(): SimilarityFilterBenchmark {
        val minRatio = parseFiniteFloat(
            binding.etMinLengthRatio.text,
            SourceSimilarityFilterConfig.MIN_LENGTH_RATIO_RANGE,
            TextSimilarity.DEFAULT_MIN_LENGTH_RATIO,
        )
        return SimilarityFilterBenchmark(
            bookName = binding.etBookName.text?.toString()?.trim().orEmpty(),
            author = binding.etAuthor.text?.toString()?.trim().orEmpty(),
            chapterTitle = binding.etChapterTitle.text?.toString()?.trim().orEmpty(),
            rawContent = binding.etContent.text?.toString().orEmpty(),
            minLengthRatio = minRatio,
            maxLengthRatio = parseFiniteFloat(
                binding.etMaxLengthRatio.text,
                (minRatio + 0.1f)..SourceSimilarityFilterConfig.MAX_LENGTH_RATIO_UPPER,
                TextSimilarity.DEFAULT_MAX_LENGTH_RATIO,
            ),
            minSimilarity = parseFiniteFloat(
                binding.etMinSimilarity.text,
                SourceSimilarityFilterConfig.MIN_SIMILARITY_RANGE,
                TextSimilarity.DEFAULT_MIN_SIMILARITY,
            ),
            timeoutSeconds = parseClampedInt(
                binding.etTimeoutSec.text,
                SourceSimilarityFilterConfig.TIMEOUT_SECONDS_RANGE,
                SourceSimilarityFilterConfig.DEFAULT_TIMEOUT_SECONDS,
            ),
            concurrency = parseClampedInt(
                binding.etConcurrency.text,
                SourceSimilarityFilterConfig.CONCURRENCY_RANGE,
                SourceSimilarityFilterConfig.defaultConcurrency(),
            ),
            perHostLimit = parseClampedInt(
                binding.etPerHostLimit.text,
                SourceSimilarityFilterConfig.PER_HOST_LIMIT_RANGE,
                SourceSimilarityFilterConfig.DEFAULT_PER_HOST_LIMIT,
            ),
            incrementalOnly = binding.cbIncremental.isChecked,
        )
    }

    private fun startFilterFromForm() {
        val benchmark = parseFormBenchmark()
        val selectedScope = scopeOptions.getOrElse(binding.spScope.selectedItemPosition) {
            SimilarityFilterScope.ALL_TEXT
        }
        clearFocusAndHideKeyboard()
        binding.btnStartFilter.isEnabled = false
        binding.btnStartFilter.alpha = 0.45f
        lifecycleScope.launch {
            val validationError = withContext(Dispatchers.Default) {
                validateBenchmarkInputs(
                    bookName = benchmark.bookName,
                    chapterTitle = benchmark.chapterTitle,
                    rawContent = benchmark.rawContent,
                )
            }
            if (isFinishing || isDestroyed) return@launch
            if (validationError != null) {
                binding.btnStartFilter.isEnabled = true
                binding.btnStartFilter.alpha = 1f
                toastOnUi(SourceSimilarityFilterFormatter.formatValidationError(validationError))
                return@launch
            }
            viewModel.resolveTargetsAndStart(
                scope = selectedScope,
                onPrepared = { targets, skippedNonText ->
                    if (isFinishing || isDestroyed) return@resolveTargetsAndStart
                    if (targets.isEmpty()) {
                        toastOnUi("当前范围内没有可过滤的文本书源")
                        return@resolveTargetsAndStart
                    }
                    try {
                        val started = SourceSimilarityFilterManager.start(
                            context = this@SourceSimilarityFilterActivity,
                            benchmark = benchmark,
                            targets = targets,
                            skippedNonTextCount = skippedNonText,
                        )
                        if (started) {
                            viewModel.resultSearchQuery = ""
                            if (!binding.etResultSearch.text.isNullOrEmpty()) {
                                binding.etResultSearch.setText("")
                            }
                            viewModel.showConfigForce = false
                        } else {
                            toastOnUi(getString(R.string.similarity_filter_already_running))
                        }
                    } catch (e: Exception) {
                        toastOnUi("启动过滤服务失败: ${e.localizedMessage}")
                    }
                },
                onError = {
                    if (!isFinishing && !isDestroyed) {
                        toastOnUi("加载书源列表失败: ${it.localizedMessage}")
                    }
                },
                onFinally = {
                    if (!isFinishing && !isDestroyed) {
                        binding.btnStartFilter.isEnabled = true
                        binding.btnStartFilter.alpha = 1f
                    }
                },
            )
        }
    }

    private fun renderUiState(state: SimilarityFilterSessionState) {
        runningBackCallback.isEnabled = state.running
        val showResults = state.running || (state.finished && !viewModel.showConfigForce)
        if (lastShowingResults != showResults) {
            lastShowingResults = showResults
            clearFocusAndHideKeyboard()
        }

        if (!showResults) {
            binding.svConfig.visible()
            binding.llResultsContainer.gone()
            if (state.finished && state.results.isNotEmpty()) {
                binding.btnBackToResults.text = getString(
                    R.string.similarity_filter_back_to_results,
                    state.results.size,
                )
                binding.btnBackToResults.visible()
            } else {
                binding.btnBackToResults.gone()
            }
            updateNonTextSelectionBanner()
            return
        }

        binding.svConfig.gone()
        binding.llResultsContainer.visible()
        updateSkippedNonTextBanner(state.skippedNonTextCount)

        binding.progressBar.max = state.totalCount.coerceAtLeast(1)
        binding.progressBar.progress = state.completedCount.coerceAtMost(binding.progressBar.max)

        when {
            state.running -> {
                binding.tvProgressTitle.text = "正在过滤 (${state.completedCount}/${state.totalCount}) ${state.currentSourceName}"
                binding.btnStopOrReconfig.setText(R.string.similarity_filter_stop)
            }
            state.cancelled -> {
                binding.tvProgressTitle.text = "已停止（${state.completedCount}/${state.totalCount}）· 重新配置勾选「增量过滤」可续跑"
                binding.btnStopOrReconfig.setText(R.string.similarity_filter_reconfigure)
            }
            else -> {
                binding.tvProgressTitle.text = "过滤完成（${state.completedCount}/${state.totalCount}）"
                binding.btnStopOrReconfig.setText(R.string.similarity_filter_reconfigure)
            }
        }

        val summary = SimilarityResultSummary.from(state.results)
        binding.tvSummaryCounts.text = summary.formatSummaryLine(state.finished)
        filterChips.forEach { (chipView, filter) ->
            chipView.text = SourceSimilarityFilterFormatter.filterChipLabel(
                this,
                filter,
                summary.countFor(filter),
            )
        }
        refreshResultList(hasSelectableSameSiteDuplicates = summary.recommendDisableCount > 0)
    }

    private fun refreshResultList(
        hasSelectableSameSiteDuplicates: Boolean = lastSessionState.results.any {
            SimilarityResultFilter.RECOMMEND_DISABLE.matches(it)
        },
    ) {
        searchDebounceJob?.cancel()
        val visible = viewModel.filterAndSortVisibleItems(lastSessionState.results)
        cachedVisibleItems = visible
        val showDupTools = !lastSessionState.running &&
            hasSelectableSameSiteDuplicates &&
            (viewModel.activeFilter == SimilarityResultFilter.ALL ||
                viewModel.activeFilter == SimilarityResultFilter.PASSED ||
                viewModel.activeFilter == SimilarityResultFilter.RECOMMEND_DISABLE)
        binding.llPassedTools.visibility = if (showDupTools) View.VISIBLE else View.GONE
        if (visible.isEmpty()) binding.tvEmptyResults.visible() else binding.tvEmptyResults.gone()
        adapter.submitData(
            items = visible,
            selected = viewModel.selectedActionUrls.value,
            bookshelf = viewModel.bookshelfCounts.value,
        )
        updateActionButtons(viewModel.selectedActionUrls.value, visible)
    }

    private fun updateActionButtons(
        selected: Set<String>,
        visibleItems: List<SimilarityFilterItemResult>,
    ) {
        val selectedCount = selected.size
        val isRunning = lastSessionState.running
        val isBusy = viewModel.actionInProgress.value

        val isFiltered = viewModel.activeFilter != SimilarityResultFilter.ALL ||
            viewModel.resultSearchQuery.isNotEmpty()
        binding.tvSelectedCount.text = if (isFiltered) {
            val visibleSelectedCount = visibleItems.count { it.source.bookSourceUrl in selected }
            getString(R.string.similarity_filter_selected_count_filtered, visibleSelectedCount, selectedCount)
        } else {
            getString(R.string.similarity_filter_selected_count, selectedCount)
        }
        binding.tvClearSelection.visibility =
            if (selectedCount > 0 && !isRunning && !isBusy) View.VISIBLE else View.GONE

        val hasVisible = visibleItems.isNotEmpty()
        val allVisibleSelected = hasVisible && visibleItems.all { it.source.bookSourceUrl in selected }
        binding.tvSelectTabAll.isEnabled = hasVisible && !isBusy
        binding.tvSelectTabAll.alpha = if (hasVisible && !isBusy) 1f else 0.45f
        binding.tvSelectTabAll.setText(if (allVisibleSelected) R.string.un_select_all else R.string.select_all)

        if (isRunning) {
            binding.tvRunningActionHint.visible()
            binding.llActionButtons.gone()
        } else {
            binding.tvRunningActionHint.gone()
            binding.llActionButtons.visible()
        }
        binding.btnDisableSelected.isEnabled = selectedCount > 0 && !isRunning && !isBusy
    }

    private fun handleBatchScopeChanged(expectedSessionId: Long) {
        if (isFinishing || isDestroyed) return
        toastOnUi("待操作书源范围已变化，请核对勾选后重新确认")
        if (!lastSessionState.running &&
            !viewModel.showConfigForce &&
            lastSessionState.sessionId == expectedSessionId &&
            viewModel.selectedActionUrls.value.isNotEmpty()
        ) {
            confirmDisableSelected()
        }
    }

    private fun confirmDisableSelected() {
        if (lastSessionState.running || viewModel.actionInProgress.value || batchPrecheckInProgress) return
        val sessionSnapshotState = lastSessionState
        batchPrecheckInProgress = true
        viewModel.prepareDisableConfirmation(
            sessionState = sessionSnapshotState,
            onReady = { preview ->
                if (isFinishing || isDestroyed || viewModel.showConfigForce) return@prepareDisableConfirmation
                if (preview == null) {
                    toastOnUi("待操作书源已更新或为空，请重新过滤刷新")
                    return@prepareDisableConfirmation
                }
                if (preview.nonTextRemovedCount > 0) {
                    toastOnUi("已自动排除 ${preview.nonTextRemovedCount} 个转为非文本类型的书源")
                }
                if (preview.actionableTargetCount == 0) {
                    val reason = if (preview.retainedChangedClusterCount > 0) {
                        "受影响分组的保留源已停用、变更或转为非文本，已跳过对应分组，请重新过滤刷新"
                    } else {
                        "所选书源均已变更、删除或转为非文本，请重新过滤刷新"
                    }
                    toastOnUi(reason)
                    return@prepareDisableConfirmation
                }
                val snapshot = preview.snapshot
                val message = SourceSimilarityFilterFormatter.formatDisableConfirmMessage(
                    context = this,
                    preview = preview,
                    bookshelfCounts = viewModel.bookshelfCounts.value,
                )
                alert(title = "确认仅禁用书源", message = message) {
                    positiveButton("确认仅禁用") {
                        viewModel.disableSelected(
                            snapshot = snapshot,
                            onScopeChanged = { handleBatchScopeChanged(snapshot.sessionId) },
                            onDone = { result ->
                                if (!isFinishing && !isDestroyed) {
                                    toastOnUi(SourceSimilarityFilterFormatter.formatDisableResultToast(result))
                                }
                            },
                            onError = {
                                if (!isFinishing && !isDestroyed) {
                                    toastOnUi("禁用书源失败: ${it.localizedMessage}")
                                }
                            },
                        )
                    }
                    noButton()
                }
            },
            onError = {
                if (!isFinishing && !isDestroyed) {
                    toastOnUi("校验书源实时状态失败: ${it.localizedMessage}")
                }
            },
            onFinally = { batchPrecheckInProgress = false },
        )
    }

    override fun onToggleSelection(url: String, checked: Boolean) {
        viewModel.toggleActionSelection(url, checked)
    }

    override fun onItemClick(item: SimilarityFilterItemResult) {
        val dialogBinding = DialogSimilarityContentCompareBinding.inflate(layoutInflater)
        val statusLabel = item.status.label(this)
        dialogBinding.tvCompareHeader.text = SourceSimilarityFilterFormatter.formatCompareHeader(this, item)
        dialogBinding.tvCompareMetrics.text = SourceSimilarityFilterFormatter.formatCompareMetrics(this, item)

        val candidateText = item.contentPreview.ifBlank { "（无抓取正文：${item.detail.ifBlank { statusLabel }}）" }
        val benchmarkText = lastSessionState.benchmark?.normalizedContent?.bodyWithoutTitle
            ?.take(2000)
            ?.ifBlank { lastSessionState.benchmark?.rawContent?.take(2000) }
            .orEmpty()

        fun updateTabHighlight(showCandidate: Boolean) {
            dialogBinding.tvCompareBody.text = if (showCandidate) {
                candidateText
            } else {
                benchmarkText.ifBlank { "（无基准正文）" }
            }
            dialogBinding.svCompareBody.scrollTo(0, 0)
            dialogBinding.btnShowCandidate.isSelected = showCandidate
            dialogBinding.btnShowBenchmark.isSelected = !showCandidate
        }

        updateTabHighlight(showCandidate = true)
        dialogBinding.btnShowCandidate.setOnClickListener { updateTabHighlight(true) }
        dialogBinding.btnShowBenchmark.setOnClickListener { updateTabHighlight(false) }

        val sourceUrl = item.source.bookSourceUrl
        val openedSessionId = lastSessionState.sessionId
        val isSelected = sourceUrl in viewModel.selectedActionUrls.value
        alert(titleResource = R.string.similarity_filter_compare_title) {
            customView { dialogBinding.root }
            neutralButton(if (isSelected) "取消勾选" else "勾选此源") {
                if (lastSessionState.sessionId == openedSessionId &&
                    lastSessionState.results.any { it.source.bookSourceUrl == sourceUrl }
                ) {
                    viewModel.toggleActionSelection(sourceUrl, !isSelected)
                }
            }
            okButton()
        }
    }

    companion object {
        private const val EXTRA_SELECTED_SOURCES_KEY = "selectedSourcesKey"
        private const val EXTRA_PREFILL_FROM_DRAFT = "prefillFromDraft"
        private const val MAX_IMPORT_BYTES = 256 * 1024
        private const val ENCODING_PROBE_BYTES = 16 * 1024
        private const val SEARCH_DEBOUNCE_MS = 150L
        private const val LOCAL_CONTENT_ERROR_PREFIX = "获取本地书籍内容失败"

        fun supportsBook(book: Book?): Boolean =
            book != null && !book.isImage && !book.isAudio && !book.isVideo && !book.isPdf && !book.isWebFile

        fun start(context: Context, selectedSources: List<BookSourcePart>? = null) {
            val key = selectedSources?.let { IntentData.put(it) }
            context.startActivity<SourceSimilarityFilterActivity> {
                if (key != null) putExtra(EXTRA_SELECTED_SOURCES_KEY, key)
            }
        }

        /** 调用方应已在 IO 线程调用 SourceSimilarityFilterConfig.savePrefillDraft(...) 后再调用此方法。 */
        fun startFromSavedDraft(context: Context) {
            context.startActivity<SourceSimilarityFilterActivity> {
                putExtra(EXTRA_PREFILL_FROM_DRAFT, true)
            }
        }

        /**
         * 从阅读页或书籍详情页预填当前章节草稿并打开书源相似度过滤页。
         */
        fun startFromBook(
            activity: ComponentActivity,
            book: Book,
            chapterIndex: Int,
            currentChapter: BookChapter? = null,
            fallbackChapter: (() -> BookChapter?)? = null,
            fallbackContent: String = "",
            emptyContentHint: String? = null,
        ) {
            activity.lifecycleScope.launch {
                val hasContent = withContext(IO) {
                    val chapter = currentChapter
                        ?: appDb.bookChapterDao.getChapter(book.bookUrl, chapterIndex)
                        ?: fallbackChapter?.invoke()
                    val title = chapter?.title?.ifBlank { null } ?: book.durChapterTitle.orEmpty()
                    val cached = chapter?.let { BookHelp.getContent(book, it) }
                        ?.takeIf { it.isNotBlank() && !it.startsWith(LOCAL_CONTENT_ERROR_PREFIX) }
                    val content = cached ?: fallbackContent
                    SourceSimilarityFilterConfig.savePrefillDraft(
                        bookName = book.name,
                        author = book.author,
                        chapterTitle = title,
                        rawContent = content,
                    )
                    content.isNotBlank()
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (!hasContent && !emptyContentHint.isNullOrBlank()) {
                    activity.toastOnUi(emptyContentHint)
                }
                startFromSavedDraft(activity)
            }
        }
    }
}
