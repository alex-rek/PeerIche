package com.arcticfoxapps.peeriche

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexesTest {
    @Test fun savingIndexesTurnsTheirSourceOn() {
        val options = AppOptions().withCustomIndexes(listOf("https://framatube.org", "https://framatube.org"))
        assertEquals("https://framatube.org", options.customIndexes)
        assertTrue("custom" in options.searchSources)
    }

    @Test fun removingTheLastIndexLeavesTheSourcesAlone() {
        val options = AppOptions().withCustomIndexes(listOf("https://framatube.org")).withCustomIndexes(emptyList())
        assertEquals("", options.customIndexes)
        assertTrue("custom" in options.searchSources)
    }

    @Test fun suggestedIndexesAreNormalizedAndWithinTheLimit() {
        assertEquals(SUGGESTED_SEARCH_INDEXES, SUGGESTED_SEARCH_INDEXES.map(::normalizeServer).distinct())
        assertTrue(SUGGESTED_SEARCH_INDEXES.size <= CUSTOM_INDEX_LIMIT)
    }
}
