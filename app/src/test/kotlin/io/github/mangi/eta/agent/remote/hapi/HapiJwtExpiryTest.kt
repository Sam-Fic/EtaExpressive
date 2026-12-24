package io.github.mangi.eta.agent.remote.hapi

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JWT 过期时间解析。
 *
 * 这段逻辑决定了「什么时候换令牌」，判错的两种方向都有代价：读成永不过期会在
 * 请求中途被 401 打断；读成立刻过期会每个请求都换一次令牌。
 */
class HapiJwtExpiryTest {

    private fun token(payload: String): String {
        val body = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
        return "eyJhbGciOiJIUzI1NiJ9.$body.signature"
    }

    @Test
    fun readsExpiryFromPayload() {
        val exp = 1_800_000_000L
        assertEquals(exp * 1000L, hapiJwtExpiresAt(token("""{"sub":"u","exp":$exp}""")) ?: -1L)
    }

    @Test
    fun decodesWhateverThePayloadLengthIs() {
        // JWT 的 payload 是不带 padding 的 base64url，长度不一定对齐到 4。
        // 直接丢给 java.util.Base64 会抛 IllegalArgumentException，所以实现里手动补齐；
        // 这里遍历四种长度余数，至少有一个是「必须补齐才解得出」的。
        val exp = 1_790_000_123L
        for (extra in 0..3) {
            val json = """{"exp":$exp,"p":"${"x".repeat(extra)}"}"""
            assertEquals(
                "payload 长度余数 $extra 时解析失败",
                exp * 1000L,
                hapiJwtExpiresAt(token(json)) ?: -1L,
            )
        }
    }

    @Test
    fun missingExpIsNullNotForever() {
        assertNull(hapiJwtExpiresAt(token("""{"sub":"u"}""")))
    }

    @Test
    fun notAJwtIsNull() {
        assertNull(hapiJwtExpiresAt("not-a-jwt"))
        assertNull(hapiJwtExpiresAt(""))
    }

    @Test
    fun payloadThatIsNotJsonIsNull() {
        assertNull(hapiJwtExpiresAt(token("hello")))
    }
}
