package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.QuantumPolicy
import network.tos.blockchain.ton.contract.SelfPayContract
import network.tos.blockchain.ton.contract.TosQuantumSelfPayIdentity

/** Public-state policy only. The caller must first authenticate network, account and freshness.
 * Ordinary restore retains existing journals and guards; it neither revokes other devices nor
 * claims to recover their unbacked-up pending operations. */
internal object QuantumOrdinaryRestore {
    fun requireUsable(identity: TosQuantumSelfPayIdentity, status: QuantumSelfPayAccount.Status) {
        when (status) {
            QuantumSelfPayAccount.Status.Absent, QuantumSelfPayAccount.Status.Uninitialized -> Unit
            is QuantumSelfPayAccount.Status.Frozen -> error("Frozen wallet requires a separate recovery flow")
            is QuantumSelfPayAccount.Status.Active -> {
                val state = status.state
                val birth = identity.wallet.initialAuthority
                val current = state.authority
                val versioned = birth.contract != SelfPayContract.V1
                val sameDomain = if (versioned) {
                    current.contract == birth.contract && current.globalId == birth.globalId &&
                        current.namespace.contentEquals(birth.namespace)
                } else state.retired == 0 && current.hash.contentEquals(birth.hash)
                check(state.walletId == identity.wallet.walletId && sameDomain) {
                    "Current wallet authority differs from this ordinary backup; use the recovery flow"
                }
                val primary = current.primaryKey.contentEquals(birth.primaryKey) && state.retired == 0 &&
                    (!versioned || current.policy == QuantumPolicy.READY) &&
                    state.primaryNonce < ULong.MAX_VALUE
                val rescue = versioned && current.rescueKey.contentEquals(birth.rescueKey) && state.rescueNonce < ULong.MAX_VALUE
                check(state.seqno < 0xffffffffL && (primary || rescue)) { "No enrolled role can execute in the current wallet state" }
            }
        }
    }
}
