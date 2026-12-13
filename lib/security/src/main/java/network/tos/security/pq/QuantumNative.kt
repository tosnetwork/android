package network.tos.security.pq

import java.security.SecureRandom
import network.tos.blockchain.ton.contract.SelfPayContract

enum class QuantumRole(val id: Int, val seedSize: Int, val publicKeySize: Int, val signatureSize: Int, val entropySize: Int) {
    PRIMARY(1, 32, 1312, 2420, 32), RESCUE(2, 48, 32, 7856, 16)
}
enum class QuantumPurpose(val id: Int) {
    AUTH(1), POP(2), PREPARATION(3), SELF_PAY(4), SELF_PAY_POP(5),
    SELF_PAY_V2_RESCUE(6), SELF_PAY_V3_RESCUE(7)
}
/** Protocol suite IDs are independent of both the contract version and custody role. */
enum class QuantumPrimarySuite(val id: Int, val contractVersion: Int, val publicKeySize: Int, val signatureSize: Int) {
    ML_DSA_44(1, 1, 1312, 2420),
    ML_DSA_65(5, 3, 1952, 3309),
    ML_DSA_87(6, 2, 2592, 4627)
}

val SelfPayContract.primarySuite: QuantumPrimarySuite get() = when (this) {
    SelfPayContract.V1 -> QuantumPrimarySuite.ML_DSA_44
    SelfPayContract.V2 -> QuantumPrimarySuite.ML_DSA_87
    SelfPayContract.V3 -> QuantumPrimarySuite.ML_DSA_65
}
val SelfPayContract.primaryMaterial: QuantumKdf.Material get() = when (this) {
    SelfPayContract.V1 -> QuantumKdf.Material.PRIMARY
    SelfPayContract.V2 -> QuantumKdf.Material.PRIMARY87
    SelfPayContract.V3 -> QuantumKdf.Material.PRIMARY65
}

val SelfPayContract.rescuePurpose: QuantumPurpose get() = when (this) {
    SelfPayContract.V1 -> QuantumPurpose.SELF_PAY
    SelfPayContract.V2 -> QuantumPurpose.SELF_PAY_V2_RESCUE
    SelfPayContract.V3 -> QuantumPurpose.SELF_PAY_V3_RESCUE
}

internal object QuantumNative {
    init { System.loadLibrary("tos_mobile_pq") }
    external fun publicKey(role: Int, seed: ByteArray): ByteArray?
    external fun sign(role: Int, purpose: Int, seed: ByteArray, entropy: ByteArray, digest: ByteArray): ByteArray?
    external fun verify(role: Int, purpose: Int, publicKey: ByteArray, digest: ByteArray, signature: ByteArray): Boolean
}
/** Stateless PQ custody primitive. Live proofs and LMS journals belong to the wallet service. */
object QuantumCrypto {
    fun primaryPublicKey(suite: QuantumPrimarySuite, seed: ByteArray): ByteArray {
        require(seed.size == QuantumRole.PRIMARY.seedSize)
        return checkNotNull(QuantumNative.publicKey(suite.id, seed)).also { check(it.size == suite.publicKeySize) }
    }

    fun signPrimarySelfPay(suite: QuantumPrimarySuite, seed: ByteArray, expectedPublicKey: ByteArray, digest: ByteArray): ByteArray {
        require(digest.size == 32)
        require(primaryPublicKey(suite, seed).contentEquals(expectedPublicKey)) { "Quantum custody key mismatch" }
        val entropy = ByteArray(QuantumRole.PRIMARY.entropySize)
        try {
            SecureRandom().nextBytes(entropy)
            val signature = checkNotNull(QuantumNative.sign(suite.id, QuantumPurpose.SELF_PAY.id, seed, entropy, digest))
            check(verifyPrimarySelfPay(suite, expectedPublicKey, digest, signature))
            return signature
        } finally {
            entropy.fill(0)
        }
    }

    fun verifyPrimarySelfPay(suite: QuantumPrimarySuite, key: ByteArray, digest: ByteArray, signature: ByteArray): Boolean =
        key.size == suite.publicKeySize && digest.size == 32 && signature.size == suite.signatureSize &&
            QuantumNative.verify(suite.id, QuantumPurpose.SELF_PAY.id, key, digest, signature)

    fun publicKey(role: QuantumRole, seed: ByteArray): ByteArray {
        require(seed.size == role.seedSize) { "Incorrect Quantum seed size" }
        return checkNotNull(QuantumNative.publicKey(role.id, seed)).also { check(it.size == role.publicKeySize) }
    }
    fun sign(role: QuantumRole, purpose: QuantumPurpose, seed: ByteArray, expectedPublicKey: ByteArray, digest: ByteArray): ByteArray {
        require(digest.size == 32)
        if (purpose in setOf(QuantumPurpose.PREPARATION, QuantumPurpose.SELF_PAY_V2_RESCUE, QuantumPurpose.SELF_PAY_V3_RESCUE)) {
            require(role == QuantumRole.RESCUE)
        }
        require(publicKey(role, seed).contentEquals(expectedPublicKey)) { "Quantum custody key mismatch" }
        val entropy = ByteArray(role.entropySize)
        try {
            SecureRandom().nextBytes(entropy)
            val signature = checkNotNull(QuantumNative.sign(role.id, purpose.id, seed, entropy, digest))
            check(signature.size == role.signatureSize && verify(role, purpose, expectedPublicKey, digest, signature))
            return signature
        } finally { entropy.fill(0) }
    }
    fun verify(role: QuantumRole, purpose: QuantumPurpose, publicKey: ByteArray, digest: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != role.publicKeySize || digest.size != 32 || signature.size != role.signatureSize) return false
        return QuantumNative.verify(role.id, purpose.id, publicKey, digest, signature)
    }
}
