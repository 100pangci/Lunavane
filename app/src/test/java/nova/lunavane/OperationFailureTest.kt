package nova.lunavane

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationFailureTest {
    @Test
    fun idKindAndMessageAdvanceTogether() {
        val failed = TunnelUiState().withOperationFailure(
            requestId = 7L,
            kind = "SYNC",
            message = "The configuration could not be installed",
        )

        assertEquals(7L, failed.operationFailureRequestId)
        assertEquals("SYNC", failed.operationFailureKind)
        assertEquals("The configuration could not be installed", failed.operationFailureMessage)
        // A failed SYNC is not a connection error.
        assertNull(failed.lastError)
    }

    @Test
    fun aLateFailureFromAnOlderRequestIsIgnoredEntirely() {
        val newest = TunnelUiState().withOperationFailure(9L, "CONNECT", "Newer failure")

        val stale = newest.withOperationFailure(4L, "SYNC", "Older failure")

        assertEquals(9L, stale.operationFailureRequestId)
        assertEquals("CONNECT", stale.operationFailureKind)
        assertEquals("Newer failure", stale.operationFailureMessage)
        assertEquals("Newer failure", stale.lastError)
    }

    @Test
    fun theSameRequestMayUpdateItsMessage() {
        val first = TunnelUiState().withOperationFailure(5L, "CONNECT", "Initial failure")
        val updated = first.withOperationFailure(5L, "CONNECT", "Final failure")

        assertEquals(5L, updated.operationFailureRequestId)
        assertEquals("Final failure", updated.operationFailureMessage)
    }

    @Test
    fun resultsWithoutACallerVisibleRequestAreNotRecorded() {
        val state = TunnelUiState().withOperationFailure(0L, "CONNECT", "automation only")
        assertNull(state.operationFailureKind)
        assertEquals(0L, state.operationFailureRequestId)
    }

    @Test
    fun onlyTheExactRequestAndKindMatches() {
        val state = TunnelUiState().withOperationFailure(8L, "SYNC", "failed")

        assertTrue(state.operationFailureMatches(8L, "SYNC"))
        assertFalse(state.operationFailureMatches(7L, "SYNC"))
        assertFalse(state.operationFailureMatches(9L, "SYNC"))
        assertFalse(state.operationFailureMatches(8L, "CONNECT"))
        assertFalse(state.operationFailureMatches(0L, "SYNC"))
    }

    @Test
    fun aNewerRequestIsNeverFinishedByAnOlderFailure() {
        // The UI compares the pending action's id with the recorded terminal result.
        val state = TunnelUiState().withOperationFailure(6L, "SYNC", "request 6 failed")

        // A pending request 7 must survive the late result for request 6, and a
        // pending request 6 is the only one that may consume it.
        assertFalse(state.operationFailureMatches(7L, "SYNC"))
        assertTrue(state.operationFailureMatches(6L, "SYNC"))
    }
}