package io.github.mangi.eta.agent.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 远程路径的拼接与边界。
 *
 * 这些是**界面在发请求之前**就要算对的东西：上一级能点到哪儿、某个路径还在不在允许的
 * 根里面。算错的后果不是崩溃，而是用户点进一个服务端不认的目录，然后收到一句拒绝。
 */
class RemotePathTest {

    @Test
    fun childJoinsUnderTheParent() {
        assertEquals("/a/b/c", RemotePath.child("/a/b", "c"))
        // 根目录不能 trim 成空串，否则会拼出 "c" 这种相对路径。
        assertEquals("/c", RemotePath.child("/", "c"))
        // 尾部分隔符不能留下双斜杠。
        assertEquals("/a/b/c", RemotePath.child("/a/b/", "c"))
    }

    @Test
    fun childKeepsTheWindowsSeparatorStyle() {
        assertEquals("""C:\work\app""", RemotePath.child("""C:\work""", "app"))
        assertEquals("""C:\app""", RemotePath.child("""C:\""", "app"))
    }

    @Test
    fun parentWalksUpUntilTheRoot() {
        assertEquals("/a", RemotePath.parent("/a/b"))
        assertEquals("/a/b", RemotePath.parent("/a/b/c"))
        // `/a` 的上一级是根，没有可展示的路径。
        assertNull(RemotePath.parent("/a"))
        assertNull(RemotePath.parent("/"))
        assertEquals("""C:\""", RemotePath.parent("""C:\a"""))
        assertNull(RemotePath.parent("""C:\"""))
    }

    @Test
    fun insideAcceptsTheRootItselfAndItsDescendants() {
        val roots = listOf("/workspace")
        assertTrue(RemotePath.inside("/workspace", roots))
        assertTrue(RemotePath.inside("/workspace/app", roots))
        assertTrue(RemotePath.inside("/workspace/app/", roots))
    }

    @Test
    fun insideRejectsSiblingPrefixesAndParents() {
        val roots = listOf("/workspace")
        // 前缀相同但不是子目录：只做 startsWith 会把它放过去。
        assertFalse(RemotePath.inside("/workspace-other", roots))
        assertFalse(RemotePath.inside("/", roots))
        assertFalse(RemotePath.inside("/etc", roots))
    }

    @Test
    fun emptyRootsMeansNoRestriction() {
        // 这是服务端的语义（isWithinSpawnRoots 对空表恒真），不是我们的漏洞。
        assertTrue(RemotePath.inside("/anywhere", emptyList()))
    }

    @Test
    fun windowsPathsAreComparedAfterNormalizingSeparators() {
        val roots = listOf("""C:\work""")
        assertTrue(RemotePath.inside("""C:\work\app""", roots))
        assertTrue(RemotePath.inside("C:/work/app", roots))
        assertFalse(RemotePath.inside("""C:\workspace""", roots))
    }
}
