package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Rotating vault snapshots: strict names, daily cadence, bounded retention. */
class VaultSnapshotPolicyTest {

    private fun ts(hour: Int, minute: Int = 0): Long =
        Instant.parse("2026-12-15T%02d:%02d:00Z".format(hour, minute)).toEpochMilli()

    @Test
    fun `snapshot names are deterministic and parse back`() {
        val name = VaultSnapshotPolicy.snapshotName(ts(20, 15))
        assertEquals("feeder-snapshot-20261215-2015.zip", name)
        assertEquals(ts(20, 15), VaultSnapshotPolicy.timestampOf(name))
    }

    @Test
    fun `only strict feeder snapshot names are recognised`() {
        assertTrue(VaultSnapshotPolicy.isSnapshotName("feeder-snapshot-20261215-2015.zip"))
        assertFalse(VaultSnapshotPolicy.isSnapshotName("feeder-snapshot-2026-12-15.zip"))
        assertFalse(VaultSnapshotPolicy.isSnapshotName("feeder-snapshot-20261215-2015.zip.bak"))
        assertFalse(VaultSnapshotPolicy.isSnapshotName("my-holiday-photo.zip"))
        assertFalse(VaultSnapshotPolicy.isSnapshotName("../feeder-snapshot-20261215-2015.zip"))
        assertNull(VaultSnapshotPolicy.timestampOf("feeder-snapshot-20261399-9999.zip"))
    }

    @Test
    fun `snapshot is due when none exists or the newest is a day old`() {
        val now = ts(20)
        assertTrue(VaultSnapshotPolicy.shouldSnapshot(emptyList(), now))
        val recent = VaultSnapshotPolicy.snapshotName(now - 60_000)
        assertFalse(VaultSnapshotPolicy.shouldSnapshot(listOf(recent), now))
        val old = VaultSnapshotPolicy.snapshotName(now - VaultSnapshotPolicy.INTERVAL_MS)
        assertTrue(VaultSnapshotPolicy.shouldSnapshot(listOf(old), now))
        // Exactly one interval is due; foreign files never count.
        assertTrue(
            VaultSnapshotPolicy.shouldSnapshot(
                listOf(old, "manifest.json", "user_menu.json"),
                now,
            ),
        )
    }

    @Test
    fun `a snapshot from the future does not trigger writes forever`() {
        val future = VaultSnapshotPolicy.snapshotName(ts(20) + 60 * 60 * 1000)
        assertFalse(VaultSnapshotPolicy.shouldSnapshot(listOf(future), ts(20)))
    }

    @Test
    fun `prune keeps the newest snapshots and ignores foreign files`() {
        val names = (0..9).map {
            VaultSnapshotPolicy.snapshotName(ts(0) + it * 24L * 60 * 60 * 1000)
        } + listOf("manifest.json", "user_menu.json", "eat_archive-2026-01.json")
        val pruned = VaultSnapshotPolicy.prune(names, keep = 3)
        assertEquals(7, pruned.size)
        assertEquals(names.take(7), pruned)
        assertTrue(VaultSnapshotPolicy.prune(names, keep = 3).none { it in names.drop(7) })
        assertTrue(VaultSnapshotPolicy.prune(names, keep = 3).none { it in names.drop(10) })
    }

    @Test
    fun `prune is a no-op below the limit and tolerates keep zero`() {
        val names = listOf(VaultSnapshotPolicy.snapshotName(ts(1)))
        assertTrue(VaultSnapshotPolicy.prune(names, keep = 7).isEmpty())
        assertEquals(names, VaultSnapshotPolicy.prune(names, keep = 0))
        assertTrue(VaultSnapshotPolicy.prune(emptyList(), keep = 7).isEmpty())
    }
}
