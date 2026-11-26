package io.github.mangi.eta.agent.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelFailureTest {
    @Test
    fun classifiesTokenAndPayloadOverflowMessages() {
        val messages = listOf(
            "The input token count (123) exceeds the maximum number of tokens allowed (100).",
            "Total token count (1500000) exceeds the maximum allowed (1048576).",
            "Prompt token count exceeds the configured limit.",
            "The request exceeds the maximum allowed input tokens.",
            "This request exceeds the context window.",
            "Too many tokens in the request.",
            "Request payload size exceeds the limit: 20971520 bytes.",
        )
        for (status in listOf(400, 413)) {
            for (message in messages) {
                val body = JSONObject().put("error", JSONObject().put("message", message)).toString()
                val failure = AgentModelFailure.http(status, body)
                assertEquals("$status: $message", "CONTEXT_WINDOW_EXCEEDED", failure.code)
                assertFalse(failure.retryable)
            }
        }
    }

    @Test
    fun outputTokenLimitRemainsAnOrdinaryBadRequest() {
        for (message in listOf(
            "max_output_tokens exceeds the allowed limit",
            "Output token count exceeds the maximum allowed output tokens.",
            "max_output_tokens: too many tokens",
            "max_tokens: too many tokens",
            "Output token count: too many tokens",
        )) {
            val body = JSONObject().put("error", JSONObject().put("message", message)).toString()
            val failure = AgentModelFailure.http(400, body)
            assertEquals(message, "HTTP_400", failure.code)
            assertFalse(failure.retryable)
        }
    }

    @Test
    fun extractsGoogleValidationUrlFrom403() {
        val body = """{"error":{"code":403,"message":"Verify your account to continue.","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"VALIDATION_REQUIRED","metadata":{"validation_url":"https://accounts.google.com/signin/continue?sarp=1&plt=token"}}]}}"""
        val failure = AgentModelFailure.http(403, body)
        assertTrue(failure.message!!.contains("accounts.google.com/signin/continue"))
        assertTrue(failure.message!!.contains("无痕"))
        assertEquals(
            "https://accounts.google.com/signin/continue?sarp=1&plt=token",
            AgentModelFailure.extractGoogleValidationUrl(
                org.json.JSONObject(body).getJSONObject("error"),
                body,
            ),
        )
    }

    @Test
    fun classifiesHtmlContentTypeInsteadOfLeakingOkHttpMessage() {
        val failure = AgentModelFailure.transport(
            IllegalStateException("Invalid content-type: text/html; charset=utf-8"),
        )
        assertTrue(failure is AgentModelFailure)
        assertTrue(failure!!.message!!.contains("网页"))
        assertTrue(!failure.message!!.startsWith("Invalid content-type"))
        assertEquals("HTTP_200", failure.code)
    }

    @Test
    fun htmlErrorPageUsesTitle() {
        val failure = AgentModelFailure.unexpectedResponse(
            status = 502,
            contentType = "text/html; charset=utf-8",
            body = "<html><head><title>502 Bad Gateway</title></head><body>nginx</body></html>",
        )
        assertTrue(failure.message!!.contains("502 Bad Gateway"))
        assertTrue(failure.message!!.contains("网页"))
        assertTrue(failure.retryable)
    }

    @Test
    fun htmlTitleCollapsesWhitespace() {
        val failure = AgentModelFailure.unexpectedResponse(
            status = 502,
            contentType = "text/html",
            body = "<html><head><title>  502\nBad   Gateway  </title></head></html>",
        )
        assertTrue(failure.message!!.contains("502 Bad Gateway"))
    }

    @Test
    fun responsesEventStreamOnChatEndpointAsksToSwitchMode() {
        val failure = AgentModelFailure.unexpectedResponse(
            status = 200,
            contentType = "text/plain",
            body = "event: response.created\ndata: {\"type\":\"response.created\"}\n\n",
        )
        assertTrue(failure.message!!.contains("Responses API"))
        assertTrue(!failure.retryable)
    }
}
