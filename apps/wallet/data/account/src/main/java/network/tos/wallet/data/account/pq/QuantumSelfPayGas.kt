package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.QuantumAuthRole
import network.tos.blockchain.ton.contract.SelfPayContract
import org.ton.boc.BagOfCells
import org.ton.cell.Cell
import org.ton.cell.CellType

class QuantumNetworkAdmissionException(message: String) : IllegalStateException(message)

internal object QuantumSelfPayGas {
    fun requirePayment(observation: QuantumAccountReader.Observation, role: QuantumAuthRole, now: Long) {
        val contract = observation.identity.wallet.initialAuthority.contract
        if (contract == SelfPayContract.V1) return
        observation.requireFresh(now)
        observation.network.requireSameCheckpoint(observation.proof)
        fun config(index: Int) = BagOfCells(observation.network.provenConfigParam(index)).roots.single()
        validate(config(8), config(21), contract, role)
    }

    internal fun validate(version: Cell, gas: Cell, contract: SelfPayContract, role: QuantumAuthRole) {
        require(version.type == CellType.ORDINARY && version.levelMask.level == 0)
        val v = version.beginParse()
        require(v.loadUInt(8).toInt() == 0xc4)
        val protocolVersion = v.loadUInt(32).toLong()
        v.loadBits(64)
        require(v.remainingBits == 0 && v.refsPosition == v.refs.size)
        if (protocolVersion < 17) throw QuantumNetworkAdmissionException("This wallet requires protocol version 17 or later.")

        require(gas.type == CellType.ORDINARY && gas.levelMask.level == 0)
        val prices = gas.beginParse()
        var tag = prices.loadUInt(8).toInt()
        while (tag == 0xd1) {
            prices.loadBits(128)
            tag = prices.loadUInt(8).toInt()
        }
        require(tag == 0xdd || tag == 0xde)
        prices.loadBits(64)
        val limit = prices.loadUInt(64)
        if (tag == 0xde) prices.loadBits(64)
        val credit = prices.loadUInt(64)
        prices.loadBits(192)
        require(prices.remainingBits == 0 && prices.refsPosition == prices.refs.size)

        require(contract != SelfPayContract.V1)
        val (minCredit, minLimit) = when {
            role == QuantumAuthRole.RESCUE -> 20_000 to 24_000
            contract == SelfPayContract.V2 -> 32_000 to 34_000
            else -> 26_000 to 29_000
        }
        if (credit < minCredit.toBigInteger()) {
            throw QuantumNetworkAdmissionException("Basechain gas credit is $credit. This payment requires $minCredit.")
        }
        if (limit < minLimit.toBigInteger()) {
            throw QuantumNetworkAdmissionException("Paid gas limit is $limit. This payment requires $minLimit.")
        }
    }
}
