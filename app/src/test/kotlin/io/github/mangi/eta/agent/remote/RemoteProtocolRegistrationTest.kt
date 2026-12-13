package io.github.mangi.eta.agent.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 协议目录与注册表的一致性。
 *
 * `RemoteProtocols` 的 KDoc 里写着「目录里写了、适配器没写」是唯一容易漏的状态，
 * 而漏了的表现是：下拉里能看到这个协议，接上却永远连不上。这里把它变成一条断言。
 */
class RemoteProtocolRegistrationTest {

    @Test
    fun everyDescriptorHasAnAdapter() {
        assertEquals(
            RemoteProtocols.all().map { it.id }.toSet(),
            RemoteProtocolRegistry.ids(),
        )
    }

    @Test
    fun hapiIsSelectableWithItsOwnDefaultPort() {
        assertTrue(RemoteProtocolRegistry.has(RemoteProtocols.HAPI_ID))
        assertNotNull(RemoteProtocols.descriptor(RemoteProtocols.HAPI_ID))
        // hub 默认监听 3006；预填成 pi 的 8800 会让用户第一步就填错。
        assertEquals(3006, RemoteProtocols.defaultPortOf(RemoteProtocols.HAPI_ID))
        // 老协议不能被这次改动带偏。
        assertEquals(8800, RemoteProtocols.defaultPortOf(RemoteProtocols.PI_ID))
        assertEquals(4096, RemoteProtocols.defaultPortOf(RemoteProtocols.OPENCODE_ID))
    }

    @Test
    fun unknownProtocolFallsBackToAPortInsteadOfZero() {
        // 返回 0 会在新建表单里显示一个空端口框，而用户此时还没做错任何事。
        assertEquals(8800, RemoteProtocols.defaultPortOf("unknown-protocol"))
    }

    @Test
    fun hapiDoesNotClaimCapabilitiesItCannotBack() {
        val capabilities = RemoteProtocolRegistry.capabilitiesOf(RemoteProtocols.HAPI_ID)
        assertNotNull(capabilities)
        requireNotNull(capabilities)
        // 能列会话、能切、能中断——S1 已经做到的部分。
        assertTrue(capabilities.supportsSessions)
        assertTrue(capabilities.supportsInterrupt)
        // S4 接上了 `agentState.requests` → 确认卡，所以提问位可以声明为 true。
        assertTrue(capabilities.supportsPrompt)
        // S5 接上了 `POST /sessions/:id/upload`（base64 → 落盘 path），所以附件位也是 true。
        // 注意「能上传」不等于「能回读」：上传目录在会话工作目录之外，没有合法下载通路。
        assertTrue(capabilities.supportsAttachments)
        // 新建会话、历史分页还没接：声明成 true 会让界面给出点了没反应的控件。
        assertFalse(capabilities.supportsNewSession)
        assertFalse(capabilities.supportsHistoryPaging)
    }

    @Test
    fun existingProtocolsStillDeclareNewSessionSupport() {
        // 新增的能力位不能悄悄把 pi / OpenCode 的「+」关掉。
        assertTrue(RemoteProtocolRegistry.capabilitiesOf(RemoteProtocols.PI_ID)?.supportsNewSession == true)
        assertTrue(RemoteProtocolRegistry.capabilitiesOf(RemoteProtocols.OPENCODE_ID)?.supportsNewSession == true)
    }
}
