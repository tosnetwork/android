package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.QuantumAuthRole
import network.tos.blockchain.ton.contract.SelfPayContract
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.ton.cell.buildCell
import java.math.BigInteger

class QuantumSelfPayGasTest {
    private val maxUint64 = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE

    private fun version(value: Int) = buildCell {
        storeUInt(0xc4, 8)
        storeUInt(value, 32)
        storeUInt(0, 64)
    }

    private fun gas(credit: Long, limit: Long, extended: Boolean) = buildCell {
        if (extended) {
            storeUInt(0xd1, 8)
            storeUInt(999_999, 64)
            storeUInt(0, 64)
        }
        storeUInt(if (extended) 0xde else 0xdd, 8)
        storeUInt(1, 64)
        storeUInt(limit, 64)
        if (extended) storeUInt(maxUint64, 64)
        storeUInt(credit, 64)
        repeat(3) { storeUInt(0, 64) }
    }

    @Test fun independentBoundariesAndLiveGas() {
        for (contract in listOf(SelfPayContract.V2, SelfPayContract.V3)) {
            for (role in QuantumAuthRole.entries) {
                val (credit, limit) = when {
                    role == QuantumAuthRole.RESCUE -> 20_000L to 24_000L
                    contract == SelfPayContract.V2 -> 32_000L to 34_000L
                    else -> 26_000L to 29_000L
                }
                fun check(c: Long, l: Long, vm: Int = 17, extended: Boolean = true) =
                    QuantumSelfPayGas.validate(version(vm), gas(c, l, extended), contract, role)
                assertThrows(QuantumNetworkAdmissionException::class.java) { check(credit - 1, Long.MAX_VALUE) }
                assertThrows(QuantumNetworkAdmissionException::class.java) { check(Long.MAX_VALUE, limit - 1) }
                check(credit, limit)
                check(credit + 1, limit, extended = false)
                check(credit, limit + 1)
                assertThrows(QuantumNetworkAdmissionException::class.java) { check(Long.MAX_VALUE, Long.MAX_VALUE, vm = 16) }
                if (role == QuantumAuthRole.RESCUE) check(20_000, 2_000_000)
                else assertThrows(QuantumNetworkAdmissionException::class.java) { check(20_000, 2_000_000) }
                val malformed = assertThrows(Exception::class.java) {
                    QuantumSelfPayGas.validate(version(17), buildCell { storeUInt(0xde, 8) }, contract, role)
                }
                assertFalse(malformed is QuantumNetworkAdmissionException)
            }
        }
    }
}
