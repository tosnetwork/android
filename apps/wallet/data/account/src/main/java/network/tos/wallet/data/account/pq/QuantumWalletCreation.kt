package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.SelfPayContract
import network.tos.security.pq.primaryMaterial
import network.tos.security.pq.primarySuite

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import network.tos.blockchain.TosQuantumMnemonic
import network.tos.security.pq.QuantumCrypto
import network.tos.security.pq.QuantumKdf
import network.tos.security.pq.QuantumRole
import network.tos.security.pq.QuantumSeedVault
import java.util.UUID

/** Production creation ordering, with storage and proof boundaries injected for failure testing.
 * Both roles share this device. Independent rescue custody needs a separate explicit export flow. */
internal class QuantumWalletCreation(
    private val network: suspend (UUID, QuantumNetworkProfile) -> QuantumSelfPayNetwork,
    private val saveRecord: (QuantumCreationRecord) -> Unit,
    private val saveMnemonic: (UUID, List<String>) -> Unit,
    private val storeRole: (UUID, QuantumRole, QuantumSeedVault.Context, ByteArray) -> ByteArray,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val beforeStore: (QuantumCreationRecord) -> Unit = {},
) {
    suspend fun <T> create(words: List<String>, profile: QuantumNetworkProfile, contract: SelfPayContract = SelfPayContract.V1,
                           walletId: Long = 0, expectedAddress: String? = null, publish: suspend (QuantumCreationRecord) -> T): T =
        prepare(words, profile, UUID.randomUUID(), null, contract, walletId, expectedAddress, publish)

    suspend fun <T> resume(record: QuantumCreationRecord, words: List<String>, publish: suspend (QuantumCreationRecord) -> T): T =
        prepare(words, record.profile, record.id, record, record.identity.wallet.initialAuthority.contract, record.identity.wallet.walletId, null, publish)

    private suspend fun <T> prepare(words: List<String>, profile: QuantumNetworkProfile, id: UUID,
                                   enrollment: QuantumCreationRecord?, contract: SelfPayContract, walletId: Long,
                                   expectedAddress: String?, publish: suspend (QuantumCreationRecord) -> T): T {
        require(words.size == 24) { "New Quantum wallets require 24 native mnemonic words" }
        require(walletId in 0..0xffffffffL) { "Invalid subwallet ID" }
        val bound = network(id, profile)
        require(bound.globalId == profile.globalId) { "Creation network global ID mismatch" }
        currentCoroutineContext().ensureActive()
        var master = ByteArray(0)
        var primary = ByteArray(0)
        var rescue = ByteArray(0)
        try {
            master = TosQuantumMnemonic.masterAndWipePassword(words, CharArray(0))
            primary = QuantumKdf.deriveAndWipe(contract.primaryMaterial, master.copyOf(), bound.namespace, bound.globalId, walletId, 0)
            rescue = QuantumKdf.deriveAndWipe(QuantumKdf.Material.RESCUE, master.copyOf(), bound.namespace, bound.globalId, walletId, 0)
            val primaryKey = QuantumCrypto.primaryPublicKey(contract.primarySuite, primary)
            val rescueKey = QuantumCrypto.publicKey(QuantumRole.RESCUE, rescue)
            val identity = bound.makeIdentity(primaryKey, rescueKey, walletId = walletId, now = now(), contract = contract)
            require(expectedAddress == null || expectedAddress == QuantumAccountReader.rawAddress(identity)) { "Derived address differs from the expected wallet" }
            val record = QuantumCreationRecord(id, profile, identity)
            val context = QuantumSeedVault.Context(bound.namespace, bound.globalId, walletId, 0, contract)
            currentCoroutineContext().ensureActive()
            if (enrollment != null) require(identity == enrollment.identity) { "Derived wallet differs from original enrollment" }
            // The caller's restore policy runs before any secret write. This never
            // clears existing guards or journals, nor authenticates a chain by itself.
            beforeStore(record)
            currentCoroutineContext().ensureActive()
            if (enrollment == null) saveRecord(record)
            saveMnemonic(id, words)
            currentCoroutineContext().ensureActive()
            require(storeRole(id, QuantumRole.PRIMARY, context, primary).contentEquals(primaryKey)) { "Stored PRIMARY differs from enrollment" }
            require(storeRole(id, QuantumRole.RESCUE, context, rescue).contentEquals(rescueKey)) { "Stored RESCUE differs from enrollment" }
            bound.requireFresh(now())
            currentCoroutineContext().ensureActive()
            return publish(record)
        } finally { master.fill(0); primary.fill(0); rescue.fill(0) }
    }
}
