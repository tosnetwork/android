package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.SelfPayContract

import network.tos.blockchain.ton.contract.QuantumSelfPayAuthority
import network.tos.blockchain.ton.contract.TosQuantumRetirementPolicy
import network.tos.blockchain.ton.contract.TosQuantumSelfPayIdentity
import network.tos.blockchain.ton.contract.TosQuantumSelfPayWallet
import network.tos.security.pq.QuantumVerifiedRead
import org.json.JSONArray
import org.json.JSONObject
import org.ton.boc.BagOfCells
import org.ton.cell.Cell
import org.ton.cell.CellType

/** Authenticated creation network. The proof session provisions the anchor locally.
 * This does not attest to deployment, gas admission, or custody of either key.
 */
class QuantumSelfPayNetwork private constructor(
    val globalId: Int, namespace: ByteArray, private val proof: QuantumVerifiedRead,
    private val policy: Cell, private val maximumAge: Long, private val profile: SelfPayContract
) {
    private val namespaceBytes = namespace.copyOf()
    val namespace: ByteArray get() = namespaceBytes.copyOf()

    fun requireFresh(now: Long) {
        proof.requireLive(now, maximumAge)
        if (profile == SelfPayContract.V1) TosQuantumRetirementPolicy.requirePrimary(policy, namespaceBytes, policyTime(proof, now))
    }

    fun requireSameCheckpoint(account: QuantumVerifiedRead, now: Long) {
        requireFresh(now)
        account.requireLive(now, maximumAge)
        proof.requireSameCheckpoint(account)
    }

    fun makeIdentity(primaryKey: ByteArray, rescueKey: ByteArray, walletId: Long = 0, now: Long, contract: SelfPayContract = profile): TosQuantumSelfPayIdentity {
        requireFresh(now)
        require(contract == profile)
        val authority = QuantumSelfPayAuthority(globalId, namespaceBytes, primaryKey, rescueKey, contract = contract)
        return TosQuantumSelfPayIdentity(TosQuantumSelfPayWallet(authority, walletId))
    }

    companion object {
        fun request(maximumAge: Long): ByteArray {
            require(maximumAge in 1..3599)
            return JSONObject().put("mode", "live").put("max_age_seconds", maximumAge)
                .put("config_params", JSONArray(listOf(8, 19, 48))).toString().toByteArray(Charsets.UTF_8)
        }

        fun bind(proof: QuantumVerifiedRead, expectedGlobalId: Int, now: Long, maximumAge: Long, contract: SelfPayContract = SelfPayContract.V1): QuantumSelfPayNetwork {
            require(maximumAge in 1..3599)
            proof.requireLive(now, maximumAge)
            fun cell(index: Int) = BagOfCells(proof.provenConfigParam(index)).roots.single()
            val version = cell(8)
            val identity = cell(19)
            val policy = cell(48)
            val namespace = if (contract == SelfPayContract.V1) validate(version, identity, policy, expectedGlobalId, policyTime(proof, now))
            else validateRecovery(version, identity, policy, expectedGlobalId).also {
                requireV17(version)
            }
            return QuantumSelfPayNetwork(expectedGlobalId, namespace, proof, policy, maximumAge, contract)
        }

        // Schema validation alone never produces an authenticated capability.
        internal fun validate(version: Cell, identity: Cell, policy: Cell, expectedGlobalId: Int, now: Long): ByteArray {
            return validateRecovery(version, identity, policy, expectedGlobalId).also {
                TosQuantumRetirementPolicy.requirePrimary(policy, it, now)
            }
        }

        internal fun recoveryNamespace(proof: QuantumVerifiedRead, expectedGlobalId: Int, now: Long): ByteArray {
            proof.requireLive(now, 300)
            fun cell(index: Int) = BagOfCells(proof.provenConfigParam(index)).roots.single()
            return validateRecovery(cell(8), cell(19), cell(48), expectedGlobalId)
        }

        /** Recovery identifies the network even when PRIMARY admission has ended. */
        internal fun validateRecovery(version: Cell, identity: Cell, policy: Cell, expectedGlobalId: Int): ByteArray {
            validateRecoveryBase(version, identity, expectedGlobalId)
            require(policy.type == CellType.ORDINARY && policy.levelMask.level == 0)
            val p = policy.beginParse()
            require(p.loadUInt(8).toInt() == 0xa1)
            val namespace = p.loadBits(256).toByteArray()
            TosQuantumRetirementPolicy.requireNetwork(policy, namespace)
            return namespace
        }

        /** RESCUE control is bound to the enrolled birth namespace and authenticated account.
         * It does not require a CP48 value or PRIMARY admission. */
        internal fun requireRecoveryBase(proof: QuantumVerifiedRead, globalId: Int, now: Long, contract: SelfPayContract = SelfPayContract.V1) {
            proof.requireLive(now, 300)
            fun cell(index: Int) = BagOfCells(proof.provenConfigParam(index)).roots.single()
            val version = cell(8)
            validateRecoveryBase(version, cell(19), globalId)
            if (contract != SelfPayContract.V1) requireV17(version)
        }

        internal fun requireSimulation(observation: QuantumAccountReader.Observation, now: Long) {
            observation.requireFresh(now)
            observation.network.requireSameCheckpoint(observation.proof)
            val cell = BagOfCells(observation.network.provenConfigParam(8)).roots.single()
            require(cell.type == CellType.ORDINARY && cell.levelMask.level == 0)
            val header = cell.beginParse()
            require(header.loadUInt(8).toInt() == 0xc4)
            val version = header.loadUInt(32).toLong()
            header.loadBits(64)
            require(header.remainingBits == 0 && header.refsPosition == header.refs.size)
            val contract = observation.identity.wallet.initialAuthority.contract.version
            if (!network.tos.security.pq.QuantumProofNative.supportsSelfPaySimulation(version, contract)) {
                throw QuantumNetworkAdmissionException("The installed fee simulator cannot verify V$contract payments on protocol v$version.")
            }
        }

        private fun requireV17(version: Cell) {
            val header = version.beginParse()
            header.loadUInt(8)
            if (header.loadUInt(32).toLong() < 17) throw QuantumNetworkAdmissionException("This wallet contract requires VM 17")
        }

        private fun validateRecoveryBase(version: Cell, identity: Cell, expectedGlobalId: Int) {
            fun ordinary(cell: Cell) {
                require(cell.type == CellType.ORDINARY && cell.levelMask.level == 0)
            }
            ordinary(version)
            val v = version.beginParse()
            require(v.loadUInt(8).toInt() == 0xc4 && v.loadUInt(32).toLong() >= 16) { "Quantum requires VM 16" }
            v.loadBits(64)
            require(v.remainingBits == 0 && v.refsPosition == v.refs.size)
            ordinary(identity)
            val i = identity.beginParse()
            require(i.loadInt(32).toInt() == expectedGlobalId) { "Creation network global ID mismatch" }
            require(i.remainingBits == 0 && i.refsPosition == i.refs.size)
        }

        private fun policyTime(proof: QuantumVerifiedRead, now: Long): Long {
            require(now in 1..0xffffffffL && proof.masterchainTime in 0..0xffffffffL)
            // A still-fresh block must not extend a scheduled PRIMARY deadline.
            return maxOf(now, proof.masterchainTime)
        }
    }
}
