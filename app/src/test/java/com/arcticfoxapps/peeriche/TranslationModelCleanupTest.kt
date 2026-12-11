package com.arcticfoxapps.peeriche

import org.junit.Assert.*
import org.junit.Test

class TranslationModelCleanupTest {
    private val now = MODEL_IDLE_GUARD * 4
    @Test fun preservesPinnedTargetAndActiveModelsOutsideTheLimit() {
        val languages = setOf("en", "ru", "uk", "fr", "de", "es", "it")
        assertEquals(setOf("fr", "de"), modelsToRemove(languages, setOf("en", "ru", "uk"),
            mapOf("fr" to 1L, "de" to 2L, "es" to 3L, "it" to 4L), 2, now))
    }
    @Test fun protectsRecentlyUsedEvenWhenOverLimit() {
        assertEquals(emptySet<String>(), modelsToRemove(setOf("de", "fr"), emptySet(),
            mapOf("de" to now, "fr" to now - 1000), 1, now))
    }
    @Test fun newestUseWinsOverDownloadOrder() {
        assertEquals(setOf("de"), modelsToRemove(setOf("de", "fr", "es"), emptySet(),
            mapOf("de" to 1L, "fr" to 3L, "es" to 2L), 2, now))
    }
    @Test fun doesNotDeleteUnknownLegacyModelsImmediately() {
        assertEquals(emptySet<String>(), modelsToRemove(setOf("de", "fr"), emptySet(), emptyMap(), 1, now))
    }
    @Test fun disabledByDefaultAndOldSettingsStayDisabled() {
        assertFalse(AppOptions().modelAutoCleanup)
        val restored = restoredAppOptions("{\"translateTo\":\"uk\"}")
        assertFalse(restored.modelAutoCleanup)
        assertEquals(6, restored.modelKeepCount)
    }
    @Test fun respectsConfiguredLimitAndRetainsItAcrossRestore() {
        val restored = restoredAppOptions("{\"modelAutoCleanup\":true,\"modelKeepCount\":3}")
        assertTrue(restored.modelAutoCleanup)
        assertEquals(3, restored.modelKeepCount)
        assertEquals(emptySet<String>(), modelsToRemove(setOf("de", "fr", "es"), emptySet(),
            mapOf("de" to 1L, "fr" to 2L, "es" to 3L), restored.modelKeepCount, now))
    }
}
