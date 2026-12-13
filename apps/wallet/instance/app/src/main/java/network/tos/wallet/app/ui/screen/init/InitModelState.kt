package network.tos.wallet.app.ui.screen.init

import android.graphics.Color
import network.tos.blockchain.TosV1Mnemonic
import network.tos.blockchain.ton.contract.SelfPayContract
import android.os.Parcel
import android.os.Parcelable
import androidx.lifecycle.SavedStateHandle
import network.tos.blockchain.ton.extensions.hex
import network.tos.blockchain.ton.extensions.publicKeyFromHex
import network.tos.extensions.readBooleanCompat
import network.tos.extensions.writeBooleanCompat
import network.tos.ledger.ton.LedgerConnectData
import network.tos.wallet.app.ui.screen.init.list.AccountItem
import network.tos.wallet.api.entity.AccountDetailsEntity
import network.tos.wallet.data.account.Wallet
import network.tos.wallet.data.account.entities.WalletEntity
import kotlinx.coroutines.flow.filterNotNull
import org.ton.api.pub.PublicKeyEd25519

class InitModelState(private val savedStateHandle: SavedStateHandle) {

    data class PublicKey(
        val new: Boolean = false,
        val publicKey: PublicKeyEd25519
    ): Parcelable {

        constructor(parcel: Parcel) : this(
            parcel.readBooleanCompat(),
            parcel.readString()!!.publicKeyFromHex()
        )

        override fun writeToParcel(parcel: Parcel, flags: Int) {
            parcel.writeBooleanCompat(new)
            parcel.writeString(publicKey.hex())
        }

        override fun describeContents(): Int {
            return 0
        }

        companion object CREATOR : Parcelable.Creator<PublicKey> {
            override fun createFromParcel(parcel: Parcel) = PublicKey(parcel)
            override fun newArray(size: Int): Array<PublicKey?> = arrayOfNulls(size)
        }
    }

    companion object {
        private const val PASSCODE_KEY = "passcode"
        private const val LABEL_KEY = "label"
        private const val WATCH_ACCOUNT_KEY = "watch_account"
        private const val MNEMONIC_KEY = "mnemonic"
        private const val ACCOUNTS = "accounts"
        private const val PUBLIC_KEY = "public_key"
        private const val LEDGER_CONNECT_DATA = "ledger_connect_data"
        private const val ENABLE_PUSH_KEY = "enable_push"
        private const val KEYSTONE_KEY = "keystone"
        private const val WORDS_COUNT_KEY = "words_count"
    }

    val labelFlow = savedStateHandle.getStateFlow<Wallet.Label?>(LABEL_KEY, null).filterNotNull()

    var quantumCreationId: String?
        get() = savedStateHandle["quantum_creation_id"]
        set(value) = savedStateHandle.set("quantum_creation_id", value)

    var creationContract: SelfPayContract
        get() = savedStateHandle.get<String>("quantum_creation_contract")?.let { SelfPayContract.valueOf(it) }
            ?: SelfPayContract.V1
        set(value) = savedStateHandle.set("quantum_creation_contract", value.name)

    var quantumRecovery: Boolean
        get() = savedStateHandle["quantum_recovery"] ?: false
        set(value) = savedStateHandle.set("quantum_recovery", value)

    var quantumRecoveryPhraseConfirmed: Boolean
        get() = savedStateHandle["quantum_recovery_phrase_confirmed"] ?: false
        set(value) = savedStateHandle.set("quantum_recovery_phrase_confirmed", value)

    var passcode: String?
        get() = savedStateHandle[PASSCODE_KEY]
        set(value) = savedStateHandle.set(PASSCODE_KEY, value)

    var wordsCount: Int
        get() = savedStateHandle[WORDS_COUNT_KEY] ?: 24
        set(value) = savedStateHandle.set(WORDS_COUNT_KEY, value)

    var label: Wallet.Label?
        get() = savedStateHandle[LABEL_KEY]
        set(value) = savedStateHandle.set(LABEL_KEY, value)

    val isEmptyName: Boolean
        get() = label == null || label?.name.isNullOrBlank()

    var watchAccount: AccountDetailsEntity?
        get() = savedStateHandle[WATCH_ACCOUNT_KEY]
        set(value) = savedStateHandle.set(WATCH_ACCOUNT_KEY, value)

    var mnemonicProfile: TosV1Mnemonic.Profile?
        get() = savedStateHandle.get<String>("mnemonic_profile")?.let { TosV1Mnemonic.Profile.valueOf(it) }
        set(value) = savedStateHandle.set("mnemonic_profile", value?.name)

    var mnemonic: List<String>?
        get() = savedStateHandle[MNEMONIC_KEY]
        set(value) = savedStateHandle.set(MNEMONIC_KEY, value)

    var accounts: List<AccountItem>?
        get() = savedStateHandle[ACCOUNTS]
        set(value) = savedStateHandle.set(ACCOUNTS, value)

    var publicKey: PublicKey?
        get() {
            return savedStateHandle.get<PublicKey>(PUBLIC_KEY)
        }
        set(value) = savedStateHandle.set(PUBLIC_KEY, value)

    var ledgerConnectData: LedgerConnectData?
        get() = savedStateHandle[LEDGER_CONNECT_DATA]
        set(value) = savedStateHandle.set(LEDGER_CONNECT_DATA, value)

    var enablePush: Boolean
        get() = savedStateHandle[ENABLE_PUSH_KEY] ?: false
        set(value) = savedStateHandle.set(ENABLE_PUSH_KEY, value)

    var keystone: WalletEntity.Keystone?
        get() = savedStateHandle[KEYSTONE_KEY]
        set(value) = savedStateHandle.set(KEYSTONE_KEY, value)

}
