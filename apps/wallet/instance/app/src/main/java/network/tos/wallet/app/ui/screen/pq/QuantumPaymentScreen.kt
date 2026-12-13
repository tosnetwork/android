package network.tos.wallet.app.ui.screen.pq

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import network.tos.blockchain.ton.TonAddressTags
import network.tos.blockchain.ton.contract.QuantumAuthRole
import network.tos.blockchain.ton.contract.SelfPayContract
import network.tos.blockchain.ton.contract.QuantumPaymentIntent
import network.tos.wallet.app.R
import network.tos.wallet.app.BuildConfig
import network.tos.wallet.app.ui.base.BaseWalletVM
import network.tos.wallet.app.ui.base.WalletContextScreen
import network.tos.wallet.data.account.AccountRepository
import network.tos.wallet.data.account.entities.WalletEntity
import network.tos.wallet.data.account.pq.*
import network.tos.wallet.data.passcode.PasscodeManager
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.ton.block.AddrStd
import uikit.navigation.NavigationActivity
import java.math.BigInteger
import java.text.DateFormat
import java.util.Date

/** Actual Quantum route. It never enters the classical Ed25519 send/sign screen.
 * Sign/send remain governed by the wallet's product availability gate.
 */
class QuantumPaymentScreen(wallet: WalletEntity) : WalletContextScreen(R.layout.fragment_pq_wallets, wallet) {
    override val fragmentName = "QuantumPaymentScreen"
    override val viewModel: BaseWalletVM.EmptyViewViewModel by viewModel()
    private val accounts: AccountRepository by inject()
    private val passcodes: PasscodeManager by inject()
    private lateinit var layout: LinearLayout
    private lateinit var recipient: EditText
    private lateinit var amount: EditText
    private lateinit var attachment: EditText
    private lateinit var comment: EditText
    private lateinit var rescue: CheckBox
    private lateinit var bounce: CheckBox
    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var review: Button
    private lateinit var sign: Button
    private lateinit var submit: Button
    private lateinit var refreshQuote: Button
    private lateinit var recoverQuote: Button
    private lateinit var verify: Button
    private lateinit var older: Button
    private lateinit var configureRpc: Button
    private lateinit var discard: Button
    private lateinit var endAuthorization: Button
    private lateinit var newPayment: Button
    private lateinit var localHistory: TextView
    private var operation: Job? = null
    // Debug-only class/frames for bounded test diagnostics; never messages or input values.
    private var diagnosticFailureStack: String? = null
    private var authenticating = false
    private var prepared: QuantumPreparedPayment? = null
    private var quote: QuantumPaymentQuote? = null
    private var pending: QuantumPaymentOutbox.Entry? = null
    private var cursor: QuantumPaymentOutcomeReader.Cursor? = null
    private var journalLoaded = false
    private var retiring = false
    private var ended = false
    private var receipt: QuantumPaymentOutcomeReader.Receipt? = null
    private var serial = 0L
    private val selectedTokenMaster: String? get() = arguments?.getString("token_master")

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        require(wallet.isQuantum)
        layout = view.findViewById(R.id.pq_content)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            target.setPadding(0, bars.top, 0, bars.bottom); insets
        }
        label("Quantum payment")
        label("${wallet.label.name}\n${wallet.address}")
        recipient = input("Recipient wallet address", "quantum.payment.recipient").apply { setText(arguments?.getString("recipient")) }
        amount = input("Amount (TOS)", "quantum.payment.amount").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(arguments?.getString("amount"))
        }
        attachment = input("TOS attached for Token execution", "quantum.payment.attachment").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("0.1")
        }
        comment = input("Comment (optional)", "quantum.payment.comment").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; setText(arguments?.getString("comment"))
        }
        bounce = CheckBox(requireContext()).apply { text = "Bounce if the recipient cannot accept"; contentDescription = "quantum.payment.bounce" }
        layout.addView(bounce)
        rescue = CheckBox(requireContext()).apply {
            text = getString(R.string.quantum_payment_use_rescue)
            contentDescription = "quantum.payment.useRescue"
            visibility = if (wallet.quantumIdentity?.wallet?.initialAuthority?.contract in
                setOf(SelfPayContract.V2, SelfPayContract.V3)) View.VISIBLE else View.GONE
        }
        layout.addView(rescue)
        status = label("Loading pending payment…", "quantum.payment.status")
        details = label("", "quantum.payment.details")
        review = button("Review payment", "quantum.payment.review") { prepare() }
        sign = button("Sign and estimate locally", "quantum.payment.sign") { authorize() }
        submit = button("Confirm fee and send", "quantum.payment.submit") { send() }
        refreshQuote = button("Refresh estimate for the same message", "quantum.payment.refreshQuote") { refreshEstimate() }
        recoverQuote = button("Re-estimate saved signed message", "quantum.payment.recoverQuote") { estimateSaved() }
        verify = button("Verify payment result", "quantum.payment.verify") { outcome(false) }
        older = button("Check older transactions", "quantum.payment.older") { outcome(true) }
        configureRpc = button("Configure TOS node", "quantum.payment.configureRpc") {
            navigation?.add(network.tos.wallet.app.ui.screen.settings.main.SettingsScreen.newInstance(wallet, "quantum-payment"))
        }.apply { visibility = View.GONE }
        discard = button("Discard unsigned request", "quantum.payment.discard") { discardUnsigned() }
        endAuthorization = button("Verify expiry and end this authorization", "quantum.payment.end") { endExpired() }
        newPayment = button("Start another payment", "quantum.payment.new") { startAnotherPayment() }
        button("Reload pending payment", "quantum.payment.reload") { loadJournal() }
        if (BuildConfig.DEBUG) {
            button("Secure recovered wallet", "quantum.payment.recovery") { navigation?.add(QuantumRecoveryControlScreen(wallet)) }
        }
        button("Show local authorization history", "quantum.payment.localHistory") { showLocalHistory() }
        localHistory = label("", "quantum.payment.localHistory.details")
        button("Close", "quantum.payment.close") { finish() }
        render(); loadJournal()
    }
    override fun onResume() {
        super.onResume()
        if (::layout.isInitialized && operation?.isActive != true && journalLoaded) loadJournal()
    }
    override fun onPause() {
        // The existing passcode screen may cover this screen; its successful
        // return must still be followed by freshness and availability checks.
        if (!authenticating) {
            serial++; operation?.cancel(); operation = null; prepared = null; quote = null; cursor = null; receipt = null
        }
        super.onPause()
    }
    override fun onHiddenChanged(hidden: Boolean) {
        if (hidden && !authenticating) {
            serial++; operation?.cancel(); operation = null; prepared = null; quote = null; cursor = null; receipt = null
        }
        super.onHiddenChanged(hidden)
    }
    override fun onDestroyView() { diagnosticFailureStack = null; serial++; operation?.cancel(); operation = null; super.onDestroyView() }
    private fun label(text: String, id: String? = null): TextView = TextView(requireContext()).apply {
        this.text = text; textSize = 17f; setPadding(0, 12, 0, 12); contentDescription = id
        this@QuantumPaymentScreen.layout.addView(this)
    }
    private fun input(hint: String, id: String): EditText = EditText(requireContext()).apply {
        this.hint = hint; contentDescription = id; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        this@QuantumPaymentScreen.layout.addView(this)
    }
    private fun button(text: String, id: String, action: () -> Unit): Button = Button(requireContext()).apply {
        this.text = text; contentDescription = id; isAllCaps = false
        setOnClickListener { if (operation?.isActive != true) action() }; this@QuantumPaymentScreen.layout.addView(this)
    }
    private fun run(message: String, body: suspend () -> Unit) {
        if (operation?.isActive == true) return
        val tag = ++serial
        diagnosticFailureStack = null
        status.text = message
        operation = viewLifecycleOwner.lifecycleScope.launch {
            try { body() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (BuildConfig.DEBUG) diagnosticFailureStack =
                    (error.javaClass.name + "\n" + error.stackTrace.take(16).joinToString("\n")).take(8192)
                if (isAdded && serial == tag) {
                    status.text = if (error.message == "Original authorization is not proven strictly expired")
                        "The original authorization has not been proven expired. Quote expiry and the local clock cannot end it. Reload and verify again after fresh shard time passes its original deadline."
                    else "Unable to complete this step. Reload to verify the saved authorization and retirement state before trying again."
                    journalLoaded = false; prepared = null; quote = null; cursor = null
                }
            } finally { if (serial == tag && isAdded) { operation = null; render() } }
        }
        render()
    }
    private fun loadJournal() = run("Loading the original authorization…") {
        val stored = accounts.quantumRetirementEntry(wallet)
        val recovering = accounts.quantumRetirementStatus(wallet).recovering
        // A durable end can finish while this view is paused/cancelled. Local records only restore
        // the UI consent gate; they never authorize deleting or releasing an active entry.
        val records = if (stored == null) accounts.quantumLocalPaymentHistory(wallet) else emptyList()
        currentCoroutineContext().ensureActive()
        pending = stored; retiring = recovering; journalLoaded = true; prepared = null; quote = null; cursor = null; receipt = null
        configureRpc.visibility = View.GONE
        if (stored == null) {
            ended = ended || records.any { it.state == QuantumAuthorizationRetirement.State.RELEASE_COMPLETED }
            if (ended) { clearIntent(); localHistory.text = historyText(records) }
            details.text = ""; status.text = if (ended) "The old authorization ended. Choose Start another payment to enter a new intent."
                else if (wallet.isQuantumSelfPayAvailable) "Enter a payment to review." else "Quantum payment signing is not available yet."
        }
        else {
            val intent = stored.intent
            recipient.setText(recipientAddress(intent))
            amount.setText(intent.tokenTransfer?.let { network.tos.blockchain.ton.contract.TokenAmount.format(it.units, it.decimals) } ?: tosInput(intent.amount))
            intent.tokenTransfer?.let { attachment.setText(tosInput(it.attachedTos)) }
            comment.setText(intent.comment)
            bounce.isChecked = intent.bounce
            rescue.isChecked = stored.role == QuantumAuthRole.RESCUE
            details.text = summary(intent) + "\nSigning role: ${stored.role.name}\nAuthorization: ${stored.id}\nStatus: ${stored.phase.name.lowercase()}\nOriginal authorization deadline: ${time(stored.deadline)}"
            status.text = if (recovering) "Ending this authorization was interrupted. Verify its original expiry to finish safely; no new payment can be signed yet."
                else if (stored.signedBOC == null) "Signing may have been interrupted. This authorization remains reserved."
                else "Payment outcome is unverified. Verify the original message; a relay response is not a receipt."
            if (!recovering && stored.signedBOC != null) {
                try {
                    readPaymentOutcome(continueHistory = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    status.text = "Payment result could not be verified. The saved authorization remains unchanged; verify again when connected."
                    configureRpc.visibility = View.VISIBLE
                }
            }
        }
    }
    private val depositIntent by lazy {
        arguments?.getString("privacy_deposit")?.let { QuantumPaymentIntent.decode(it) }?.also {
            checkNotNull(it.privacyDepositPrincipal)
        }
    }

    private fun prepare() {
        if (!journalLoaded || pending != null || ended) return
        depositIntent?.let { intent ->
            run("Verifying the wallet and privacy deposit…") { prepareIntent(intent) }
            return
        }
        val address = try {
            val addressText = recipient.text.toString().trim()
            val address = AddrStd.parse(addressText)
            val tags = TonAddressTags.of(addressText)
            require(tags.isTestnet != true || wallet.testnet) { "Test-only address on a main network wallet" }
            if (tags.userFriendly) bounce.isChecked = tags.isBounceable
            address
        } catch (_: Exception) {
            status.text = "Use a full recipient wallet address on the selected network."
            return
        }
        val amountText = amount.text.toString().trim()
        val attachmentText = attachment.text.toString().trim()
        val commentText = comment.text.toString()
        val bounceValue = bounce.isChecked
        run("Verifying the wallet and payment intent…") {
            val intent = try {
                val master = selectedTokenMaster
                if (master == null) QuantumPaymentIntent(address, QuantumPaymentIntent.parseTos(amountText), bounceValue, commentText)
                else {
                    val token = accounts.readQuantumAssets(wallet).tokens.singleOrNull { it.master == master }
                        ?: error("Token balance could not be verified; refresh the asset list")
                    val decimals = checkNotNull(token.decimals) { "Token precision is unavailable" }
                    check(decimals == arguments?.getString("token_decimals")?.toIntOrNull()) { "Token precision changed; refresh the asset list" }
                    val units = network.tos.blockchain.ton.contract.TokenAmount.parse(amountText, decimals)
                    check(units <= token.units) { "Insufficient Token balance" }
                    val query = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
                    QuantumPaymentIntent(network.tos.blockchain.ton.contract.QuantumTokenTransferIntent(
                        checkNotNull(wallet.quantumIdentity).address, AddrStd.parse(master), AddrStd.parse(token.wallet),
                        address, units, decimals, BigInteger(1, query), QuantumPaymentIntent.parseTos(attachmentText)))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                status.text = if (selectedTokenMaster != null) "Token payment could not be prepared. Verify the Token balance, precision, positive amount and attached TOS, then retry."
                    else "Enter a positive TOS amount with at most nine decimal places and a comment up to 4096 UTF-8 bytes."
                return@run
            }
            prepareIntent(intent)
        }
    }

    private suspend fun prepareIntent(intent: QuantumPaymentIntent) {
        val role = if (rescue.isChecked) QuantumAuthRole.RESCUE else QuantumAuthRole.PRIMARY
        val result = try {
            accounts.prepareQuantumPayment(wallet, intent, role)
        } catch (admission: QuantumNetworkAdmissionException) {
            currentCoroutineContext().ensureActive()
            status.text = admission.message
            return
        } catch (_: QuantumInsufficientBalanceException) {
            currentCoroutineContext().ensureActive()
            status.text = if (intent.tokenTransfer != null) "Insufficient TOS for this attachment before sender fees. Fund TOS or review a smaller attachment."
                else "Insufficient balance for this amount before network fees. Enter a smaller amount and review again."
            return
        }
        currentCoroutineContext().ensureActive()
        prepared = result
        details.text = summary(intent) + "\nSigning role: ${role.name}\nOriginal authorization deadline: ${time(result.expiresAt)}" +
            if (prepared!!.requiresDeployment) "\nThe first payment also deploys this wallet using its balance." else ""
        status.text = if (intent.tokenTransfer != null) "Review the Token master, recipient, amount, raw units and attached TOS. Token execution uses the attachment; unused TOS may return separately. Signing and estimation do not broadcast."
            else "Review the exact recipient, amount, bounce setting and comment. Signing and estimation do not broadcast."
    }
    private fun authorize() {
        val payment = prepared ?: return
        if (!wallet.isQuantumSelfPayAvailable || pending != null) return
        run("Authenticate to sign this exact payment for local estimation…") {
            authenticating = true
            val accepted = try { passcodes.confirmation(requireActivity() as NavigationActivity, "Sign and estimate this Quantum payment") }
                finally { authenticating = false }
            currentCoroutineContext().ensureActive()
            if (!accepted) { status.text = "Authentication cancelled. Nothing was broadcast."; return@run }
            check(wallet.isQuantumSelfPayAvailable)
            quote = accounts.authorizeQuantumPayment(wallet, payment)
            pending = accounts.pendingQuantumPayment(wallet)
            currentCoroutineContext().ensureActive()
            showQuote(checkNotNull(quote))
        }
    }
    private fun showQuote(value: QuantumPaymentQuote) {
        val entry = checkNotNull(pending)
        val deadline = entry.deadline
        val fees = if (value.intent.tokenTransfer != null) "\nSender wallet fee estimate: ${format(value.estimatedFee)}\nInitial TOS debit including attachment: ${format(value.estimatedDebit)}\nTOS balance after sender execution: ${format(value.estimatedBalance)}"
            else "\nEstimated fee: ${format(value.estimatedFee)}\nEstimated total debit: ${format(value.estimatedDebit)}\nEstimated remaining balance: ${format(value.estimatedBalance)}"
        details.text = summary(value.intent) + "\nSigning role: ${entry.role.name}" + fees + "\nFee quote expires: ${time(value.expiresAt)}\nOriginal authorization deadline: ${time(deadline)}"
        status.text = "Estimated fees can change. Confirm this displayed estimate to broadcast the exact signed message."
    }
    private fun send() {
        val value = quote ?: return
        if (!wallet.isQuantumSelfPayAvailable) return
        run("Saving fee confirmation and submitting the original message…") {
            try { accounts.submitQuantumPayment(wallet, value) }
            finally { quote = null; prepared = null }
            pending = accounts.pendingQuantumPayment(wallet)
            status.text = "Message submitted. Payment outcome remains unverified; verify it from authenticated transactions."
        }
    }
    private fun refreshEstimate() {
        val value = quote ?: return
        if (!wallet.isQuantumSelfPayAvailable) return
        run("Re-estimating the same signed message…") { quote = accounts.refreshQuantumPayment(wallet, value); showQuote(checkNotNull(quote)) }
    }
    private fun estimateSaved() {
        if (!wallet.isQuantumSelfPayAvailable || pending?.phase != QuantumPaymentOutbox.Phase.SIGNED) return
        run("Authenticate to re-estimate the original signed message…") {
            authenticating = true
            val accepted = try { passcodes.confirmation(requireActivity() as NavigationActivity, "Re-estimate saved Quantum payment") }
                finally { authenticating = false }
            currentCoroutineContext().ensureActive()
            if (!accepted) { status.text = "Authentication cancelled."; return@run }
            check(wallet.isQuantumSelfPayAvailable)
            quote = accounts.estimatePendingQuantumPayment(wallet)
            pending = accounts.pendingQuantumPayment(wallet)
            currentCoroutineContext().ensureActive()
            showQuote(checkNotNull(quote))
        }
    }
    private fun outcome(continueHistory: Boolean) {
        if (pending?.signedBOC == null || (continueHistory && cursor == null)) return
        run("Verifying the original message in authenticated history…") {
            try {
                readPaymentOutcome(continueHistory)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                status.text = "Payment result could not be verified. The saved authorization remains unchanged; configure the TOS node or retry when connected."
                configureRpc.visibility = View.VISIBLE
            }
        }
    }

    private suspend fun readPaymentOutcome(continueHistory: Boolean) {
        val entry = checkNotNull(pending)
        val page = accounts.readQuantumRetirementOutcome(wallet, if (continueHistory) cursor else null)
        currentCoroutineContext().ensureActive()
        check(page.operationId == entry.id)
        configureRpc.visibility = View.GONE
        cursor = page.next
        val observedReceipt = page.receipt
        receipt = observedReceipt
        status.text = when {
            observedReceipt?.outcome == QuantumPaymentOutcomeReader.Outcome.SenderSent -> sentText(entry.intent)
            observedReceipt != null -> "The request was included, but this transaction does not confirm the exact transfer."
            page.authorizationExpired -> "The authorization has expired. The payment outcome is still unverified."
            else -> "No matching payment found in this page. The outcome remains unverified."
        }
        observedReceipt?.let {
            details.text = summary(entry.intent) + "\nTransaction: ${it.transactionHash}\nLogical time: ${it.logicalTime}\nOriginal authorization deadline: ${time(entry.deadline)}"
        }
    }
    private fun endExpired() {
        val entry = pending ?: return
        AlertDialog.Builder(requireContext()).setTitle("Verify expiry and end this authorization?")
            .setMessage("Original deadline: ${time(entry.deadline)}. A fresh authenticated shard proof must be strictly later. If the payment result is unverified, ending the old authorization does not mean the payment failed or that no funds moved. Nothing is signed or broadcast. A new payment requires a separate decision.")
            .setNegativeButton("Keep", null).setPositiveButton("Verify and end") { _, _ ->
                run("Verifying original expiry and saving the final local record…") {
                    prepared = null; quote = null; cursor = null
                    val completed = accounts.endExpiredQuantumAuthorization(wallet, entry.id, receipt)
                    currentCoroutineContext().ensureActive()
                    pending = null; retiring = false; receipt = null; journalLoaded = true; ended = true
                    clearIntent()
                    details.text = "Ended authorization: ${completed.operationId}\n" + resultText(completed)
                    status.text = "The old authorization has ended. Start another payment only if you explicitly want a new transfer."
                    localHistory.text = historyText(accounts.quantumLocalPaymentHistory(wallet))
                }
            }.show()
    }
    private fun startAnotherPayment() {
        if (!journalLoaded || pending != null || !ended) return
        ended = false; prepared = null; quote = null; receipt = null; cursor = null
        clearIntent()
        details.text = ""; status.text = "Enter a new payment and review it explicitly."
        render()
    }
    private fun clearIntent() { rescue.isChecked = false; recipient.setText(""); amount.setText(""); attachment.setText("0.1"); comment.setText(""); bounce.isChecked = false }
    private fun showLocalHistory() = run("Loading saved local authorization records…") {
        localHistory.text = historyText(accounts.quantumLocalPaymentHistory(wallet))
        status.text = "These are saved local records. They do not re-authenticate the current chain or prove recipient credit."
    }
    private fun historyText(records: List<QuantumAuthorizationRetirement.Summary>): String =
        if (records.isEmpty()) "No saved local authorization records."
        else "Local authorization history (up to 64 saved records):\n\n" + records.joinToString("\n\n") {
            "${it.operationId}\n${if (it.intent.tokenTransfer != null) summary(it.intent) else "${format(it.intent.amount)} to ${recipientAddress(it.intent)}"}\n${resultText(it)}\n" +
                (if (it.state == QuantumAuthorizationRetirement.State.RELEASE_COMPLETED) "Retirement completed locally." else "Retirement pending; the authorization remains blocked.") +
                (it.transactionHash?.let { hash -> "\nSender transaction: $hash" } ?: "")
        }
    private fun resultText(record: QuantumAuthorizationRetirement.Summary): String = when (record.result) {
        QuantumAuthorizationRetirement.Result.SENT -> sentText(record.intent)
        QuantumAuthorizationRetirement.Result.INCLUDED_WITHOUT_EXACT_TRANSFER -> "The request was included; the exact transfer was not confirmed (${record.reason}). This does not prove that no funds moved."
        QuantumAuthorizationRetirement.Result.EXPIRED_UNVERIFIED -> "Expired; payment outcome unverified."
    }
    private fun time(seconds: Long) = DateFormat.getDateTimeInstance().format(Date(seconds * 1000))
    private fun discardUnsigned() {
        val entry = pending ?: return
        if (entry.phase != QuantumPaymentOutbox.Phase.RESERVED) return
        AlertDialog.Builder(requireContext()).setTitle("Discard this unsigned request?")
            .setMessage("Only an authorization that has never reached signing can be discarded.")
            .setNegativeButton("Keep", null).setPositiveButton("Discard") { _, _ ->
                run("Discarding the unsigned request…") {
                    accounts.cancelUnsignedQuantumPayment(wallet, entry.id); pending = null; journalLoaded = true
                    details.text = ""; status.text = "Unsigned request discarded."
                }
            }.show()
    }
    private fun render() {
        if (!::review.isInitialized) return
        val idle = operation?.isActive != true
        val editing = idle && journalLoaded && pending == null && prepared == null && !ended
        val tokenMode = selectedTokenMaster != null || pending?.intent?.tokenTransfer != null || prepared?.intent?.tokenTransfer != null
        amount.hint = if (tokenMode) "Token amount" else "Amount (TOS)"
        attachment.visibility = if (tokenMode) View.VISIBLE else View.GONE
        comment.visibility = if (tokenMode) View.GONE else View.VISIBLE
        bounce.visibility = if (tokenMode) View.GONE else View.VISIBLE
        for (field in listOf(recipient, amount, attachment, comment)) field.isEnabled = editing && depositIntent == null
        rescue.isEnabled = editing
        bounce.isEnabled = editing && !tokenMode && depositIntent == null
        review.isEnabled = editing
        sign.isEnabled = idle && wallet.isQuantumSelfPayAvailable && prepared != null && pending == null
        submit.isEnabled = idle && wallet.isQuantumSelfPayAvailable && quote != null
        refreshQuote.isEnabled = idle && wallet.isQuantumSelfPayAvailable && quote != null
        recoverQuote.isEnabled = idle && !retiring && wallet.isQuantumSelfPayAvailable && quote == null && pending?.phase == QuantumPaymentOutbox.Phase.SIGNED
        verify.isEnabled = idle && pending?.signedBOC != null
        older.isEnabled = idle && cursor != null
        configureRpc.isEnabled = idle && !retiring && pending?.signedBOC != null
        discard.isEnabled = idle && !retiring && pending?.phase == QuantumPaymentOutbox.Phase.RESERVED
        endAuthorization.isEnabled = idle && journalLoaded && pending != null
        newPayment.isEnabled = idle && journalLoaded && pending == null && ended
    }
    private fun format(value: BigInteger) = checkNotNull(QuantumHistoryTransaction.formatNano(value.toString()))
    private fun tosInput(value: BigInteger) = format(value).removeSuffix(" TOS")
    private fun sentText(intent: QuantumPaymentIntent) = when {
        intent.privacyDepositPrincipal != null ->
            "The wallet sent the exact deposit request. Refresh the privacy balance to check pool credit."
        intent.tokenTransfer != null ->
            "The wallet sent the exact Token transfer request. Recipient credit has not been verified."
        else -> "The wallet sent the exact transfer. Recipient credit is a separate observation."
    }
    private fun recipientAddress(intent: QuantumPaymentIntent) = (intent.tokenTransfer?.recipient ?: intent.recipient).toString(
        userFriendly = true, bounceable = intent.bounce, testOnly = wallet.testnet,
    )
    private fun summary(intent: QuantumPaymentIntent): String {
        intent.privacyDepositPrincipal?.let { principal ->
            return "Network global ID: ${wallet.networkGlobalId}\nPrivacy pool: ${recipientAddress(intent)}\nDeposit principal: ${format(principal)}" +
                "\nPool fee: ${format(intent.amount - principal)}\nAttached value: ${format(intent.amount)}\nRoute: configured TOS node"
        }
        val token = intent.tokenTransfer ?: return "Recipient: ${recipientAddress(intent)}\nAmount: ${format(intent.amount)}\nBounce: ${if (intent.bounce) "yes" else "no"}\nComment: ${intent.comment ?: "(none)"}"
        fun raw(address: org.ton.block.AddrStd) = "${address.workchainId}:" + address.address.toByteArray().joinToString("") { "%02x".format(it.toInt() and 255) }
        return "Token master: ${raw(token.master)}\nRecipient: ${recipientAddress(intent)}\nToken amount: ${network.tos.blockchain.ton.contract.TokenAmount.format(token.units, token.decimals)}\nRaw Token units: ${token.units}\nSender Token wallet: ${raw(token.wallet)}\nAttached TOS: ${format(token.attachedTos)}\nForwarded TOS: ${format(token.forwardTos)}\nQuery ID: ${token.queryId}"
    }
    companion object {
        fun newDepositInstance(wallet: WalletEntity, intent: QuantumPaymentIntent) =
            newInstance(wallet, intent.recipient.toString(), intent.amount).apply {
                checkNotNull(intent.privacyDepositPrincipal)
                putStringArg("privacy_deposit", intent.encode())
            }

        fun newTokenInstance(wallet: WalletEntity, master: String, decimals: Int) = newInstance(wallet).apply {
            require(master.matches(Regex("0:[0-9a-f]{64}")))
            require(decimals in 0..255)
            putStringArg("token_master", master)
            putStringArg("token_decimals", decimals.toString())
        }
        fun newInstance(wallet: WalletEntity, recipient: String? = null, amountNano: BigInteger? = null, comment: String? = null) =
            QuantumPaymentScreen(wallet).apply {
                putStringArg("recipient", recipient); putStringArg("amount", amountNano?.let { QuantumHistoryTransaction.formatNano(it.toString())?.removeSuffix(" TOS") })
                putStringArg("comment", comment)
            }
    }
}
