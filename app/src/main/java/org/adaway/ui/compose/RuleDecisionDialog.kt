package org.adaway.ui.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.adaway.R
import org.adaway.model.traffic.RuleSnapshotRepository

internal data class RuleDecisionInspection(
    val host: String,
    val generation: Long?,
    val a: RuleSnapshotRepository.Resolution,
    val aaaa: RuleSnapshotRepository.Resolution,
    val sourceLabel: String?,
    val hosts: List<String>?,
)

@Composable
internal fun RuleDecisionDialog(viewModel: StatsViewModel, initialHost: String, onDismiss: () -> Unit) {
    var host by remember { mutableStateOf(initialHost) }
    var result by remember { mutableStateOf<RuleDecisionInspection?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var nativeState by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var nativeChecked by remember { mutableStateOf(false) }
    var resolved by remember { mutableStateOf<List<String>?>(null) }
    var resolveFailed by remember { mutableStateOf(false) }
    var resolving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compose_rule_inspect_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.compose_rule_inspect_limit))
                OutlinedTextField(
                    value = host, onValueChange = { host = it; result = null; error = false; resolved = null; resolveFailed = false },
                    enabled = !busy && !resolving, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.compose_rule_inspect_host)) },
                )
                if (busy) Text(stringResource(R.string.compose_rules_loading))
                if (error) Text(stringResource(R.string.compose_rule_inspect_error), color = MaterialTheme.colorScheme.error)
                result?.let { hit ->
                    Text(hit.host, style = MaterialTheme.typography.titleMedium)
                    Text(hit.generation?.let { stringResource(R.string.compose_rule_inspect_generation, it) }
                        ?: stringResource(R.string.compose_rule_inspect_preview))
                    Text("A: ${hit.a.decision.action.name} / ${hit.a.decision.reason.name}")
                    hit.a.address?.let { Text("IPv4: $it") }
                    Text("AAAA: ${hit.aaaa.decision.action.name} / ${hit.aaaa.decision.reason.name}")
                    hit.aaaa.address?.let { Text("IPv6: $it") }
                    Text(stringResource(R.string.compose_rule_inspect_hosts), style = MaterialTheme.typography.titleSmall)
                    Text(hit.hosts?.let { if (it.isEmpty()) stringResource(R.string.compose_rule_inspect_hosts_none) else it.joinToString("\n") }
                        ?: stringResource(R.string.compose_rule_inspect_unavailable))
                    TextButton(enabled = !resolving && !busy, onClick = {
                        resolving = true; resolveFailed = false; resolved = null
                        scope.launch {
                            try { resolved = viewModel.inspectSystemResolution(hit.host) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { resolveFailed = true }
                            finally { resolving = false }
                        }
                    }) { Text(stringResource(R.string.compose_rule_inspect_resolve)) }
                    if (resolving) Text(stringResource(R.string.compose_rules_loading))
                    if (resolveFailed) Text(stringResource(R.string.compose_rule_inspect_unavailable))
                    resolved?.let { Text(it.joinToString("\n")) }
                    Text(stringResource(R.string.compose_rule_inspect_native), style = MaterialTheme.typography.titleSmall)
                    if (!nativeChecked) Text(stringResource(R.string.compose_rules_loading))
                    else nativeState?.let { state ->
                        if (state.has("block_generation") && state.has("allow_generation")) {
                            val blockGen = state.optLong("block_generation")
                            val allowGen = state.optLong("allow_generation")
                            Text(stringResource(R.string.compose_rule_inspect_native_block, blockGen,
                                if (blockGen == 0L || !state.optBoolean("proxy_filter")) stringResource(R.string.compose_rule_inspect_unavailable)
                                else state.optBoolean("block_match").toString()))
                            Text(stringResource(R.string.compose_rule_inspect_native_allow, allowGen,
                                if (allowGen == 0L) stringResource(R.string.compose_rule_inspect_unavailable)
                                else state.optBoolean("allow_match").toString()))
                            if (allowGen > 0 && !state.optBoolean("allow_last_update_valid"))
                                Text(stringResource(R.string.compose_rule_inspect_native_stale), color = MaterialTheme.colorScheme.error)
                        } else Text(stringResource(R.string.compose_rule_inspect_unavailable))
                    } ?: Text(stringResource(R.string.compose_rule_inspect_unavailable))
                    val rule = hit.a.rule
                    if (rule == null) {
                        Text(stringResource(R.string.compose_rule_inspect_no_match))
                    } else {
                        Text(stringResource(R.string.compose_rule_inspect_match, rule.domain, rule.scope.name))
                        val label = if (rule.user()) stringResource(R.string.compose_rules_personal)
                            else hit.sourceLabel.orEmpty()
                        Text(stringResource(R.string.compose_rule_inspect_source, rule.sourceId, label))
                        Text(stringResource(R.string.compose_rule_inspect_order, rule.order))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && !resolving && host.isNotBlank(), onClick = {
                val query = host
                busy = true; error = false; result = null; resolved = null; resolveFailed = false
                scope.launch {
                    nativeChecked = false; nativeState = null
                    try {
                        val hit = viewModel.inspectRuleDecision(query)
                        result = hit
                        try { nativeState = viewModel.inspectNativeRules(hit.host) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { nativeState = null }
                        finally { nativeChecked = true }
                    }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = true }
                    finally { busy = false }
                }
            }) { Text(stringResource(R.string.compose_rule_inspect_run)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
