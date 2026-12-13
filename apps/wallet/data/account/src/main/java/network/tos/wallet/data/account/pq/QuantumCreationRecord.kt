package network.tos.wallet.data.account.pq

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import network.tos.blockchain.ton.contract.TosQuantumSelfPayIdentity
import network.tos.wallet.data.account.entities.WalletIdentity
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Public birth identity and derivation coordinates, retained before any secret writes.
 * Resuming also requires the stored or original mnemonic; this is not a secret backup or current authority. */
class QuantumCreationRecord(val id: UUID, val profile: QuantumNetworkProfile, val identity: TosQuantumSelfPayIdentity) {
    init {
        require(identity.wallet.initialAuthority.globalId == profile.globalId)
    }
    fun encode(): ByteArray = JSONObject().put("version", if (identity.wallet.walletId == 0L) 1 else 2).put("id", id.toString())
        .put("profile", profile.json()).put("account", identity.wallet.walletId).put("generation", 0)
        .put("identity", WalletIdentity.Quantum(identity).toBase64()).toString().toByteArray(Charsets.UTF_8)

    fun save(context: Context) {
        val directory = directory(context)
        val path = File(directory, "$id.json")
        val fd = Os.open(path.absolutePath, OsConstants.O_WRONLY or OsConstants.O_CREAT or
            OsConstants.O_EXCL or OsConstants.O_NOFOLLOW, 0x180) // 0600; never overwrite enrollment
        withOwnedOutputStream(fd) { output -> output.write(encode()); output.fd.sync() }
        val dir = Os.open(directory.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            check((Os.fstat(dir).st_mode and OsConstants.S_IFMT) == OsConstants.S_IFDIR)
            Os.fsync(dir)
        } finally { Os.close(dir) }
    }

    companion object {
        private fun directory(context: Context): File {
            val directory = File(context.noBackupFilesDir, "quantum-creation")
            try { Os.mkdir(directory.absolutePath, 0x1c0) }
            catch (error: ErrnoException) { if (error.errno != OsConstants.EEXIST) throw error }
            val stat = Os.lstat(directory.absolutePath)
            check((stat.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFDIR &&
                stat.st_uid == Os.getuid() && (stat.st_mode and 0x3f) == 0) { "Creation directory unavailable" }
            return directory
        }
        fun load(context: Context, id: UUID): QuantumCreationRecord {
            val path = File(directory(context), "$id.json")
            val fd = Os.open(path.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            return withOwnedInputStream(fd) { input ->
                val stat = Os.fstat(fd)
                check((stat.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFREG &&
                    stat.st_uid == Os.getuid() && (stat.st_mode and 0x3f) == 0 && stat.st_size in 1..32768) {
                    "Creation record unavailable"
                }
                decode(input.readBytes()).also { require(it.id == id) { "Creation record identifier mismatch" } }
            }
        }

        fun decode(bytes: ByteArray): QuantumCreationRecord {
            require(bytes.size in 1..32768)
            val value = JSONObject(bytes.toString(Charsets.UTF_8))
            require(value.keys().asSequence().toSet() == setOf("version", "id", "profile", "account", "generation", "identity"))
            val account = value.get("account")
            require(account is Int || account is Long)
            val index = (account as Number).toLong()
            require(index in 0..0xffffffffL && value.get("generation") == 0)
            require(value.get("version") == if (index == 0L) 1 else 2)
            val id = UUID.fromString(value.getString("id"))
            require(id.toString() == value.getString("id"))
            return QuantumCreationRecord(id, QuantumNetworkProfile.parse(value.getJSONObject("profile")),
                WalletIdentity.quantumFromBase64(value.getString("identity"))).also {
                require(it.identity.wallet.walletId == index) { "Enrollment derivation differs from the birth wallet ID" }
            }
        }
    }
}
