package nl.jaap.filamentspools.ui.printer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.jaap.filamentspools.api.ApiError
import nl.jaap.filamentspools.data.SpoolActions
import nl.jaap.filamentspools.data.Syncer
import nl.jaap.filamentspools.data.db.ProductEntity
import nl.jaap.filamentspools.data.db.SpoolDao
import nl.jaap.filamentspools.data.db.SpoolEntity
import nl.jaap.filamentspools.data.db.SpoolStatus
import nl.jaap.filamentspools.data.db.SpoolWithProduct
import nl.jaap.filamentspools.data.session.ABILITY_WRITE
import nl.jaap.filamentspools.data.session.SessionStore
import nl.jaap.filamentspools.ui.common.Messages
import java.time.Instant
import javax.inject.Inject

/** One product on the Printer screen, with your spools of it that are not used up. */
data class PrinterProduct(
    val productId: Long,
    /** Null when the product is not in the cached catalog. */
    val product: ProductEntity?,
    private val spools: List<SpoolEntity>,
) {
    private val boxedSpools = spools.filter { it.status == SpoolStatus.BOXED }
    private val onSpoolSpools = spools.filter { it.status == SpoolStatus.ON_SPOOL }

    val boxed: Int get() = boxedSpools.size
    val onSpool: Int get() = onSpoolSpools.size

    /** Boxed the longest. */
    val nextToOpen: String? get() = boxedSpools.minByOrNull { it.createdAt }?.uuid

    /** Added last, so minus undoes plus. */
    val nextToRemove: String? get() = boxedSpools.maxByOrNull { it.createdAt }?.uuid

    /** On spool the longest; the last change stands in for the opening time, which is not cached. */
    val nextToUseUp: String? get() = onSpoolSpools.minByOrNull { it.updatedAt }?.uuid
}

data class PrinterUiState(
    val query: String = "",
    val products: List<PrinterProduct> = emptyList(),
    val canWrite: Boolean = false,
    val busyProducts: Set<Long> = emptySet(),
    val offlineSince: Instant? = null,
    val syncError: String? = null,
    val refreshing: Boolean = false,
    val neverSynced: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PrinterViewModel @Inject constructor(
    spoolDao: SpoolDao,
    private val actions: SpoolActions,
    private val syncer: Syncer,
    private val session: SessionStore,
) : ViewModel() {

    private val query = MutableStateFlow("")
    private val busy = MutableStateFlow<Set<Long>>(emptySet())
    private val _messages = Channel<String>(Channel.BUFFERED)

    /** One-off snackbar texts. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    private val products: Flow<List<PrinterProduct>> =
        query.flatMapLatest { spoolDao.observeInStock(it) }.map(::groupByProduct)

    val state: StateFlow<PrinterUiState> =
        combine(query, products, busy, session.current, combine(syncer.state, session.lastSync, ::Pair)) { q, p, b, current, (sync, lastSync) ->
            val error = sync.lastError
            PrinterUiState(
                query = q,
                products = p,
                canWrite = current != null && ABILITY_WRITE in current.abilities,
                busyProducts = b,
                offlineSince = if (error is ApiError.Network) lastSync else null,
                syncError = if (error != null && error !is ApiError.Network) Messages.text(error, current?.baseUrl) else null,
                refreshing = sync.running,
                neverSynced = lastSync == null,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, PrinterUiState())

    fun onQuery(value: String) = query.update { value }

    fun refresh() {
        viewModelScope.launch { syncer.sync() }
    }

    fun open(row: PrinterProduct) {
        val uuid = row.nextToOpen ?: return
        act(row.productId, "Put on spool") { actions.open(uuid) }
    }

    /** Called after the screen's confirm dialog. */
    fun useUp(row: PrinterProduct) {
        val uuid = row.nextToUseUp ?: return
        act(row.productId, "Marked used up") { actions.useUp(uuid) }
    }

    fun addBoxed(row: PrinterProduct) = act(row.productId) {
        actions.add(row.productId, amount = 1, onSpool = false, isRefill = false, purchasedAt = null)
    }

    /** Called after the screen's confirm dialog. */
    fun removeBoxed(row: PrinterProduct) {
        val uuid = row.nextToRemove ?: return
        act(row.productId) { actions.remove(uuid, note = null) }
    }

    /** One write per product at a time. Without a [success] text the changed count is the feedback. */
    private fun act(productId: Long, success: String? = null, call: suspend () -> Result<*>) {
        if (productId in busy.value) return
        busy.update { it + productId }
        viewModelScope.launch {
            val result = call()
            busy.update { it - productId }
            result.fold({ success }, { Messages.text(it, session.current.value?.baseUrl) })?.let { _messages.send(it) }
        }
    }
}

/** Keeps the order of [rows], which are sorted by product code. */
private fun groupByProduct(rows: List<SpoolWithProduct>): List<PrinterProduct> =
    rows.groupBy { it.spool.productId }
        .map { (id, spools) -> PrinterProduct(id, spools.first().product, spools.map { it.spool }) }
