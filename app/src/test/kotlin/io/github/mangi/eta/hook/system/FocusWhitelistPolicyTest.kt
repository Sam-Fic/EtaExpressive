package io.github.mangi.eta.hook.system

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.os.Bundle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 焦点通知放行只认精确包名：近邻串（`.plugin` / `.eta2` / ComponentName 全串）都不得命中，
 * 否则等于把 SystemUI 的白名单校验扩到了别的应用。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FocusWhitelistPolicyTest {
    private val eta = "io.github.mangi.eta"

    @Test
    fun `matches exact package in string arguments`() {
        assertTrue(FocusWhitelistPolicy.mentionsPackage(listOf(eta), eta))
        assertTrue(FocusWhitelistPolicy.mentionsPackage(listOf(null, "other", eta), eta))
    }

    @Test
    fun `matches entries of a string array`() {
        assertTrue(
            FocusWhitelistPolicy.mentionsPackage(
                listOf(arrayOf("other", eta)),
                eta,
            ),
        )
    }

    @Test
    fun `matches application info package`() {
        val info = ApplicationInfo().apply { packageName = eta }
        assertTrue(FocusWhitelistPolicy.mentionsPackage(listOf(info), eta))
    }

    @Test
    fun `matches component name package`() {
        val component = ComponentName(eta, "$eta.MainActivity")
        assertTrue(FocusWhitelistPolicy.mentionsPackage(listOf(component), eta))
    }

    @Test
    fun `matches package key inside a bundle`() {
        val extras = Bundle().apply { putString("package", eta) }
        assertTrue(FocusWhitelistPolicy.mentionsPackage(listOf(extras), eta))
    }

    @Test
    fun `does not match near miss package names`() {
        for (candidate in listOf(
            "$eta.plugin",
            "${eta}2",
            "$eta/io.github.mangi.eta.MainActivity",
            "io.github.mangi",
        )) {
            assertFalse(candidate, FocusWhitelistPolicy.mentionsPackage(listOf(candidate), eta))
        }
        // ComponentName 的 packageName 是精确字段；扁平化字符串不能被当成包名。
        assertFalse(
            FocusWhitelistPolicy.mentionsPackage(
                listOf(ComponentName("io.github.mangi.eta2", "io.github.mangi.eta2.Main")),
                eta,
            ),
        )
    }

    @Test
    fun `stops at depth limit without throwing`() {
        var nested: Any = eta
        repeat(6) { nested = arrayOf(nested) }
        assertFalse(FocusWhitelistPolicy.mentionsPackage(listOf(nested), eta))
    }

    @Test
    fun `ignores empty and unsupported arguments`() {
        assertFalse(FocusWhitelistPolicy.mentionsPackage(emptyList<Any>(), eta))
        assertFalse(FocusWhitelistPolicy.mentionsPackage(listOf(null, 1, true), eta))
    }

    @Test
    fun `package argument detection gates the signature fallback window`() {
        assertFalse(FocusWhitelistPolicy.hasPackageArgument(emptyList<Any>()))
        assertFalse(FocusWhitelistPolicy.hasPackageArgument(listOf(null, 1, true)))
        assertTrue(FocusWhitelistPolicy.hasPackageArgument(listOf("any.channel")))
        assertTrue(FocusWhitelistPolicy.hasPackageArgument(listOf(arrayOf("a", "b"))))
        assertTrue(
            FocusWhitelistPolicy.hasPackageArgument(
                listOf(Bundle().apply { putString("package", "other.package") }),
            ),
        )
        // 明确写着别的包名时，签名时间窗不得兜底。
        val other = ApplicationInfo().apply { packageName = "other.package" }
        assertTrue(FocusWhitelistPolicy.hasPackageArgument(listOf(other)))
    }
}