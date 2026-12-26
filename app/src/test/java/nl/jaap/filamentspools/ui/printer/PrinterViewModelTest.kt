package nl.jaap.filamentspools.ui.printer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nl.jaap.filamentspools.api.ApiError
import nl.jaap.filamentspools.data.SyncState
import nl.jaap.filamentspools.data.session.Session
import nl.jaap.filamentspools.testutil.FakeSessionStore
import nl.jaap.filamentspools.testutil.FakeSpoolActions
import nl.jaap.filamentspools.testutil.FakeSyncer
import nl.jaap.filamentspools.testutil.MainDispatcherRule
import nl.jaap.filamentspools.testutil.inMemoryDb
import nl.jaap.filamentspools.testutil.product
import nl.jaap.filamentspools.testutil.spool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class PrinterViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val db = inMemoryDb()
    private val actions = FakeSpoolActions()
    private val syncer = FakeSyncer()
    private val session = FakeSessionStore(Session("http://h/api/v1/", "t", setOf("spools:read", "spools:write"), "Alex"))

    @Before
    fun seed() = runBlocking {
        db.productDao().upsert(
            listOf(
                product(1, "Jade White", color = "white"),
                product(2, "Bambu Green", color = "green"),
                product(3, "Lime Green", color = "green"),
            ),
        )
        // 1: on holder + boxed. 2: boxed only. 3: on holder only.
        db.spoolDao().upsert(
            listOf(spool("h1", 1, "on_spool"), spool("b1", 1, "boxed"), spool("b2", 2, "boxed"), spool("h3", 3, "on_spool")),
        )
    }

    @After
    fun close() = db.close()

    private fun vm() = PrinterViewModel(db.spoolDao(), actions, syncer, session)

    private suspend fun PrinterViewModel.awaitState(predicate: (PrinterUiState) -> Boolean) =
        withTimeout(5_000) { state.first(predicate) }

    private suspend fun PrinterViewModel.row(productId: Long) =
        awaitState { it.products.isNotEmpty() }.products.first { it.productId == productId }

    @Test
    fun oneRowPerProductWithCounts() = runBlocking {
        db.spoolDao().upsert(listOf(spool("b1b", 1, "boxed"), spool("gone", 2, "used_up")))
        val s = vm().awaitState { it.products.isNotEmpty() }
        assertEquals(
            listOf(Triple(1L, 2, 1), Triple(2L, 1, 0), Triple(3L, 0, 1)),
            s.products.map { Triple(it.productId, it.boxed, it.onSpool) },
        )
        assertEquals("Jade White", s.products.first().product?.articleName)
        assertTrue(s.canWrite)
    }

    @Test
    fun productWithoutSpoolsLeftIsHidden() = runBlocking {
        db.spoolDao().upsert(listOf(spool("h3", 3, "used_up")))
        assertEquals(listOf(1L, 2L), vm().awaitState { it.products.isNotEmpty() }.products.map { it.productId })
    }

    @Test
    fun rowsFollowProductCodeWithUnknownProductsLast() = runBlocking {
        db.productDao().upsert(listOf(product(4, "Black", number = "10000")))
        db.spoolDao().upsert(listOf(spool("x", 999), spool("b4", 4)))
        val s = vm().awaitState { it.products.isNotEmpty() }
        assertEquals(listOf(4L, 1L, 2L, 3L, 999L), s.products.map { it.productId })
        assertNull(s.products.last().product)
    }

    @Test
    fun opensTheLongestBoxedSpool() = runBlocking {
        // Edited last: an edit must not change which spool is opened.
        db.spoolDao().upsert(
            listOf(spool("b-old", 1, "boxed", createdAt = "2026-01-01T00:00:00+00:00", updatedAt = "2026-12-01T00:00:00+00:00")),
        )
        val vm = vm()
        vm.open(vm.row(1))
        assertEquals("Put on spool", withTimeout(5_000) { vm.messages.first() })
        assertEquals(listOf("open:b-old"), actions.calls)
    }

    @Test
    fun usesUpTheLongestOpenedSpool() = runBlocking {
        db.spoolDao().upsert(listOf(spool("h-old", 1, "on_spool", updatedAt = "2026-02-01T00:00:00+00:00")))
        val vm = vm()
        vm.useUp(vm.row(1))
        assertEquals("Marked used up", withTimeout(5_000) { vm.messages.first() })
        assertEquals(listOf("useUp:h-old"), actions.calls)
    }

    @Test
    fun nothingHappensWhenCountIsZero() = runBlocking {
        val vm = vm()
        vm.useUp(vm.row(2))
        vm.open(vm.row(3))
        vm.removeBoxed(vm.row(3))
        assertEquals(emptyList<String>(), actions.calls)
    }

    @Test
    fun plusAddsOneBoxedSpool() = runBlocking {
        val vm = vm()
        vm.addBoxed(vm.row(3))
        assertEquals(listOf<Any?>(3L, 1, false, false, null), actions.lastAdd)
    }

    @Test
    fun minusRemovesTheNewestBoxedSpool() = runBlocking {
        db.spoolDao().upsert(listOf(spool("b-new", 1, "boxed", createdAt = "2026-12-01T00:00:00+00:00")))
        val vm = vm()
        vm.removeBoxed(vm.row(1))
        assertEquals(listOf("remove:b-new:null"), actions.calls)
    }

    @Test
    fun failedAddEmitsMessage() = runBlocking {
        actions.addResult = Result.failure(ApiError.RateLimited(42))
        val vm = vm()
        vm.addBoxed(vm.row(1))
        assertEquals("Too many requests — try again in 42 s", withTimeout(5_000) { vm.messages.first() })
    }

    @Test
    fun countsFollowAnOpenedSpool() = runBlocking {
        val vm = vm()
        vm.row(1)
        db.spoolDao().upsert(listOf(spool("b1", 1, "on_spool")))
        assertEquals(2, vm.awaitState { it.products.first().boxed == 0 }.products.first().onSpool)
    }

    @Test
    fun queryFiltersProducts() = runBlocking {
        val vm = vm()
        vm.awaitState { it.products.size == 3 }
        vm.onQuery("green")
        assertEquals(listOf(2L, 3L), vm.awaitState { it.query == "green" && it.products.size == 2 }.products.map { it.productId })
        vm.onQuery("10101")
        assertEquals(listOf(1L), vm.awaitState { it.query == "10101" && it.products.size == 1 }.products.map { it.productId })
    }

    @Test
    fun productTakesOneWriteAtATime() = runBlocking {
        actions.gate = CompletableDeferred()
        val vm = vm()
        val row = vm.row(1)
        vm.open(row)
        vm.open(row)
        vm.addBoxed(row)
        assertEquals(listOf("open:b1"), actions.calls)
        vm.awaitState { 1L in it.busyProducts }
        actions.gate!!.complete(Unit)
        vm.awaitState { 1L !in it.busyProducts }
        assertEquals("Put on spool", withTimeout(5_000) { vm.messages.first() })
    }

    @Test
    fun readOnlyHidesActions() = runBlocking {
        session.updateAbilities(setOf("spools:read"))
        assertFalse(vm().awaitState { it.products.isNotEmpty() }.canWrite)
    }

    @Test
    fun networkErrorShowsOfflineBanner() = runBlocking {
        val at = Instant.parse("2026-11-07T10:00:00Z")
        session.lastSync.value = at
        syncer.state.value = SyncState(lastError = ApiError.Network(IOException("down")))
        assertEquals(at, vm().awaitState { it.offlineSince != null }.offlineSince)
    }

    @Test
    fun otherSyncErrorIsNotOffline() = runBlocking {
        session.lastSync.value = Instant.parse("2026-11-07T10:00:00Z")
        syncer.state.value = SyncState(lastError = ApiError.Http(500))
        val s = vm().awaitState { it.products.isNotEmpty() }
        assertNull(s.offlineSince)
        assertEquals("Server error (HTTP 500)", s.syncError)
    }

    @Test
    fun useUpFailureEmitsMessage() = runBlocking {
        actions.result = Result.failure(ApiError.RateLimited(42))
        val vm = vm()
        vm.useUp(vm.row(1))
        assertEquals("Too many requests — try again in 42 s", withTimeout(5_000) { vm.messages.first() })
    }

    @Test
    fun refreshSyncs() = runBlocking {
        vm().refresh()
        assertEquals(1, syncer.calls)
    }
}
