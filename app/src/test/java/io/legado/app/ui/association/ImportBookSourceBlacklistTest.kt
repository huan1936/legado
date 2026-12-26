package io.legado.app.ui.association

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportBookSourceBlacklistTest {

    @Test
    fun `blacklisted new or updated sources are deselected by default`() {
        val newSource = ImportBookSourceStatus(isNew = true, isUpdate = false)
        val updateSource = ImportBookSourceStatus(isNew = false, isUpdate = true)

        assertFalse(
            resolveImportSourceSelection(
                status = newSource,
                manualSelection = null,
                selectExisting = false,
                isBlacklisted = true,
            )
        )
        assertFalse(
            resolveImportSourceSelection(
                status = updateSource,
                manualSelection = null,
                selectExisting = false,
                isBlacklisted = true,
            )
        )
    }

    @Test
    fun `manual re-selection and explicit reimport override blacklist default`() {
        val newSource = ImportBookSourceStatus(isNew = true, isUpdate = false)

        assertTrue(
            resolveImportSourceSelection(
                status = newSource,
                manualSelection = true,
                selectExisting = false,
                isBlacklisted = true,
            )
        )
        assertTrue(
            resolveImportSourceSelection(
                status = newSource,
                manualSelection = null,
                selectExisting = true,
                isBlacklisted = true,
            )
        )
    }

    @Test
    fun `bulk select avoids deadlock and vacuous truth when all items are blacklisted`() {
        val blacklistedFlags = listOf(true, true)
        val selectedFlags = mutableListOf(false, false)

        // 当全部都是黑名单且 includeBlacklisted = false 时，不可判定为已全选（防止空集真值）
        assertFalse(
            isAllBulkSelectableSelected(
                indices = blacklistedFlags.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = blacklistedFlags[idx],
                        includeBlacklisted = false,
                    )
                },
                isSelected = { selectedFlags[it] },
            )
        )

        // 混合列表：选中所有非黑名单源后，isAllBulkSelectableSelected 返回 true，点击可取消全选
        val mixedBlacklist = listOf(false, true, false)
        val mixedSelected = mutableListOf(true, false, true)
        assertTrue(
            isAllBulkSelectableSelected(
                indices = mixedBlacklist.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = mixedBlacklist[idx],
                        includeBlacklisted = false,
                    )
                },
                isSelected = { mixedSelected[it] },
            )
        )

        // 仅看黑名单筛选视图下（includeBlacklisted = true），可正常全选与取消全选
        assertFalse(
            isAllBulkSelectableSelected(
                indices = blacklistedFlags.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = blacklistedFlags[idx],
                        includeBlacklisted = true,
                    )
                },
                isSelected = { selectedFlags[it] },
            )
        )
        selectedFlags[0] = true
        selectedFlags[1] = true
        assertTrue(
            isAllBulkSelectableSelected(
                indices = blacklistedFlags.indices,
                isBulkSelectable = { idx ->
                    isBulkSelectableImportSource(
                        canImport = true,
                        isBlacklisted = blacklistedFlags[idx],
                        includeBlacklisted = true,
                    )
                },
                isSelected = { selectedFlags[it] },
            )
        )
    }

    @Test
    fun `manual selection bound to normalized url is dropped when url changes to blacklisted target`() {
        val selectedA = BoundManualSelection(
            normalizedUrl = "https://source-a.example",
            selected = true,
        )
        // 规则替换或编辑把 A 的地址改成黑名单 B 后，旧勾选不得沿用到 B
        val afterRewriteToBlacklistedB = resolveBoundManualSelection(
            previous = selectedA,
            currentUrl = "https://source-b.example/",
            isBlacklisted = true,
        )
        assertNull(afterRewriteToBlacklistedB)
        assertFalse(
            resolveImportSourceSelection(
                status = ImportBookSourceStatus(isNew = true, isUpdate = false),
                manualSelection = afterRewriteToBlacklistedB?.selected,
                selectExisting = false,
                isBlacklisted = true,
            )
        )

        // 规范化 URL 等价（大小写或尾斜杠变化）且原为手动勾选恢复时，黑名单项仍保留原有手动勾选
        val equivalentBlacklistedA = resolveBoundManualSelection(
            previous = selectedA,
            currentUrl = "  HTTPS://SOURCE-A.EXAMPLE///  ",
            isBlacklisted = true,
        )
        assertEquals(selectedA, equivalentBlacklistedA)
        assertTrue(
            resolveImportSourceSelection(
                status = ImportBookSourceStatus(isNew = false, isUpdate = false),
                manualSelection = equivalentBlacklistedA?.selected,
                selectExisting = false,
                isBlacklisted = true,
            )
        )

        // 空地址不得沿用任何历史选择
        assertNull(resolveBoundManualSelection(selectedA, "   ", isBlacklisted = false))
        assertNull(resolveBoundManualSelection(selectedA, "   ", isBlacklisted = true))
        assertNull(
            resolveBoundManualSelection(
                BoundManualSelection("", true),
                "https://source-a.example",
                isBlacklisted = false,
            )
        )
    }

    @Test
    fun `manual selection is preserved across url edits for non-blacklisted targets and manual unchecks`() {
        // 手动取消勾选后，编辑 URL 为新的非黑名单地址时必须保持未勾选（不能被自动回勾）
        val uncheckedA = BoundManualSelection(
            normalizedUrl = "https://filter.invalid/candidate-1",
            selected = false,
        )
        val editedUnchecked = resolveBoundManualSelection(
            previous = uncheckedA,
            currentUrl = "https://filter.invalid/edited/",
            isBlacklisted = false,
        )
        assertEquals(
            BoundManualSelection("https://filter.invalid/edited", false),
            editedUnchecked,
        )
        assertFalse(
            resolveImportSourceSelection(
                status = ImportBookSourceStatus(isNew = true, isUpdate = false),
                manualSelection = editedUnchecked?.selected,
                selectExisting = false,
                isBlacklisted = false,
            )
        )

        // 手动勾选后，编辑 URL 为非黑名单地址时同样保留手动勾选，并更新绑定 URL
        val checkedA = BoundManualSelection(
            normalizedUrl = "https://source-a.example",
            selected = true,
        )
        val editedToNormalC = resolveBoundManualSelection(
            previous = checkedA,
            currentUrl = "https://source-c.example/",
            isBlacklisted = false,
        )
        assertEquals(
            BoundManualSelection("https://source-c.example", true),
            editedToNormalC,
        )
        assertTrue(
            resolveImportSourceSelection(
                status = ImportBookSourceStatus(isNew = false, isUpdate = false),
                manualSelection = editedToNormalC?.selected,
                selectExisting = false,
                isBlacklisted = false,
            )
        )
        // 后续再从 C 改成黑名单 B 时，因绑定已更新为 C (!= B)，旧勾选仍会被黑名单拦截
        assertNull(
            resolveBoundManualSelection(
                previous = editedToNormalC,
                currentUrl = "https://source-b.example",
                isBlacklisted = true,
            )
        )
    }
}
