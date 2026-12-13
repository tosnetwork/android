package network.tos.wallet.data.account.pq

import java.math.BigInteger
import network.tos.blockchain.ton.contract.QuantumAuthRole
import network.tos.blockchain.ton.contract.QuantumPaymentIntent
import network.tos.blockchain.ton.contract.QuantumSelfPayAction
import network.tos.blockchain.ton.contract.QuantumSelfPayState
import network.tos.blockchain.ton.contract.TosQuantumSelfPayRequest
import network.tos.blockchain.ton.contract.QuantumSelfPayAuthority
import network.tos.blockchain.ton.contract.SelfPayContract
import network.tos.blockchain.ton.contract.TosQuantumSelfPayWallet
import network.tos.blockchain.ton.extensions.storeAddress
import org.ton.boc.BagOfCells
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.ton.block.AddrStd
import org.ton.cell.Cell
import org.ton.cell.buildCell

class QuantumSelfPayFeeReserveTest {
    private fun forward(lump: Long, bit: Long, cell: Long) = buildCell {
        storeUInt(0xea, 8); storeUInt(lump, 64); storeUInt(bit, 64); storeUInt(cell, 64); storeUInt(0, 64)
    }
    private val gas = buildCell {
        storeUInt(0xd1, 8); storeUInt(1, 64); storeUInt(10, 64)
        storeUInt(0xde, 8); storeUInt(3, 64); storeUInt(100, 64)
        repeat(5) { storeUInt(0, 64) }
    }
    private fun period(time: Int, bitPrice: Long, cellPrice: Long) = buildCell {
        storeUInt(0, 2) // empty short label after the final fork
        storeUInt(0xcc, 8); storeUInt(time, 32); storeUInt(bitPrice, 64); storeUInt(cellPrice, 64)
        storeUInt(100_000, 64); storeUInt(200_000, 64)
    }
    private val tariffs = buildCell {
        storeUInt(2, 2); storeUInt(31, 6); storeUInt(50, 31) // shared prefix of keys 100/101
        storeRef(period(100, 2_000, 1_000)); storeRef(period(101, 1_400, 1_000))
    }
    private val prices = mapOf(18 to tariffs, 21 to gas,
        25 to forward(5, 65_536, 65_536), 24 to forward(100, 131_072, 196_608))

    private fun intent(wc: Int = 0, comment: String? = null) =
        QuantumPaymentIntent(AddrStd.parse("$wc:" + "12".repeat(32)), BigInteger.ONE, false, comment)
    private fun leaf() = buildCell { storeUInt(7, 8) }
    private val request = buildCell { storeUInt(5, 3); storeRef(leaf()); storeRef(leaf()) }
    private val stateInit = buildCell { storeUInt(2, 2); storeRef(leaf()) }

    private fun checkBalance(balance: Long, contract: SelfPayContract, role: QuantumAuthRole,
                             deploy: Boolean, payment: QuantumPaymentIntent, lastPaid: Long = 99,
                             deadline: Long = 105, config: (Int) -> Cell = prices::getValue) {
        val account = QuantumSelfPayAccount.Snapshot(QuantumSelfPayAccount.Status.Uninitialized,
            balance.toBigInteger(), 9.toBigInteger(), lastPaid, usedCells = 3, usedBits = 5)
        QuantumSelfPayFeeReserve.requireAffordable(account, deadline, request,
            stateInit.takeIf { deploy }, payment, contract, role, config)
    }

    @Test fun exactAndOneBelowForEachRoleDeploymentAndDestination() {
        val signatures = listOf(
            Triple(SelfPayContract.V1, QuantumAuthRole.PRIMARY, 2420 to 20),
            Triple(SelfPayContract.V2, QuantumAuthRole.PRIMARY, 4627 to 37),
            Triple(SelfPayContract.V3, QuantumAuthRole.PRIMARY, 3309 to 27),
            Triple(SelfPayContract.V2, QuantumAuthRole.RESCUE, 7856 to 62),
            Triple(SelfPayContract.V3, QuantumAuthRole.RESCUE, 7856 to 62),
        )
        for ((contract, role, sig) in signatures) for (deploy in listOf(false, true)) for (wc in listOf(0, -1)) {
            // Two distinct request cells, 11 bits; StateInit adds one cell and two bits.
            val import = 5L + 1_600 + 11 + 8 * sig.first + 2 + 2 + sig.second + (if (deploy) 3 else 0)
            // Internal message and empty body: 392 bits and two cells. CP24 has distinct prices.
            val outbound = if (wc == -1) 4_096L else 2_001L
            // Paid gas limit costs 11. Storage costs 9 debt + ceil((13,000 + 4*10,000)/65536).
            val needed = 1L + import + outbound + 11 + 10
            checkBalance(needed, contract, role, deploy, intent(wc))
            assertThrows(QuantumInsufficientBalanceException::class.java) {
                checkBalance(needed - 1, contract, role, deploy, intent(wc))
            }
        }
    }

    @Test fun deadlineAndOutboundBodyChangeTheReserve() {
        // V1 no-deploy, balance includes 9 debt but no newly accrued storage.
        val needed = 1L + 5 + 1_600 + 11 + 8 * 2420 + 2 + 2 + 20 + 2_001 + 11 + 9
        fun run(balance: Long, deadline: Long, lastPaid: Long = 99, comment: String? = null) =
            checkBalance(balance, SelfPayContract.V1, QuantumAuthRole.PRIMARY, false, intent(comment = comment), lastPaid, deadline)
        run(needed, 100)
        run(needed, 105, lastPaid = 0)
        assertThrows(QuantumInsufficientBalanceException::class.java) { run(needed, 105) }
        run(needed + 41, 105, comment = "x") // body now has the 32-bit tag and 8 text bits
        assertThrows(QuantumInsufficientBalanceException::class.java) { run(needed + 40, 105, comment = "x") }
    }

    @Test fun preservesStorageCountsFromActiveAndUninitializedAccountCells() {
        val wallet = TosQuantumSelfPayWallet(QuantumSelfPayAuthority(1, ByteArray(32), ByteArray(1312), ByteArray(32)))
        for (active in listOf(false, true)) {
            val root = buildCell {
                storeBit(true); storeAddress(wallet.address)
                storeUInt(2, 3); storeUInt(4097, 16)
                storeUInt(6, 3); storeUInt(0x800000000123L, 48)
                storeUInt(0, 3); storeUInt(99, 32)
                storeBit(true); storeUInt(1, 4); storeUInt(9, 8)
                storeUInt(0, 64); storeUInt(1, 4); storeUInt(42, 8); storeBit(false)
                storeBit(active)
                if (active) {
                    storeUInt(0, 2); storeBit(true); storeRef(wallet.code)
                    storeBit(true); storeRef(wallet.initialData); storeBit(false)
                } else storeBit(false)
            }
            val observed = QuantumSelfPayAccount.decode(BagOfCells(root).toByteArray(), wallet)
            assertEquals(4097L, observed.usedCells)
            assertEquals(0x800000000123L, observed.usedBits)
            assertEquals(9.toBigInteger(), observed.storageDebt)
            assertEquals(99L, observed.lastPaid)
            assertEquals(42.toBigInteger(), observed.balance)
        }
    }

    @Test fun controlsNeedOnlyImportGasAndStorageForTheRealRescueRequest() {
        for (contract in SelfPayContract.entries) {
            val authority = QuantumSelfPayAuthority(1, ByteArray(32), ByteArray(contract.keySize), ByteArray(32), contract = contract)
            val wallet = TosQuantumSelfPayWallet(authority)
            val state = QuantumSelfPayState(authority)
            val snapshot = QuantumSelfPayAccount.Snapshot(QuantumSelfPayAccount.Status.Active(state),
                BigInteger.ZERO, 9.toBigInteger(), 99L, usedCells = 3, usedBits = 5)
            val actions = listOf(QuantumSelfPayAction.LockPrimary to 40, QuantumSelfPayAction.ConfigureRequired to 34)
            for ((action, payloadBits) in actions) {
                val control = TosQuantumSelfPayRequest(wallet.address, state, QuantumAuthRole.RESCUE, 105, action, 99)
                val import = 5L + 1_600 + 1_019 + payloadBits + 8 * 7_856 + 2 + 2 + 62
                val needed = (import + 11 + 10).toBigInteger()
                val used = mutableSetOf<Int>()
                fun check(balance: BigInteger) = QuantumSelfPayFeeReserve.requireControlAffordable(
                    snapshot.copy(balance = balance), 105, control.request
                ) { used.add(it); prices.getValue(it) }
                check(needed)
                assertEquals(setOf(18, 21, 25), used)
                val error = assertThrows(IllegalStateException::class.java) { check(needed - BigInteger.ONE) }
                assertEquals("Insufficient balance for recovery control fees", error.message)
            }
        }
    }

    @Test fun nestedGasFlatPrefixIsRefused() {
        val invalid = buildCell {
            storeUInt(0xd1, 8); storeUInt(2, 64); storeUInt(3, 64); storeBits(gas.bits)
        }
        assertThrows(IllegalArgumentException::class.java) {
            checkBalance(Long.MAX_VALUE, SelfPayContract.V1, QuantumAuthRole.PRIMARY, false, intent(),
                config = (prices + (21 to invalid))::getValue)
        }
    }

    @Test fun malformedStorageTariffFailsBeforeBalanceCanPass() {
        val wrongStart = buildCell {
            storeUInt(2, 2); storeUInt(31, 6); storeUInt(50, 31)
            storeRef(period(99, 1, 1)); storeRef(period(101, 1, 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            checkBalance(Long.MAX_VALUE, SelfPayContract.V1, QuantumAuthRole.PRIMARY, false, intent(),
                config = (prices + (18 to wrongStart))::getValue)
        }
    }

    @Test fun usesOnlyRequiredAuthenticatedSchedules() {
        val base = intArrayOf(8, 18, 19, 21, 25, 48)
        assertArrayEquals(base, QuantumSelfPayFeeReserve.configIndices(0))
        assertArrayEquals(intArrayOf(8, 18, 19, 21, 24, 25, 48), QuantumSelfPayFeeReserve.configIndices(-1))
        for (wc in listOf(0, -1)) {
            val used = mutableSetOf<Int>()
            checkBalance(Long.MAX_VALUE, SelfPayContract.V1, QuantumAuthRole.PRIMARY, false, intent(wc)) {
                used.add(it); prices.getValue(it)
            }
            assertEquals(if (wc == -1) setOf(18, 21, 24, 25) else setOf(18, 21, 25), used)
            for (missing in used) assertThrows(NoSuchElementException::class.java) {
                checkBalance(Long.MAX_VALUE, SelfPayContract.V1, QuantumAuthRole.PRIMARY, false, intent(wc),
                    config = (prices - missing)::getValue)
            }
        }
    }
}
