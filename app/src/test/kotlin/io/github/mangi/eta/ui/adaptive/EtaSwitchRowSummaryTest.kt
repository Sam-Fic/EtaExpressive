package io.github.mangi.eta.ui.adaptive

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 行内副标题规范 §2.16 的布局回归：空串必须等同「没有副标题」。
 *
 * 传 `summary = ""` 时若仍渲染空 Text，行会白白多占一行高度（截图上「终端与文件」等
 * 没有副标题的开关行与有副标题的行一样高）。这里直接量行高：空串行必须与不传副标题
 * 的行等高，且明显矮于真正带副标题的行。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EtaSwitchRowSummaryTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun blankSummaryKeepsSingleLineHeight() {
        compose.setContent {
            MaterialExpressiveTheme(motionScheme = MotionScheme.expressive()) {
                Column {
                    EtaSegmentedColumn {
                        item(key = "absent") {
                            EtaSwitchRow(
                                title = "无副标题",
                                checked = true,
                                onCheckedChange = {},
                                summary = null,
                            )
                        }
                        item(key = "blank") {
                            EtaSwitchRow(
                                title = "空副标题",
                                checked = true,
                                onCheckedChange = {},
                                summary = "",
                            )
                        }
                        item(key = "present") {
                            EtaSwitchRow(
                                title = "有副标题",
                                checked = false,
                                onCheckedChange = {},
                                summary = "已被总开关关闭",
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        fun rowHeight(title: String) = compose.onNodeWithText(title)
            .getUnclippedBoundsInRoot()
            .let { it.bottom - it.top }

        assertEquals("空串副标题必须与不传副标题等高", rowHeight("无副标题"), rowHeight("空副标题"))
        assertTrue("带副标题的行应比单行高", rowHeight("有副标题") > rowHeight("空副标题"))
    }
}