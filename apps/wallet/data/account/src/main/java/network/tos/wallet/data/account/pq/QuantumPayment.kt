package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.*
import org.json.JSONObject
import org.ton.boc.BagOfCells
import java.math.BigInteger
import java.util.UUID

class QuantumInsufficientBalanceException internal constructor() :
    IllegalStateException("Insufficient balance for the payment and its fees")

/** A proof-bound unsigned payment; no custody access or broadcast permission. */
class QuantumPreparedPayment internal constructor(
    internal val observation: QuantumAccountReader.Observation, val intent: QuantumPaymentIntent,
    now: Long, ttl: Long, original: QuantumPaymentOutbox.Entry? = null,
    private val tokenObservation: QuantumAccountReader.TokenObservation? = null,
    role: QuantumAuthRole = original?.authorization()?.role ?: QuantumAuthRole.PRIMARY,
) {
    val identity = observation.identity
    val profile = observation.profile
    internal val anchorBytes = profile.anchor()
    internal val walletId: UUID = observation.id
    private val network: QuantumSelfPayNetwork
    val observedBalance: BigInteger
    var requiresDeployment: Boolean
        private set
    val expiresAt: Long
    val request: TosQuantumSelfPayRequest
    internal val signingPublicKey: ByteArray
    private val simulationBytes: ByteArray
    init {
        require(role == QuantumAuthRole.PRIMARY || identity.wallet.initialAuthority.contract != SelfPayContract.V1)
        require(now in 1..0xffffffffL && ttl in 1..3600)
        QuantumSelfPayGas.requirePayment(observation, role, now)
        network = QuantumSelfPayNetwork.bind(observation.network, profile.globalId, now, 300, identity.wallet.initialAuthority.contract)
        observation.requireFresh(now); network.requireSameCheckpoint(observation.proof, now)
        val snapshot = QuantumSelfPayAccount.bind(identity, observation.proof, now, 300).snapshot(now)
        observedBalance = snapshot.balance
        val state = when (val status = snapshot.status) {
            is QuantumSelfPayAccount.Status.Active -> { requiresDeployment = false; status.state }
            QuantumSelfPayAccount.Status.Absent, QuantumSelfPayAccount.Status.Uninitialized -> {
                requiresDeployment = true; QuantumSelfPayState.parse(identity.wallet.initialData)
            }
            is QuantumSelfPayAccount.Status.Frozen -> error("Wallet is frozen")
        }
        if (observedBalance < intent.amount) throw QuantumInsufficientBalanceException()
        intent.tokenTransfer?.let { token ->
            val observed = checkNotNull(tokenObservation) { "Token proof required before payment" }
            require(token.owner == identity.address && observed.owner === observation &&
                observed.master == token.master && observed.wallet == token.wallet) { "Token proof binding mismatch" }
            observed.requireFresh(now)
            check(observed.balance >= token.units) { "Insufficient Token balance" }
        }
        val time = maxOf(now, observation.network.masterchainTime,
            observation.proof.provenAccountTime(QuantumAccountReader.rawAddress(identity)))
        expiresAt = original?.deadline ?: (time + ttl); require(expiresAt in (time + 1)..0xffffffffL)
        request = TosQuantumSelfPayRequest(identity.address, state, role, expiresAt,
            QuantumSelfPayAction.Execute(intent.actions()), time,
            BagOfCells(observation.network.provenConfigParam(48)).roots.single())
        signingPublicKey = if (role == QuantumAuthRole.PRIMARY) state.authority.primaryKey else state.authority.rescueKey
        if (original == null) {
            QuantumSelfPayFeeReserve.requireAffordable(snapshot, expiresAt, request.request,
                identity.wallet.stateInit.takeIf { requiresDeployment }, intent, state.authority.contract, role) { index ->
                BagOfCells(observation.network.provenConfigParam(index)).roots.single()
            }
        } else {
            check(original.phase == QuantumPaymentOutbox.Phase.SIGNED)
            check(original.identity == identity && sameProfile(original.profile, profile) && original.intent == intent)
            check(original.requestHash.contentEquals(request.digest)) { "Original authorization state changed" }
            requiresDeployment = original.deploy
        }
        simulationBytes = JSONObject().put("mode", "live").put("account", QuantumAccountReader.rawAddress(identity))
            .put("max_age_seconds", 300).toString().toByteArray(Charsets.UTF_8)
    }
    internal fun simulationRequest() = simulationBytes.copyOf()
    fun requireFresh(now: Long) {
        observation.requireFresh(now); network.requireSameCheckpoint(observation.proof, now)
        QuantumSelfPayGas.requirePayment(observation, request.role, now)
        QuantumSelfPayNetwork.requireSimulation(observation, now)
        tokenObservation?.requireFresh(now)
        check(now in 1 until expiresAt) { "Authorization expired" }
    }
}

internal fun sameProfile(a: QuantumNetworkProfile, b: QuantumNetworkProfile) =
    a.globalId == b.globalId && a.rootHash == b.rootHash && a.fileHash == b.fileHash
