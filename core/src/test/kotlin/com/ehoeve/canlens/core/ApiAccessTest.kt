package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiAccessTest {
    private val full = "f".repeat(32)
    private val read = "a".repeat(32)

    @Test fun eachTokenGrantsItsOwnLevel() {
        assertEquals(ApiAccess.Level.FULL, ApiAccess.level(full, full, read))
        assertEquals(ApiAccess.Level.READ, ApiAccess.level(read, full, read))
        assertEquals(ApiAccess.Level.NONE, ApiAccess.level("b".repeat(32), full, read))
        assertEquals(ApiAccess.Level.NONE, ApiAccess.level("", full, read))
        // an empty token never matches an unset one
        assertEquals(ApiAccess.Level.NONE, ApiAccess.level("", "", ""))
        assertEquals(ApiAccess.Level.NONE, ApiAccess.level(full.take(31), full, read))
    }

    @Test fun theReadTokenOnlyLooks() {
        for (path in listOf("/status", "/messages", "/signals", "/values", "/changed", "/stats", "/list")) {
            assertNull(path, ApiAccess.refusal(path, ApiAccess.Level.READ, writesAllowed = false))
            assertNull(path, ApiAccess.refusal(path, ApiAccess.Level.FULL, writesAllowed = false))
        }
        for (path in ApiAccess.WRITES) {
            assertNotNull(path, ApiAccess.refusal(path, ApiAccess.Level.READ, writesAllowed = true))
            assertNull(path, ApiAccess.refusal(path, ApiAccess.Level.FULL, writesAllowed = true))
        }
    }

    @Test fun changesNeedToBeAllowedEvenWithTheFullToken() {
        for (path in ApiAccess.WRITES) assertTrue(ApiAccess.refusal(path, ApiAccess.Level.FULL, writesAllowed = false)!!.contains("off"))
        assertNotNull(ApiAccess.refusal("/status", ApiAccess.Level.NONE, writesAllowed = true))
    }

    @Test fun layoutNeedsTheFullTokenAndWritesOn() {
        assertTrue("/layout" in ApiAccess.WRITES)
        assertTrue(ApiAccess.refusal("/layout", ApiAccess.Level.NONE, writesAllowed = true)!!.contains("token"))
        assertTrue(ApiAccess.refusal("/layout", ApiAccess.Level.READ, writesAllowed = true)!!.contains("full token"))
        assertTrue(ApiAccess.refusal("/layout", ApiAccess.Level.FULL, writesAllowed = false)!!.contains("off"))
        assertNull(ApiAccess.refusal("/layout", ApiAccess.Level.FULL, writesAllowed = true))
        // a later read of the layout does not need the write token
        assertNull(ApiAccess.refusal("/signals", ApiAccess.Level.READ, writesAllowed = false))
    }

    @Test fun newTokensAre32HexDigitsAndDiffer() {
        val a = ApiAccess.newToken()
        assertTrue(Regex("[0-9a-f]{32}").matches(a))
        assertNotEquals(a, ApiAccess.newToken())
    }
}
