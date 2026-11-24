package io.github.mangi.eta.ui.screens.chat

import androidx.compose.ui.state.ToggleableState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 文件夹父行整组勾选的三态口径：与单行勾选共用一份勾选集合，
 * 全选 → On、部分 → Indeterminate、未选 → Off、空组 → null（不挂勾选框）。
 */
class ManageFolderSelectionTest {
    private val members = listOf("a", "b", "c")

    @Test
    fun emptyGroupHasNoCheckbox() {
        assertEquals(null, folderSelectionState(emptyList(), setOf("a")))
    }

    @Test
    fun noneSelectedIsOff() {
        assertEquals(ToggleableState.Off, folderSelectionState(members, emptySet()))
        // 选中的会话都在别组时，本组仍是 Off。
        assertEquals(ToggleableState.Off, folderSelectionState(members, setOf("x", "y")))
    }

    @Test
    fun partialSelectionIsIndeterminate() {
        assertEquals(ToggleableState.Indeterminate, folderSelectionState(members, setOf("a")))
        assertEquals(ToggleableState.Indeterminate, folderSelectionState(members, setOf("a", "c")))
    }

    @Test
    fun allSelectedIsOn() {
        assertEquals(ToggleableState.On, folderSelectionState(members, members.toSet()))
        // 集合里还有别组会话不影响本组判 On。
        assertEquals(ToggleableState.On, folderSelectionState(members, members.toSet() + "z"))
    }

    @Test
    fun clickFillsWholeGroupFromOff() {
        assertEquals(members.toSet(), toggleFolderSelection(members, emptySet()))
    }

    @Test
    fun clickFillsWholeGroupFromIndeterminate() {
        // 半选点击是「补齐到全选」，不是两段式反转。
        assertEquals(members.toSet(), toggleFolderSelection(members, setOf("b")))
    }

    @Test
    fun clickClearsWholeGroupFromOn() {
        assertEquals(setOf("z"), toggleFolderSelection(members, members.toSet() + "z"))
    }

    @Test
    fun clickOnEmptyGroupIsNoOp() {
        assertEquals(setOf("a"), toggleFolderSelection(emptyList(), setOf("a")))
    }
}
