package io.github.zvensmoluya.tavernplayer.connections

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.rotate
import io.github.zvensmoluya.tavernplayer.ui.PlayerIcon
import io.github.zvensmoluya.tavernplayer.ui.PlayerSymbol
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import io.github.zvensmoluya.modelgateway.OpenRouterEndpoint
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import io.github.zvensmoluya.modelgateway.OpenRouterKeyUsage
import kotlinx.coroutines.CancellationException
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun OpenRouterWebsiteLink(label: String, url: String) {
    val uriHandler = LocalUriHandler.current
    var failed by remember { mutableStateOf(false) }
    TextButton(onClick = {
        try {
            uriHandler.openUri(url)
            failed = false
        } catch (_: IllegalArgumentException) {
            failed = true
        }
    }, modifier = Modifier.padding(horizontal = 16.dp)) { Text(label) }
    if (failed) Text("无法打开浏览器", Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun OpenRouterUsagePage(
    connection: StoredConnection,
    load: suspend (String) -> OpenRouterKeyUsage,
    modifier: Modifier,
) {
    var refresh by remember { mutableIntStateOf(0) }
    var usage by remember(connection.credentialRef, refresh) { mutableStateOf<OpenRouterKeyUsage?>(null) }
    var error by remember(connection.credentialRef, refresh) { mutableStateOf<String?>(null) }
    LaunchedEffect(connection.id, connection.credentialRef, refresh) {
        try {
            usage = load(connection.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.userMessage()
        }
    }
    val currency = remember {
        NumberFormat.getCurrencyInstance(Locale.US).apply { maximumFractionDigits = 6 }
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("此 Key 本月用量", style = MaterialTheme.typography.titleMedium)
            val current = usage
            when {
                current != null -> {
                    Text(currency.format(current.monthlyUsd), style = MaterialTheme.typography.headlineMedium)
                    Text(current.remainingUsd?.let { "此 Key 剩余额度  ${currency.format(it)}" } ?: "此 Key 未设额度上限")
                }
                error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                else -> Text("正在查询…")
            }
        }
        TextButton(onClick = { refresh++ }, enabled = usage != null || error != null,
            modifier = Modifier.padding(horizontal = 16.dp)) { Text("刷新用量") }
        HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        OpenRouterWebsiteLink("在 OpenRouter 查看账户余额", "https://openrouter.ai/settings/credits")
    }
}

@Composable
internal fun OpenRouterProvidersPage(connection: StoredConnection, actions: ConnectionScreenActions, modifier: Modifier) {
    val model = connection.selectedModel
    val current = connection.openRouterEndpoints[model]
    var refresh by remember { mutableIntStateOf(0) }
    var providers by remember(model, refresh) { mutableStateOf<List<OpenRouterEndpoint>?>(null) }
    var error by remember(model, refresh) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(connection.id, model, connection.credentialRef, refresh) {
        try {
            providers = actions.loadProviders(connection)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.userMessage()
        }
    }
    fun choose(endpoint: OpenRouterEndpoint?) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                actions.selectProvider(connection, endpoint)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.userMessage()
            } finally {
                saving = false
            }
        }
    }
    val groups = remember(providers) { providers.orEmpty().groupBy { it.tag.substringBefore('/') } }
    var expanded by rememberSaveable(connection.id, model) { mutableStateOf(current?.tag?.substringBefore('/')) }
    var search by rememberSaveable(connection.id, model) { mutableStateOf("") }
    val searchable = groups.size >= 8
    val visibleGroups = if (searchable && search.isNotBlank()) groups.filter { (id, options) ->
        id.contains(search.trim(), ignoreCase = true) || options.first().name.contains(search.trim(), ignoreCase = true)
    } else groups
    LazyColumn(modifier, contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)) {
        item {
            Text(model, style = MaterialTheme.typography.titleMedium)
            if (searchable) OutlinedTextField(
                value = search, onValueChange = { search = it }, singleLine = true,
                label = { Text("搜索服务商") }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
            ProviderChoice("未指定", "使用 OpenRouter 账户设置", current == null, !saving) { choose(null) }
            if (current != null && providers.orEmpty().none { it.tag == current.tag }) {
                ProviderChoice(current.name, current.tag, true, false) {}
            }
        }
        visibleGroups.forEach { (id, options) ->
            val first = options.first()
            item(key = "group:$id") {
                if (options.size == 1) {
                    ProviderChoice(first.name, listOfNotNull(first.optionLabel(), first.priceLabel()).joinToString("\n"),
                        current?.tag == first.tag, !saving) { choose(first) }
                } else {
                    val selected = options.find { it.tag == current?.tag }
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = if (expanded == id) "收起" else "展开") {
                        expanded = if (expanded == id) null else id
                    }.heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(first.name, style = MaterialTheme.typography.bodyLarge)
                            Text(selected?.let { "已选 · ${it.optionLabel()}" } ?: "${options.size} 个选项",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        PlayerIcon(PlayerSymbol.CHEVRON, modifier = Modifier.size(18.dp).rotate(if (expanded == id) -90f else 90f))
                    }
                }
            }
            if (options.size > 1 && expanded == id) {
                items(options.sortedWith(compareBy({ it.tierOrder() }, { it.tag })), key = { "endpoint:${it.tag}" }) { endpoint ->
                    Column(Modifier.padding(start = 16.dp)) {
                        ProviderChoice(endpoint.optionLabel(), endpoint.priceLabel().orEmpty(), current?.tag == endpoint.tag, !saving) {
                            choose(endpoint)
                        }
                    }
                }
            }
        }
        item {
            if (error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            else if (providers == null) Text("正在获取服务商…")
            else if (providers.isNullOrEmpty()) Text("该模型没有列出可指定的服务商")
            else if (visibleGroups.isEmpty()) Text("没有匹配的服务商")
            if (providers != null || error != null) TextButton(onClick = { refresh++ }, enabled = !saving) { Text("刷新服务商列表") }
        }
    }
}

@Composable
private fun ProviderChoice(title: String, subtitle: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton, onClick = onClick).heightIn(min = 64.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun OpenRouterEndpoint.tierOrder(): Int = when (serviceTier) {
    null, "default", "standard" -> 0
    "flex" -> 1
    "priority", "fast" -> 2
    else -> 3
}

internal fun OpenRouterEndpoint.optionLabel(): String {
    val suffix = tag.substringAfter('/', "")
    val last = suffix.substringAfterLast('/')
    val tier = serviceTier ?: last.takeIf { it in setOf("flex", "priority", "fast", "ultrafast") }
    val label = when (tier) {
        null, "default", "standard" -> "标准"
        "flex" -> "弹性 · Flex"
        "priority", "fast" -> "优先 · Priority"
        "ultrafast" -> "极速 · Ultrafast"
        else -> tier
    }
    val variant = if (last == tier) suffix.substringBeforeLast('/', "") else suffix
    return if (variant.isEmpty()) label else "$label · ${if (variant == "global") "全球" else variant}"
}

private fun OpenRouterEndpoint.priceLabel(): String? = priceLabel(promptUsdPerMillion, completionUsdPerMillion)

private fun priceLabel(prompt: String?, completion: String?): String? {
    val prices = listOfNotNull(prompt?.let { "输入 $$it" }, completion?.let { "输出 $$it" })
    return prices.takeIf { it.isNotEmpty() }?.joinToString(" · ", postfix = " / 百万 tokens")
}

@Composable
internal fun OpenRouterModelSummary(model: StoredModel) {
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    model.inputTokenLimit?.let { Text("上下文 ${String.format(Locale.US, "%,d", it)} tokens", style = style, color = color) }
    priceLabel(model.promptUsdPerMillion, model.completionUsdPerMillion)?.let { Text(it, style = style, color = color) }
}
