package network.tos.security.pq
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
@RunWith(AndroidJUnit4::class)
class QuantumProofDeviceTest {
    @Test fun pinnedSimulationProfiles() {
        for (version in listOf(-1L, 15L, 16L, 17L, 18L, 0x1_0000_0000L)) {
            for (wallet in listOf(-1, 0, 1, 2, 3, Int.MAX_VALUE)) {
                assertEquals("protocol $version, wallet $wallet", (version == 16L && wallet == 1) || (version == 17L && wallet in 1..3),
                    QuantumProofNative.supportsSelfPaySimulation(version, wallet))
            }
        }
    }

    @Test fun committeeRotations() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        for (committee in listOf("44", "65", "87", "44-65", "44-87", "65-87", "44-65-87")) {
            fun read(name: String) = assets.open("quantum-proof/committees/$committee/$name").use { it.readBytes() }
            val anchor = read("anchor.json")
            val request = read("request.json")
            val chain = read("material/chain-0000.tl")
            fun verify(proof: ByteArray) = QuantumProofNative.verify(
                anchor, request, byteArrayOf(), 1791200932, intArrayOf(2), arrayOf(proof)
            )
            val result = verify(chain)
            val verified = JSONObject(result.verifiedJson.toString(Charsets.UTF_8))
            assertEquals(committee, "verified", verified.getString("status"))
            assertTrue(committee, result.nextState.isEmpty())
            val target = verified.getJSONObject("target")
            val expected = JSONObject(request.toString(Charsets.UTF_8)).getJSONObject("target")
            for (field in listOf("root_hash", "file_hash")) {
                assertEquals(committee, expected.getString(field), target.getString(field))
            }
            try {
                val corrupted = chain.copyOf()
                val offset = corrupted.size - 32
                corrupted[offset] = (corrupted[offset].toInt() xor 1).toByte()
                verify(corrupted)
                fail("Invalid $committee signature accepted")
            } catch (_: SecurityException) { }
        }
    }

    @Test fun packagedKotlinJniVerifiesRealHistoricalProofAndRejectsMissingMaterial() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun read(name: String) = assets.open("quantum-proof/$name").use { it.readBytes() }
        val names = assets.list("quantum-proof/historical")!!.sorted()
        val tags = names.map { when {
            it.startsWith("chain-") -> 2
            it == "config.tl" -> 4
            it == "account.tl" -> 5
            it == "exec-config.tl" -> 6
            else -> error("Unexpected public fixture file")
        } }.toIntArray()
        val material = names.map { read("historical/$it") }.toTypedArray()
        val result = QuantumProofNative.verify(read("anchor.json"), read("historical-request.json"), byteArrayOf(), 1791200932, tags, material)
        assertEquals("verified", JSONObject(result.verifiedJson.toString(Charsets.UTF_8)).getString("status"))
        assertTrue(result.nextState.isEmpty())
        val bound = QuantumProofNative.verifyHistoricalBound(read("anchor.json"), read("historical-request.json"), byteArrayOf(), 1791200932, tags, material)
        val account = JSONObject(result.verifiedJson.toString(Charsets.UTF_8)).getJSONObject("account")
        val code = account.getString("code_hash")
        assertTrue(bound.accountState("-1:" + "33".repeat(32), code).isNotEmpty())
        try { bound.accountState("-1:" + "44".repeat(32), code); fail("Wrong proven account accepted") }
        catch (_: IllegalStateException) { }
        try { bound.accountState("-1:" + "33".repeat(32), "00".repeat(32)); fail("Wrong proven code accepted") }
        catch (_: IllegalStateException) { }
        try { bound.requireLive(1791200932, 300); fail("Historical read authorized live operation") }
        catch (_: IllegalStateException) { }
        bound.requireSameCheckpoint(bound)

        try {
            QuantumProofNative.verify(read("anchor.json"), read("historical-request.json"), byteArrayOf(), 1791200932, intArrayOf(), emptyArray())
            fail("Missing proof material accepted")
        } catch (_: SecurityException) { }
    }
}
