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
)

@Composable
internal fun RuleDecisionDialog(viewModel: StatsViewModel, initialHost: String, onDismiss: () -> Unit) {
    var host by remember { mutableStateOf(initialHost) }
    var result by remember { mutableStateOf<RuleDecisionInspection?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compose_rule_inspect_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.compose_rule_inspect_limit))
                OutlinedTextField(
                    value = host, onValueChange = { host = it; result = null; error = false },
                    enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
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
            TextButton(enabled = !busy && host.isNotBlank(), onClick = {
                val query = host
                busy = true; error = false; result = null
                scope.launch {
                    try { result = viewModel.inspectRuleDecision(query) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = true }
                    finally { busy = false }
                }
            }) { Text(stringResource(R.string.compose_rule_inspect_run)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
