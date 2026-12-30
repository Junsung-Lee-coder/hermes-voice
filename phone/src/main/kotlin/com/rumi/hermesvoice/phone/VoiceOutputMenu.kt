package com.rumi.hermesvoice.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.rumi.hermesvoice.core.headset.*
import com.rumi.hermesvoice.core.settings.SettingsHelp
import com.rumi.hermesvoice.core.settings.WatchSettings
import com.rumi.hermesvoice.l10n.tr

private object OutputIcons {
    private fun outline(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f).build()
    val none = outline("None", "M21 12a9 9 0 1 1-18 0a9 9 0 1 1 18 0M5.6 5.6l12.8 12.8")
    val default = outline("Default", "M3 5h18v12H3zM1 20h22")
    val buds = outline("Earphones", "M10 19a1.5 1.5 0 0 1-3 0v-6H6a4.5 4.5 0 1 1 4-4.5zM14 19a1.5 1.5 0 0 0 3 0v-6h1a4.5 4.5 0 1 0-4-4.5z")
    val speaker = outline("Speaker", "M6 4h12v16H6zM15 13a3 3 0 1 1-6 0a3 3 0 1 1 6 0M11 7h2M3 8q-3 4 0 8M21 8q3 4 0 8")
    val check = outline("Check", "M3 12l6 6L21 6")
}

@Composable
private fun OutputRow(tag: String, icon: ImageVector, title: String, selected: Boolean, subtitle: String? = null, pick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val description = listOfNotNull(title, subtitle).joinToString(" · ")
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp).clip(MaterialTheme.shapes.small)
        .background(if (selected) colors.primaryContainer else Color.Transparent)
        .testTag("voice_output_$tag").selectable(selected, role = Role.RadioButton, onClick = pick)
        .semantics { contentDescription = description }.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, tint = if (selected) colors.primary else colors.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (selected) colors.onPrimaryContainer else colors.onSurface)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (selected) Icon(OutputIcons.check, null, tint = colors.primary)
    }
}

@Composable
private fun outputTitle(choice: VoiceOutput): String = when (choice) {
    VoiceOutput.None -> tr("None")
    VoiceOutput.Default -> tr("Default")
    VoiceOutput.Phone -> tr("Phone")
    VoiceOutput.Watch -> tr("Watch")
    VoiceOutput.Headset -> tr("Earphones")
    is VoiceOutput.Device -> when {
        choice.key.kind == OutputKind.WIRED -> tr("Wired earphones")
        choice.key.name.isBlank() -> tr("Audio device")
        else -> choice.key.name
    }
}

@Composable
internal fun VoiceOutputMenu(choice: VoiceOutput, settings: WatchSettings, policy: HeadsetPolicy,
                             watchReachable: Boolean?, platform: OutputPickerPlatform, onSelect: (VoiceOutput) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var switcherAvailable by remember(platform) { mutableStateOf(platform.supportsSwitcher) }
    LifecycleStartEffect(policy, platform) {
        val audio = policy.watch { revision++ }
        val bluetooth = platform.watchA2dp { revision++ }
        revision++
        onStopOrDispose {
            bluetooth.close()
            audio.close()
        }
    }
    val devices = remember(policy, revision) { policy.mediaOutputs() }
    val inactive = remember(policy, platform, revision) { policy.inactiveA2dp(devices, platform.connectedA2dp()) }
    val chosen = (choice as? VoiceOutput.Device)?.key
    val activeSelection = chosen?.resolve(devices)
    val inactiveSelection = if (activeSelection == null && chosen != null) inactive.singleOrNull(chosen::matches) else null
    val missing = when (choice) {
        is VoiceOutput.Device -> activeSelection == null && inactiveSelection == null
        VoiceOutput.Headset -> policy.route().privateEndpoint == null
        VoiceOutput.Watch -> watchReachable == false
        else -> false
    }
    val label = tr("Voice playback device")
    val currentKey = activeSelection?.outputKey() ?: inactiveSelection
    val title = outputTitle(currentKey?.let { VoiceOutput.Device(it) } ?: choice)
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        InfoHelpButton(SettingsHelp.voiceOutput())
    }
    Box {
        Row(Modifier.fillMaxWidth().onSizeChanged { width = it.width }.heightIn(min = 48.dp)
            .border(1.5.dp, colors.primary, MaterialTheme.shapes.medium).clip(MaterialTheme.shapes.medium)
            .testTag("voice_output").clickable(role = Role.Button) { expanded = !expanded }
            .semantics { contentDescription = label; stateDescription = title }.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Icon(ComposerIcons.Chevron, null, Modifier.rotate(if (expanded) -90f else 90f), tint = colors.primary)
        }
        fun pick(value: VoiceOutput) { expanded = false; onSelect(value) }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.width(with(LocalDensity.current) { width.toDp() })) {
            OutputRow("none", OutputIcons.none, tr("None"), choice == VoiceOutput.None, tr("Never play speech")) { pick(VoiceOutput.None) }
            OutputRow("default", OutputIcons.default, tr("Default"), choice == VoiceOutput.Default, tr("Last device used for voice")) { pick(VoiceOutput.Default) }
            OutputRow("phone", ComposerIcons.Phone, tr("Phone"), choice == VoiceOutput.Phone) { pick(VoiceOutput.Phone) }
            OutputRow("watch", ComposerIcons.Watch, tr("Watch"), choice == VoiceOutput.Watch) { pick(VoiceOutput.Watch) }
            OutputRow("headset", OutputIcons.buds, tr("Earphones"), choice == VoiceOutput.Headset) { pick(VoiceOutput.Headset) }
            if (devices.isNotEmpty() || inactive.isNotEmpty() || choice is VoiceOutput.Device) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                Text(tr("Connected devices"), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                devices.forEachIndexed { index, endpoint ->
                    val value = VoiceOutput.Device(endpoint.outputKey())
                    val icon = if (!HeadsetClassifier.isPersonalOutput(endpoint) || policy.isSpeaker(value.key)) OutputIcons.speaker else OutputIcons.buds
                    OutputRow("device_$index", icon, outputTitle(value), activeSelection == endpoint) { pick(value) }
                }
                inactive.forEachIndexed { index, key ->
                    val value = VoiceOutput.Device(key)
                    OutputRow("device_${devices.size + index}", if (policy.isSpeaker(key)) OutputIcons.speaker else OutputIcons.buds, outputTitle(value), inactiveSelection == key,
                        tr("Connected · Audio is going to another Bluetooth device")) { pick(value) }
                }
                if (choice is VoiceOutput.Device && missing) {
                    OutputRow("device_${devices.size + inactive.size}", OutputIcons.buds, title, true, tr("Not connected")) { expanded = false }
                }
            }
        }
    }
    val rule = when {
        choice.explicit -> tr("Replies to typed messages and later replies also play here.")
        choice == VoiceOutput.Default -> tr("Nothing plays while your last message was typed.")
        else -> null
    }
    if (rule != null) Text(rule, Modifier.testTag("voice_output_rule"),
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    val effective = choice.effective(settings)
    val phoneOff = settings.phoneLiveEnabled && !effective.phoneLiveEnabled
    val watchOff = settings.watchLiveEnabled && !effective.watchLiveEnabled
    val note = when {
        phoneOff && watchOff -> tr("Phone and Watch send ordinary voice requests instead of Live.")
        phoneOff -> tr("Phone sends ordinary voice requests instead of Live.")
        watchOff -> tr("Watch sends ordinary voice requests instead of Live.")
        else -> null
    }
    if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    if (inactiveSelection != null) {
        Text(tr("Connected. Switch Android’s audio output to this device to hear speech."),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        if (switcherAvailable) TextButton(
            onClick = { switcherAvailable = platform.showOutputSwitcher() },
            modifier = Modifier.heightIn(min = 48.dp).testTag("voice_output_switch"),
        ) { Text(tr("Change output")) }
    }
    if (missing) Text(tr("Speech stays off until the device connects."), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
}
