package network.tos.wallet.app.ui.screen.init.step

import android.content.Context
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import network.tos.blockchain.ton.contract.SelfPayContract
import network.tos.wallet.app.R

@StringRes
internal fun SelfPayContract.descriptionResource(): Int = when (this) {
    SelfPayContract.V1 -> R.string.quantum_primary_44
    SelfPayContract.V3 -> R.string.quantum_primary_65
    SelfPayContract.V2 -> R.string.quantum_primary_87
}

internal fun chooseSelfPayContract(context: Context, onSelected: (SelfPayContract) -> Unit) {
    val contracts = listOf(SelfPayContract.V1, SelfPayContract.V3, SelfPayContract.V2)
    val descriptions = contracts.map { context.getString(it.descriptionResource()) }.toTypedArray()
    AlertDialog.Builder(context)
        .setTitle(R.string.quantum_choose_primary)
        .setItems(descriptions) { _, index -> onSelected(contracts[index]) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
