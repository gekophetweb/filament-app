package nl.jaap.filamentspools.ui.printer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.jaap.filamentspools.ui.common.Swatch
import nl.jaap.filamentspools.ui.common.formatLocal

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrinterScreen(onOpenProduct: (Long) -> Unit, vm: PrinterViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var confirmUseUp by remember { mutableStateOf<PrinterProduct?>(null) }
    var confirmRemove by remember { mutableStateOf<PrinterProduct?>(null) }

    LaunchedEffect(vm) { vm.messages.collect { snackbar.showSnackbar(it) } }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = vm::refresh, modifier = Modifier.padding(padding)) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    OutlinedTextField(
                        value = state.query,
                        onValueChange = vm::onQuery,
                        placeholder = { Text("Search name, number or color") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (state.query.isNotEmpty()) {
                                IconButton(onClick = { vm.onQuery("") }) { Icon(Icons.Filled.Clear, contentDescription = "Clear search") }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                state.offlineSince?.let { at ->
                    item { Banner("Offline — last synced " + formatLocal(at, "HH:mm")) }
                }
                val notSynced = state.offlineSince == null && state.neverSynced && !state.refreshing &&
                    state.syncError == null && state.products.isEmpty()
                if (notSynced) item { Banner("Not synced yet — pull down to refresh") }
                state.syncError?.let { item { Banner("Sync failed: $it") } }

                if (state.products.isEmpty() && !notSynced) {
                    item {
                        Text(
                            if (state.query.isBlank()) "No spools" else "No spools match your search",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(state.products, key = { it.productId }) { row ->
                    ProductCard(
                        row,
                        canWrite = state.canWrite,
                        busy = row.productId in state.busyProducts,
                        onClick = { onOpenProduct(row.productId) },
                        onOpen = { vm.open(row) },
                        onUseUp = { confirmUseUp = row },
                        onAddBoxed = { vm.addBoxed(row) },
                        onRemoveBoxed = { confirmRemove = row },
                    )
                }
            }
        }
    }

    confirmUseUp?.let { row ->
        AlertDialog(
            onDismissRequest = { confirmUseUp = null },
            title = { Text("Mark used up?") },
            text = { Text("One spool of ${row.name} will count as used in the usage graphs.") },
            confirmButton = { TextButton(onClick = { vm.useUp(row); confirmUseUp = null }) { Text("Used up") } },
            dismissButton = { TextButton(onClick = { confirmUseUp = null }) { Text("Cancel") } },
        )
    }

    confirmRemove?.let { row ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text("Remove a boxed spool?") },
            text = { Text("Removes the last added boxed spool of ${row.name}. Use this for mistakes or spools sold/given away — it is not counted as used.") },
            confirmButton = { TextButton(onClick = { vm.removeBoxed(row); confirmRemove = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("Cancel") } },
        )
    }
}

private val PrinterProduct.name: String get() = product?.articleName ?: "Unknown product"

@Composable
private fun Banner(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Text(text, Modifier.padding(12.dp).fillMaxWidth(), color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
private fun ProductCard(
    row: PrinterProduct,
    canWrite: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    onOpen: () -> Unit,
    onUseUp: () -> Unit,
    onAddBoxed: () -> Unit,
    onRemoveBoxed: () -> Unit,
) {
    val p = row.product
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Swatch(p?.colorHex, p?.colorHex2)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOfNotNull(p?.line, p?.articleNumber).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Boxed", style = MaterialTheme.typography.bodyMedium)
                if (canWrite) {
                    IconButton(onClick = onRemoveBoxed, enabled = !busy && row.boxed > 0) {
                        Icon(Icons.Filled.Remove, contentDescription = "Remove a boxed spool")
                    }
                } else {
                    Spacer(Modifier.width(8.dp))
                }
                Text("${row.boxed}", style = MaterialTheme.typography.titleMedium)
                if (canWrite) {
                    IconButton(onClick = onAddBoxed, enabled = !busy) {
                        Icon(Icons.Filled.Add, contentDescription = "Add a boxed spool")
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("On spool", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(8.dp))
                Text("${row.onSpool}", style = MaterialTheme.typography.titleMedium)
            }
            if (canWrite) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    OutlinedButton(onClick = onUseUp, enabled = !busy && row.onSpool > 0) { Text("Used up") }
                    Button(onClick = onOpen, enabled = !busy && row.boxed > 0) { Text("Open") }
                }
            }
        }
    }
}
