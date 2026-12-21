package com.izakfoster.vitro

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class VitroSmokeUnitTest {

    @Serializable
    private data class Probe(val schema: Int, val id: String)

    @Test
    fun toolchain_serialization_and_coroutines_work() = runTest {
        val json = Json { ignoreUnknownKeys = false }
        val encoded = json.encodeToString(Probe(schema = 1, id = "hello-vitro"))
        val decoded = json.decodeFromString<Probe>(encoded)
        assertEquals(Probe(schema = 1, id = "hello-vitro"), decoded)
    }
}
