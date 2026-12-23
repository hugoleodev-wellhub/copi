package com.copi.sync

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClientIdTest {
    @Test
    fun `has the android prefix followed by 16 hex digits`() {
        val id = ClientId.generate()
        assertTrue(Regex("android-[0-9a-f]{16}").matches(id), id)
    }

    @Test
    fun `is unique across many generations`() {
        val ids = List(10_000) { ClientId.generate() }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `is derived only from the random source`() {
        assertEquals(ClientId.generate(Random(42)), ClientId.generate(Random(42)))
    }
}
