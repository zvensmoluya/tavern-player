package io.github.zvensmoluya.tavernplayer.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.tavernplayer.ui.ScrollableBottomSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

private enum class ColorField(val label: String, val swatches: List<String>) {
    PAPER("底色", listOf("#403A37", "#F4ECD8", "#FAF6EF", "#DFE9E1", "#253334")),
    INK("正文", listOf("#DDD2C4", "#5B4636", "#302A29", "#32463B", "#E1E8E5")),
    ACCENT("强调色", listOf("#D8ADAC", "#803F50", "#844D38", "#356653", "#A7C9B1")),
}

private val hexPattern = Regex("#?[0-9a-fA-F]{6}")
private fun String.parseRgb(): Color? = trim().takeIf(hexPattern::matches)?.let {
    Color(0xff000000.toInt() or it.removePrefix("#").toInt(16))
}

@Composable
internal fun ReadingThemeSheet(current: ReadingAppearance, onSave: suspend (ReadingAppearance) -> Unit, onDismiss: () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    var selected by rememberSaveable { mutableStateOf(current.theme) }
    val start = current.scheme(systemDark)
    val initial = current.custom ?: ReadingColors(start.background, start.onBackground, start.primary)
    var paper by rememberSaveable { mutableStateOf(initial.paper.hexRgb()) }
    var ink by rememberSaveable { mutableStateOf(initial.ink.hexRgb()) }
    var accent by rememberSaveable { mutableStateOf(initial.accent.hexRgb()) }
    var hasCustom by rememberSaveable { mutableStateOf(current.custom != null) }
    var field by rememberSaveable { mutableStateOf(ColorField.PAPER) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val custom = ReadingColors(paper.parseRgb() ?: initial.paper, ink.parseRgb() ?: initial.ink, accent.parseRgb() ?: initial.accent)
    val appearance = ReadingAppearance(selected, if (selected == ReadingTheme.CUSTOM) custom else current.custom)
    val scheme = remember(appearance, systemDark) { appearance.scheme(systemDark) }
    val inputs = mapOf(ColorField.PAPER to paper, ColorField.INK to ink, ColorField.ACCENT to accent)
    val invalid = inputs.filterValues { it.parseRgb() == null }.keys
    fun update(value: String) {
        when (field) {
            ColorField.PAPER -> paper = value
            ColorField.INK -> ink = value
            ColorField.ACCENT -> accent = value
        }
    }

    ScrollableBottomSheet(onDismissRequest = { if (!saving) onDismiss() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding()
            .padding(start = 22.dp, end = 22.dp, bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("主题配色", style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ReadingTheme.entries.forEach { theme ->
                    FilterChip(selected = selected == theme, enabled = !saving, onClick = {
                        if (theme == ReadingTheme.CUSTOM && !hasCustom) {
                            paper = scheme.background.hexRgb()
                            ink = scheme.onBackground.hexRgb()
                            accent = scheme.primary.hexRgb()
                            hasCustom = true
                        }
                        selected = theme
                    }, label = { Text(theme.title) })
                }
            }
            Column(Modifier.fillMaxWidth().background(scheme.background, RoundedCornerShape(16.dp))
                .border(1.dp, scheme.outlineVariant, RoundedCornerShape(16.dp)).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("守灯人", color = scheme.primary, style = MaterialTheme.typography.labelLarge)
                Text("“雨已经停了。你还要等谁？”", color = scheme.onBackground, fontFamily = FontFamily.Serif)
                Text("“等一个捎信的人。”", Modifier.align(Alignment.End)
                    .background(scheme.surfaceContainerHigh, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
                    color = scheme.onBackground, fontFamily = FontFamily.Serif)
            }
            if (selected == ReadingTheme.CUSTOM) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ColorField.entries.forEach { option ->
                        FilterChip(selected = field == option, enabled = !saving, onClick = { field = option },
                            label = { Text(option.label) })
                    }
                }
                OutlinedTextField(value = inputs.getValue(field), onValueChange = ::update, singleLine = true, enabled = !saving,
                    isError = field in invalid, label = { Text("${field.label}（HEX）") }, placeholder = { Text("#RRGGBB") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth().testTag("themeHex"))
                Row(Modifier.selectableGroup()) {
                    field.swatches.forEach { hex ->
                        val color = requireNotNull(hex.parseRgb())
                        val checked = color == inputs.getValue(field).parseRgb()
                        Box(Modifier.size(46.dp).selectable(checked, enabled = !saving, role = Role.RadioButton, onClick = { update(hex) })
                            .semantics { contentDescription = "${field.label} $hex" }, contentAlignment = Alignment.Center) {
                            val outline = if (checked) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape).padding(4.dp) else Modifier.padding(4.dp)
                            Spacer(Modifier.size(34.dp).then(outline).background(color, CircleShape)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape))
                        }
                    }
                }
                if (invalid.isNotEmpty()) {
                    Text(invalid.joinToString("、") { it.label } + "需要六位十六进制色值，例如 #403A37。",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                } else {
                    val body = contrastRatio(custom.paper, custom.ink)
                    val byline = contrastRatio(custom.paper, custom.accent)
                    val hint = if (minOf(body, byline) < 4.5f) "。小字对比度偏低。" else ""
                    Text(String.format(Locale.ROOT, "正文 %.2f∶1　强调色 %.2f∶1%s", body, byline, hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = {
                saving = true
                scope.launch {
                    try {
                        onSave(appearance)
                        onDismiss()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        error = "配色保存失败，请重试。"
                    } finally {
                        saving = false
                    }
                }
            }, enabled = !saving && (selected != ReadingTheme.CUSTOM || invalid.isEmpty()),
                modifier = Modifier.align(Alignment.End).testTag("applyTheme")) { Text("应用配色") }
        }
    }
}
