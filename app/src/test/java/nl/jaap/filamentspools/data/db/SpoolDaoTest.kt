package nl.jaap.filamentspools.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nl.jaap.filamentspools.testutil.inMemoryDb
import nl.jaap.filamentspools.testutil.product
import nl.jaap.filamentspools.testutil.spool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SpoolDaoTest {
    private val db = inMemoryDb()
    private val spools = db.spoolDao()
    private val products = db.productDao()

    @After
    fun close() = db.close()

    @Test
    fun observeInStockFiltersAndSearches() = runTest {
        products.upsert(listOf(product(1, "Jade White", color = "white"), product(2, "Bambu Green", color = "green")))
        spools.upsert(
            listOf(
                spool("a", 1, "boxed"), spool("b", 2, "boxed"), spool("c", 1, "on_spool"),
                spool("d", 1, "used_up"), spool("e", 2, "archived"),
            ),
        )

        assertEquals(setOf("a", "b", "c"), spools.observeInStock("").first().map { it.spool.uuid }.toSet())
        assertEquals(setOf("a", "c"), spools.observeInStock(" jade ").first().map { it.spool.uuid }.toSet())
        assertEquals(listOf("b"), spools.observeInStock("GREEN").first().map { it.spool.uuid })
    }

    @Test
    fun sortedByProductCode() = runTest {
        products.upsert(listOf(product(1, number = "13912"), product(2, number = "10100"), product(3, number = "11500")))
        spools.upsert(
            listOf(
                spool("c", 1, updatedAt = "2026-11-03T00:00:00+00:00"),
                spool("a", 2, updatedAt = "2026-10-01T00:00:00+00:00"),
                spool("b", 3, updatedAt = "2026-11-05T00:00:00+00:00"),
                spool("unknown", 999),
            ),
        )
        assertEquals(listOf("a", "b", "c", "unknown"), spools.observeInStock("").first().map { it.spool.uuid })
    }

    @Test
    fun spoolWithUnknownProductIsStored() = runTest {
        spools.upsert(listOf(spool("x", 999)))
        val row = spools.observe("x").first()!!
        assertEquals("x", row.spool.uuid)
        assertNull(row.product)
    }

    @Test
    fun replaceAllDropsMissing() = runTest {
        spools.upsert(listOf(spool("a", 1), spool("b", 1)))
        spools.replaceAll(listOf(spool("b", 1, status = "on_spool")))
        assertNull(spools.observe("a").first())
        assertEquals("on_spool", spools.observe("b").first()!!.spool.status)
    }

    @Test
    fun deleteByUuids() = runTest {
        spools.upsert(listOf(spool("a", 1), spool("b", 1)))
        spools.deleteByUuids(listOf("a"))
        assertNull(spools.observe("a").first())
        assertEquals(1, spools.observeForProduct(1).first().size)
    }
}
