package com.openminis.app.ui.chat.voice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.components.PickerModalityFilter
import com.openminis.app.ui.components.UnifiedModelPickerSheet

/**
 * [T-android-tts-capsule-unified-picker] Voice OUTPUT (TTS) model picker —
 * Android port of iOS UnifiedModelPicker(config: .voiceOutput()).
 *
 * Selection writes ProviderRepository.voiceOutputOverrideEntryId.
 *
 * (Lived in VoiceInputPickerSheet.kt until the voice-input subsystem was
 * removed; the read-aloud capsule still needs it, so it moved here.)
 */
@Composable
fun VoiceOutputPickerSheet(
    providerRepository: ProviderRepository,
    onDismiss: () -> Unit,
    onEditProvider: ((instanceId: String) -> Unit)? = null,
) {
    val config by providerRepository.config.collectAsState()
    UnifiedModelPickerSheet(
        providerRepository = providerRepository,
        title = stringResource(R.string.tts_capsule_picker_title),
        modalityFilter = PickerModalityFilter.AUDIO_OUTPUT,
        boundGroup = config.voiceOutputGroupId?.let { gid ->
            config.modelGroups.find { it.id == gid }
        },
        boundGroupName = providerRepository.voiceOutputGroupName(),
        selectedId = providerRepository.voiceOutputOverrideEntryId,
        onSelect = { providerRepository.voiceOutputOverrideEntryId = it },
        onDismiss = onDismiss,
        onEditProvider = onEditProvider,
    )
}
