package io.github.mangi.eta.agent.delegation

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SubAgentMediaDeliveryTest {
    @Test fun onlyStagedArtifactsBecomeReplyMarkdown() {
        val json = JSONObject().put("role", "image_generation").put("status", "completed")
            .put("result", "橘猫\n\n![generated](/data/user/0/io.github.mangi.eta/cache/eta-chat-images/conv/a.png)\n\n" +
                "[文档](https://example.com/page)\n\n![remote](https://cdn.example.com/b.png)")
        assertEquals(
            "![generated](/data/user/0/io.github.mangi.eta/cache/eta-chat-images/conv/a.png)",
            SubAgentMediaDelivery.replyMarkdown(json),
        )
    }

    @Test fun explicitDeliveryMarkdownSurvivesPagedResult() {
        val json = JSONObject().put("role", "video_generation").put("status", "completed")
            .put("delivery_markdown", "![generated](/data/user/0/io.github.mangi.eta/cache/eta-chat-images/conv/v.mp4)")
            .put("result", "")
        assertEquals(
            "![generated](/data/user/0/io.github.mangi.eta/cache/eta-chat-images/conv/v.mp4)",
            SubAgentMediaDelivery.replyMarkdown(json),
        )
    }

    @Test fun incompleteOrNonMediaTasksHaveNoDeliveryMarkdown() {
        assertEquals("", SubAgentMediaDelivery.replyMarkdown(JSONObject().put("role", "image_generation").put("status", "running")
            .put("delivery_markdown", "![generated](/cache/eta-chat-images/a.png)")))
        assertEquals("", SubAgentMediaDelivery.replyMarkdown(JSONObject().put("role", "research").put("status", "completed")
            .put("result", "![generated](/cache/eta-chat-images/a.png)")))
    }
}