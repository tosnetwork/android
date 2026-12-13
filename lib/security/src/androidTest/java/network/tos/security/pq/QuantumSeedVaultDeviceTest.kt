package network.tos.security.pq

import network.tos.blockchain.ton.contract.SelfPayContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class QuantumSeedVaultDeviceTest {
    @Test fun versionedSeedsStayBoundToTheSelectedContractAfterReopen() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = app.getSharedPreferences("quantum-versioned-custody-${UUID.randomUUID()}", 0)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val network = ByteArray(32) { 0x42 }
        val digest = ByteArray(32) { 0x11 }
        try {
            for (contract in SelfPayContract.entries) {
                val id = UUID.randomUUID().toString()
                val context = QuantumSeedVault.Context(network, 42, 1, 2, contract)
                for (role in QuantumRole.entries) {
                    val seed = ByteArray(role.seedSize) { 7 }
                    val expected = context.publicKey(role, seed)
                    assertArrayEquals(expected, QuantumSeedVault(prefs).importAndWipe(id, role, context, key, seed))
                    assertArrayEquals(ByteArray(role.seedSize), seed)
                    val reopened = QuantumSeedVault(prefs)
                    val purpose = if (role == QuantumRole.PRIMARY) QuantumPurpose.SELF_PAY else contract.rescuePurpose
                    val signature = reopened.signRegistered(id, role, network, 42, key, expected, purpose, digest, contract)
                    if (role == QuantumRole.PRIMARY) {
                        assertTrue(QuantumCrypto.verifyPrimarySelfPay(contract.primarySuite, expected, digest, signature))
                    } else {
                        assertTrue(QuantumCrypto.verify(role, purpose, expected, digest, signature))
                    }
                    for (other in SelfPayContract.entries.filter { it != contract }) {
                        assertTrue(runCatching {
                            reopened.publicKey(id, role, QuantumSeedVault.Context(network, 42, 1, 2, other), key)
                        }.isFailure)
                    }
                }
            }
        } finally { check(prefs.edit().clear().commit()) }
    }

    @Test fun encryptedRolesBindContextAndSignPop() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = app.getSharedPreferences("quantum-custody-${UUID.randomUUID()}", 0)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val context = QuantumSeedVault.Context(ByteArray(32) { 1 }, 42, 0, 0)
        val wrong = QuantumSeedVault.Context(ByteArray(32) { 1 }, 43, 0, 0)
        val vault = QuantumSeedVault(prefs)
        try {
            for (role in QuantumRole.entries) {
                val seed = ByteArray(role.seedSize) { 9 }
                val expected = QuantumCrypto.publicKey(role, seed)
                assertArrayEquals(expected, vault.importAndWipe("test", role, context, key, seed))
                assertArrayEquals(ByteArray(role.seedSize), seed)
                assertArrayEquals(expected, QuantumSeedVault(prefs).publicKey("test", role, context, key))
                val wrongContext = runCatching { vault.publicKey("test", role, wrong, key) }.exceptionOrNull()
                assertTrue(wrongContext is javax.crypto.AEADBadTagException)
                val digest = ByteArray(32) { 7 }
                val signature = vault.sign("test", role, context, key, expected, QuantumPurpose.POP, digest)
                assertTrue(QuantumCrypto.verify(role, QuantumPurpose.POP, expected, digest, signature))
                val duplicate = ByteArray(role.seedSize) { 4 }
                assertTrue(runCatching { vault.importAndWipe("test", role, context, key, duplicate) }.isFailure)
                assertArrayEquals(ByteArray(role.seedSize), duplicate)
            }
        } finally { check(prefs.edit().clear().commit()) }
    }
}
