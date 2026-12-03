package io.github.mangi.eta.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.doubao.DoubaoAsrProtocol
import io.github.mangi.eta.agent.voice.doubao.DoubaoVoiceConfig
import io.github.mangi.eta.agent.voice.offline.OfflineSpeechPack
import io.github.mangi.eta.ui.adaptive.EtaClickableRow
import io.github.mangi.eta.ui.adaptive.EtaSegmentedTextField
import io.github.mangi.eta.ui.adaptive.EtaSwitchRow

/** 「语音识别」分区：云识别与本机离线识别两套配置，外加离线语音包。 */
@Composable
internal fun VoiceRecognitionSettingsScreen(onBack: () -> Unit) {
    VoiceSettingsSectionPage(title = stringResource(R.string.voice_section_speech), onBack = onBack) {
        item(key = "recognition") { VoiceConversationRecognitionSettings() }
    }
}

/** 识别方式与离线包的行体；不含场景准入开关（「启用语音对话」属于「语音对话」页）。 */
@Composable
internal fun VoiceConversationRecognitionSettings() {
    val context = LocalContext.current
    val config by DoubaoVoiceConfig.state.collectAsState()
    var resourcePicker by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { DoubaoVoiceConfig.load(context); OfflineSpeechPack.initialize(context) }
    // 云识别/本机识别两套配置随开关用 visible 平铺切换，共用一组分段列表。
    VoiceGroup {
        item {
            EtaSwitchRow(
                title = stringResource(R.string.voice_conversation_cloud_asr),
                checked = config.conversationCloudAsr,
                onCheckedChange = { DoubaoVoiceConfig.save(context, config.copy(conversationCloudAsr = it)) },
            )
        }
        item(visible = config.conversationCloudAsr) {
            // 与上方分段行同容器：无边框输入框嵌进行内，不再突兀。
            EtaSegmentedTextField(
                label = stringResource(R.string.speech_asr_api_key),
                value = config.conversationAsrKey,
                onValueChange = { DoubaoVoiceConfig.save(context, config.copy(conversationAsrKey = it)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                placeholder = { Text(stringResource(R.string.speech_paste_api_key)) },
            )
        }
        item(visible = config.conversationCloudAsr) {
            EtaClickableRow(
                title = stringResource(R.string.voice_conversation_asr_resource),
                summary = config.conversationResource,
                onClick = { resourcePicker = true },
            )
        }
    }
    // 本机识别才需要离线语音包；它自成一组分段卡片，与上面的识别方式分组分开。
    if (!config.conversationCloudAsr) {
        OfflineSpeechPackColumn(modifier = Modifier.padding(VoiceGroupInsets))
    }
    SpeechRadioPickerDialog(
        show = resourcePicker,
        title = stringResource(R.string.voice_conversation_asr_resource),
        rows = DoubaoAsrProtocol.resources.map { it to it },
        selectedId = config.conversationResource,
        emptyText = "",
        onDismiss = { resourcePicker = false },
        onSelected = {
            DoubaoVoiceConfig.save(context, config.copy(conversationResource = it)); resourcePicker = false
        },
    )
}
