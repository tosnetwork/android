package network.tos.wallet.data.account.pq

import network.tos.blockchain.ton.contract.QuantumAuthRole
import network.tos.blockchain.ton.contract.QuantumPaymentIntent
import network.tos.blockchain.ton.contract.SelfPayContract
import org.ton.bitstring.BitString
import org.ton.cell.Cell
import org.ton.cell.CellType
import org.ton.hashmap.HmLabel
import java.math.BigInteger

/** Upper bound on the sender's fees through the authorization deadline. */
internal object QuantumSelfPayFeeReserve {
    private const val MAX_CELLS = 65_536
    private const val ENVELOPE_BITS = 1_600L
    private const val ENVELOPE_CELLS = 2L

    fun configIndices(destinationWorkchain: Int): IntArray =
        if (destinationWorkchain == -1) intArrayOf(8, 18, 19, 21, 24, 25, 48)
        else intArrayOf(8, 18, 19, 21, 25, 48)

    fun requireAffordable(account: QuantumSelfPayAccount.Snapshot, deadline: Long, request: Cell,
                          stateInit: Cell?, intent: QuantumPaymentIntent, contract: SelfPayContract,
                          role: QuantumAuthRole, config: (Int) -> Cell) {
        val signatureBytes = if (role == QuantumAuthRole.PRIMARY) contract.signatureSize else role.signatureSize
        val import = forwardPrices(config(25))
        val senderFee = senderFee(account, deadline, request, stateInit, signatureBytes, import, config)
        val payment = treeSize(listOf(intent.message()))
        val outbound = if (intent.recipient.workchainId == -1) forwardPrices(config(24)) else import
        if (account.balance < intent.amount + senderFee + outbound.fee(payment.bits, payment.cells)) {
            throw QuantumInsufficientBalanceException()
        }
    }

    fun requireControlAffordable(account: QuantumSelfPayAccount.Snapshot, deadline: Long, request: Cell,
                                 config: (Int) -> Cell) {
        val needed = senderFee(account, deadline, request, null, QuantumAuthRole.RESCUE.signatureSize,
            forwardPrices(config(25)), config)
        check(account.balance >= needed) { "Insufficient balance for recovery control fees" }
    }

    private fun senderFee(account: QuantumSelfPayAccount.Snapshot, deadline: Long, request: Cell,
                          stateInit: Cell?, signatureBytes: Int, import: Forward, config: (Int) -> Cell): BigInteger {
        val signed = treeSize(listOfNotNull(request, stateInit))
        val importFee = import.fee(signed.bits + 8L * signatureBytes, signed.cells + (signatureBytes + 126) / 127)
        return importFee + gasFee(config(21)) + storageFee(config(18), account, deadline)
    }

    private fun Cell.ordinarySlice() = beginParse().also {
        require(type == CellType.ORDINARY && levelMask.level == 0) { "Invalid fee configuration cell" }
    }

    // The native fee calculations round 16.16 values upward and reject u128 overflow.
    private fun roundUp(value: BigInteger): BigInteger {
        val rounded = value + 65_535.toBigInteger()
        require(rounded.bitLength() <= 128) { "Fee calculation overflow" }
        return rounded.shiftRight(16)
    }

    private data class Size(val bits: Long, val cells: Long)

    private fun treeSize(roots: List<Cell>): Size {
        val pending = ArrayDeque(roots)
        val seen = HashSet<BitString>()
        var bits = 0L
        while (pending.isNotEmpty()) {
            val cell = pending.removeLast()
            if (!seen.add(cell.hash())) continue
            require(seen.size <= MAX_CELLS) { "Payment cell limit exceeded" }
            bits += cell.bits.size
            pending.addAll(cell.refs)
        }
        return Size(bits, seen.size.toLong())
    }

    private data class Forward(val lump: BigInteger, val bit: BigInteger, val cell: BigInteger) {
        fun fee(bits: Long, cells: Long): BigInteger = lump + roundUp(
            bit * (bits + ENVELOPE_BITS).toBigInteger() + cell * (cells + ENVELOPE_CELLS).toBigInteger()
        )
    }

    private fun forwardPrices(root: Cell): Forward {
        val s = root.ordinarySlice()
        require(s.loadUInt(8).toInt() == 0xea)
        val prices = Forward(s.loadUInt(64), s.loadUInt(64), s.loadUInt(64))
        s.loadBits(64) // IHR factor and the forwarding fee split
        s.endParse()
        return prices
    }

    private fun gasFee(root: Cell): BigInteger {
        val s = root.ordinarySlice()
        var flatLimit = BigInteger.ZERO
        var flatPrice = BigInteger.ZERO
        var tag = s.loadUInt(8).toInt()
        if (tag == 0xd1) {
            flatLimit = s.loadUInt(64)
            flatPrice = s.loadUInt(64)
            tag = s.loadUInt(8).toInt()
        }
        require(tag == 0xdd || tag == 0xde)
        val price = s.loadUInt(64)
        val limit = s.loadUInt(64)
        if (tag == 0xde) s.loadBits(64)
        s.loadBits(256) // credit, block gas limit and two debt limits
        s.endParse()
        return flatPrice + roundUp((limit - flatLimit).max(BigInteger.ZERO) * price)
    }

    /** CP18 is a non-empty 32-bit dictionary ordered by tariff start time. */
    private fun storageFee(root: Cell, account: QuantumSelfPayAccount.Snapshot, deadline: Long): BigInteger {
        var accrued = BigInteger.ZERO
        var previousRate = BigInteger.ZERO
        var start = account.lastPaid
        var visited = 0
        fun chargeThrough(until: Long) {
            val end = minOf(until, deadline)
            if (start != 0L && end > start) {
                accrued += previousRate * (end - start).toBigInteger()
                start = end
            }
        }

        fun visit(cell: Cell, width: Int, prefix: Long) {
            require(++visited <= MAX_CELLS) { "Storage tariff dictionary limit exceeded" }
            val s = cell.ordinarySlice()
            val label = HmLabel.tlbCodec(width).loadTlb(s).toBitString()
            require(label.size <= width)
            var key = prefix
            for (bit in label) key = (key shl 1) + if (bit) 1L else 0L
            val remaining = width - label.size
            if (remaining == 0) {
                require(s.loadUInt(8).toInt() == 0xcc && s.loadUInt(32).toLong() == key)
                val bitPrice = s.loadUInt(64)
                val cellPrice = s.loadUInt(64)
                s.loadBits(128) // wallets live on the basechain
                s.endParse()
                chargeThrough(key)
                previousRate = bitPrice * account.usedBits.toBigInteger() + cellPrice * account.usedCells.toBigInteger()
            } else {
                val left = s.loadRef()
                val right = s.loadRef()
                s.endParse()
                visit(left, remaining - 1, key shl 1)
                visit(right, remaining - 1, (key shl 1) + 1)
            }
        }
        visit(root, 32, 0L)
        chargeThrough(deadline)
        return account.storageDebt + roundUp(accrued)
    }
}
