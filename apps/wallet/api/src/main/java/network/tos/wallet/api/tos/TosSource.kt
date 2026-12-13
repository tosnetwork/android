package network.tos.wallet.api.tos

import network.tos.blockchain.ton.extensions.base64
import network.tos.blockchain.ton.extensions.bocFromBase64
import network.tos.blockchain.ton.extensions.cellFromBase64
import network.tos.blockchain.ton.extensions.loadAddress
import network.tos.blockchain.ton.extensions.storeAddress
import network.tos.blockchain.ton.extensions.toAccountId
import network.tos.blockchain.ton.extensions.toRawAddress
import network.tos.blockchain.ton.contract.BaseWalletContract
import network.tos.blockchain.ton.contract.LegacyWalletCompatibility
import network.tos.wallet.api.withRetry
import network.tos.blockchain.ton.contract.NativeWalletCompatibility
import network.tos.blockchain.ton.contract.TosWalletV5R1Contract
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.ton.block.AddrStd
import org.ton.cell.Cell
import org.ton.cell.CellBuilder
import java.math.BigInteger

/** Recovery discovery hints, without any signing or balance-proof capability. */
data class TosRecoveryAssets(val tokens: Boolean, val nfts: Boolean, val complete: Boolean)

/** Ordinary cells from one strictly verified legacy account snapshot.
 * Only an explicitly empty uninitialized state has null code/data. */
data class TosLegacyWalletState(val seqno: Int, val code: Cell?, val data: Cell?) {
    val isActive: Boolean get() = code != null
}

/**
 * TosSource — high-level entry point for the data layer to reach the TOS node JSON-RPC.
 *
 * Design: each method documents the tonapi method it replaces.
 * - Methods a bare node can serve are implemented with real RPC calls
 *   (balance / seqno / send / fee estimate / runGetMethod / raw history).
 * - Token/NFT discovery uses the optional in-node wallet index. Recovery retains
 *   candidates when that index is unavailable or incomplete; discovery does not
 *   grant proof or signing authority. Other rich metadata still uses its own adapters.
 *
 * Usage: API.tos.getAccountState(addr). The base URL is resolved dynamically from
 * the user's RPC setting, falling back to the application default.
 */
class TosSource(
    private val httpClient: OkHttpClient,
    private val baseUrlProvider: (Boolean) -> String,
    private val apiKeyProvider: () -> String? = { null },
    private val endpointConfigProvider: ((Boolean) -> Pair<String, String?>)? = null,
) {

    val rpc = TosRpcClient(httpClient, baseUrlProvider, apiKeyProvider, endpointConfigProvider)

    /** One operation keeps one endpoint and credential even if settings change concurrently. */
    fun snapshot(testnet: Boolean = false): TosSource {
        val (endpoint, key) = endpointConfigProvider?.invoke(testnet)
            ?: (baseUrlProvider(testnet) to apiKeyProvider())
        return TosSource(httpClient, { endpoint }, { key })
    }

    // ---------------------------------------------------------------------
    // Chain state
    // ---------------------------------------------------------------------

    /** getMasterchainInfo — replaces LiteServerApi.getMasterchainInfo / health check. */
    fun getMasterchainInfo(testnet: Boolean = false): TosMasterchainInfo {
        return TosMasterchainInfo.fromJson(rpc.callObject("getMasterchainInfo", testnet = testnet))
    }

    /** Server time — replaces API.getServerTime / LiteServerApi.getRawTime.
     *  The bare JSON-RPC has no standalone getTime, so approximate with the
     *  masterchain sync_utime (TODO: use a dedicated getTime if the node exposes one). */
    fun getServerTime(testnet: Boolean = false): Int {
        val info = rpc.callObject("getAddressInformation", JSONObject().put("address", ZERO_ADDRESS), testnet)
        val utime = info.optLong("sync_utime")
        return if (utime > 0) utime.toInt() else (System.currentTimeMillis() / 1000).toInt()
    }

    // ---------------------------------------------------------------------
    // Current account state (available from a bare node)
    // ---------------------------------------------------------------------

    /** getAddressInformation — replaces AccountsApi.getAccount (balance / state / code / data). */
    fun getAccountState(address: String, testnet: Boolean = false, seqno: Int? = null): TosAccountState {
        val params = JSONObject().put("address", address)
        seqno?.let { params.put("seqno", it) }
        return TosAccountState.fromJson(rpc.callObject("getAddressInformation", params, testnet))
    }

    /** Recovery must not interpret malformed or missing account fields as known absence.
     * This remains ordinary RPC discovery, without proof or signing authority. */
    fun getRecoveryAccountState(address: String, testnet: Boolean = false): TosAccountState {
        val raw = rpc.callObject("getAddressInformation", JSONObject().put("address", address), testnet)
        val amount = raw.opt("balance") as? String
        require(amount != null && amount.isNotEmpty() && amount.length <= 37 &&
            amount.all { it in '0'..'9' } && amount.toBigInteger().bitLength() <= 120) {
            "Invalid recovery account balance"
        }
        require(raw.opt("state") in setOf("active", "frozen", "uninit", "uninitialized", "nonexist")) {
            "Invalid recovery account state"
        }
        return TosAccountState.fromJson(raw)
    }

    /** getWalletInformation — replaces WalletApi.getAccountSeqno + part of getAccountPublicKey. */
    fun getWalletInformation(address: String, testnet: Boolean = false): TosWalletInfo {
        val params = JSONObject().put("address", address)
        return TosWalletInfo.fromJson(rpc.callObject("getWalletInformation", params, testnet))
    }

    /** Only a node-confirmed uninitialized account has seqno zero.
     * Transport/authentication failures must never become a first-deployment request. */
    fun getSeqno(address: String, testnet: Boolean = false, walletContract: BaseWalletContract? = null): Int {
        val node = snapshot(testnet)
        if (walletContract is TosWalletV5R1Contract) {
            return node.readNativeWalletSeqno(address, testnet, walletContract)
        }
        if (walletContract != null && LegacyWalletCompatibility.isSupported(walletContract)) {
            return node.readLegacyWalletState(address, testnet, walletContract, allowUninitialized = true).seqno
        }
        val raw = node.rpc.callObject("getWalletInformation", JSONObject().put("address", address), testnet)
        // Only the explicit unsupported-active response enters compatibility.
        // Auth/transport failures and malformed recognized-wallet seqnos propagate.
        if (raw.opt("wallet") == false && raw.opt("account_state") == "active" &&
            raw.has("seqno") && raw.isNull("seqno")) {
            require(walletContract == null) { "Account does not match this wallet contract" }
            return node.readUnrecognizedWalletSeqno(address, testnet)
        }
        val info = TosWalletInfo.fromJson(raw)
        require(info.seqno >= 0) { "Invalid wallet sequence number" }
        require(info.isWallet || info.accountState in setOf("uninit", "uninitialized")) {
            "Account is not a supported wallet"
        }
        return info.seqno
    }

    private fun activeWalletCells(state: JSONObject): Pair<Cell, Cell> {
        require(state.get("state") == "active") { "Wallet account is not active" }
        val code = state.get("code") as? String ?: error("Missing wallet code")
        val data = state.get("data") as? String ?: error("Missing wallet data")
        require(code.isNotBlank() && data.isNotBlank()) { "Incomplete wallet state" }
        return code.bocFromBase64().roots.single() to data.bocFromBase64().roots.single()
    }

    private fun readNativeWalletSeqno(address: String, testnet: Boolean,
        expected: TosWalletV5R1Contract): Int {
        val requested = AddrStd.parse(address)
        require(expected.address == requested) { "Native wallet address mismatch" }
        val state = rpc.callObject("getAddressInformation", JSONObject().put("address", address), testnet)
        if (state.get("state") in setOf("uninit", "uninitialized")) {
            require(state.get("code") == "" && state.get("data") == "") { "Invalid native deployment state" }
            return 0
        }
        val (code, data) = activeWalletCells(state)
        return NativeWalletCompatibility.verifiedSeqno(requested, code, data)
    }

    private fun readUnrecognizedWalletSeqno(address: String, testnet: Boolean): Int {
        val state = rpc.callObject("getAddressInformation", JSONObject().put("address", address), testnet)
        val (code, data) = activeWalletCells(state)
        val requested = AddrStd.parse(address)
        return if (NativeWalletCompatibility.matchesCode(code)) {
            NativeWalletCompatibility.verifiedSeqno(requested, code, data)
        } else {
            LegacyWalletCompatibility.verifiedSeqno(requested, code, data)
        }
    }

    fun getLegacyWalletState(address: String, walletContract: BaseWalletContract,
        testnet: Boolean = false): TosLegacyWalletState {
        require(LegacyWalletCompatibility.isSupported(walletContract)) { "Unsupported legacy wallet contract" }
        return snapshot(testnet).readLegacyWalletState(address, testnet, walletContract, allowUninitialized = true)
    }

    private fun readLegacyWalletState(address: String, testnet: Boolean,
        expected: BaseWalletContract?, allowUninitialized: Boolean): TosLegacyWalletState {
        val requested = AddrStd.parse(address)
        expected?.let { require(it.address == requested) { "Legacy wallet address mismatch" } }
        val state = rpc.callObject("getAddressInformation", JSONObject().put("address", address), testnet)
        val status = state.get("state")
        if (status == "uninit" || status == "uninitialized") {
            require(allowUninitialized && expected != null &&
                state.get("code") == "" && state.get("data") == "") { "Invalid legacy deployment state" }
            return TosLegacyWalletState(0, null, null)
        }
        require(status == "active") { "Legacy wallet is not active" }
        val code = state.get("code") as? String ?: error("Missing legacy wallet code")
        val data = state.get("data") as? String ?: error("Missing legacy wallet data")
        require(code.isNotBlank() && data.isNotBlank()) { "Incomplete legacy wallet state" }
        // Compatibility must never choose the first of several attacker-supplied
        // roots. The profile verifier also requires ordinary code/data cells.
        val codeCell = code.bocFromBase64().roots.single()
        val dataCell = data.bocFromBase64().roots.single()
        val seqno = LegacyWalletCompatibility.verifiedSeqno(requested, codeCell, dataCell, expected)
        return TosLegacyWalletState(seqno, codeCell, dataCell)
    }

    /** Verify the very snapshot used to decide whether estimation needs sender
     * initialization. Frozen/unknown/malformed states must not become deployment. */
    fun estimateLegacyWalletFee(address: String, bodyBoc: String, walletContract: BaseWalletContract,
        testnet: Boolean = false): TosFees {
        val node = snapshot(testnet)
        val state = node.getLegacyWalletState(address, walletContract, testnet)
        return node.estimateFee(address, bodyBoc,
            if (state.isActive) null else walletContract.getCode().base64(),
            if (state.isActive) null else walletContract.getStateCell().base64(), testnet)
    }

    /** Discover the signed network identity and VM capabilities at one masterchain height. */
    fun getNetworkInfo(testnet: Boolean = false): TosNetworkInfo {
        val node = snapshot(testnet)
        val block = node.getMasterchainInfo(testnet).last ?: error("Missing masterchain block")
        return TosNetworkInfo.fromConfig(
            node.getConfigParam(19, block.seqno, testnet),
            node.getConfigParam(8, block.seqno, testnet),
        )
    }

    fun requireNetwork(expectedGlobalId: Int, testnet: Boolean = false): TosNetworkInfo =
        getNetworkInfo(testnet).also {
            require(it.globalId == expectedGlobalId) { "RPC network does not match this wallet" }
            it.requireNativeV5()
        }

    // ---------------------------------------------------------------------
    // Read-only contract calls (available from a bare node)
    // ---------------------------------------------------------------------

    /** runGetMethod — replaces BlockchainApi.execGetMethodForBlockchainAccount.
     *  Stack entries are [type, value]: num/cell/slice (see stack* helpers). */
    fun runGetMethod(
        address: String,
        method: String,
        stack: List<JSONArray> = emptyList(),
        testnet: Boolean = false,
        seqno: Int? = null,
    ): TosRunResult {
        val stackJson = JSONArray().apply { stack.forEach { put(it) } }
        val params = JSONObject()
            .put("address", address)
            .put("method", method)
            .put("stack", stackJson)
        seqno?.let { params.put("seqno", it) }
        return TosRunResult.fromJson(rpc.callObject("runGetMethod", params, testnet))
    }

    fun getConsensusBlock(testnet: Boolean = false): TosConsensusBlock =
        TosConsensusBlock.fromJson(rpc.callObject("getConsensusBlock", testnet = testnet))

    fun getConfigParam(param: Int, seqno: Int, testnet: Boolean = false): String {
        val result = rpc.callObject(
            "getConfigParam",
            JSONObject().put("param", param).put("seqno", seqno),
            testnet,
        )
        require(result.optString("@type") == "configInfo") { "invalid config response" }
        val config = result.optJSONObject("config") ?: error("missing config cell")
        require(config.optString("@type") == "tvm.cell") { "invalid config cell" }
        return config.getString("bytes")
    }

    fun resolveDnsWallet(name: String, testnet: Boolean = false): TosDnsEvidence =
        TosDnsResolver(this).resolveWallet(name, testnet)

    /**
     * W1 mitigation: resolve `.tos` through this node AND every independent node in
     * [corroborators], returning the evidence only if all agree on the wallet address and
     * resolver path (see [CorroboratingTosDns]). Use this on payment paths so a single
     * malicious/compromised/MITM'd endpoint cannot forge the destination address. When no
     * corroborators are configured this degrades to the single-source [resolveDnsWallet]; callers
     * on security-sensitive paths should treat the absence of corroborators as reduced assurance.
     */
    fun resolveDnsWalletCorroborated(
        name: String,
        corroborators: List<TosSource>,
        testnet: Boolean = false,
    ): TosDnsEvidence =
        if (corroborators.isEmpty()) {
            resolveDnsWallet(name, testnet)
        } else {
            CorroboratingTosDns(listOf(this) + corroborators).resolveWallet(name, testnet)
        }

    fun inspectDnsDomain(
        name: String,
        testnet: Boolean = false,
        now: Long = System.currentTimeMillis() / 1000,
    ): TosDnsDomainState = TosDnsResolver(this).inspectDomain(name, testnet, now)

    // ---------------------------------------------------------------------
    // Send / fee estimate (available from a bare node)
    // ---------------------------------------------------------------------

    /** sendBocReturnHash — replaces BlockchainApi.sendBlockchainMessage / LiteServerApi.sendRawMessage. */
    fun sendBoc(bocBase64: String, testnet: Boolean = false): TosSendResult {
        val params = JSONObject().put("boc", bocBase64)
        return TosSendResult.fromJson(rpc.callObject("sendBocReturnHash", params, testnet))
    }

    fun sendBocForNetwork(bocBase64: String, expectedGlobalId: Int, testnet: Boolean = false): TosSendResult {
        val node = snapshot(testnet)
        node.requireNetwork(expectedGlobalId, testnet)
        return node.sendBoc(bocBase64, testnet)
    }

    /** estimateFee — replaces the fee part of EmulationApi (full event-level emulate
     *  needs indexing/parsing; see the TODO below). */
    fun estimateFee(
        address: String,
        bodyBoc: String,
        initCodeBoc: String? = null,
        initDataBoc: String? = null,
        testnet: Boolean = false,
    ): TosFees {
        val params = JSONObject()
            .put("address", address)
            .put("body", bodyBoc)
        initCodeBoc?.let { params.put("init_code", it) }
        initDataBoc?.let { params.put("init_data", it) }
        return TosFees.fromJson(rpc.callObject("estimateFee", params, testnet))
    }

    // ---------------------------------------------------------------------
    // Raw transaction history (available from a bare node, but raw —
    // parsed into AccountEvent by TosEventMapper)
    // ---------------------------------------------------------------------

    /** getTransactions — partially replaces AccountsApi.getAccountEvents
     *  (returns raw transactions, parsed client-side). */
    fun getTransactions(
        address: String,
        limit: Int = 20,
        beforeLt: Long? = null,
        hash: String? = null,
        testnet: Boolean = false,
    ): List<TosRawTransaction> {
        val params = JSONObject()
            .put("address", address)
            .put("limit", limit)
        beforeLt?.let { params.put("lt", it.toString()) }
        hash?.let { params.put("hash", it) }
        val array = rpc.callArray("getTransactions", params, testnet)
        return (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { TosRawTransaction.fromJson(it) }
        }
    }

    /** A changed nonce can belong to another device. Only the exact external BOC
     * root hash and a successful send receipt confirm this payment. StateInit is
     * part of this hash; a normalized body/message hash cannot replace it. */
    fun reconcileSend(address: String, bocBase64: String, initialSeqno: Int,
        testnet: Boolean = false, walletContract: BaseWalletContract? = null): TosSendReconciliation {
        val node = snapshot(testnet)
        if (node.getSeqno(address, testnet, walletContract) <= initialSeqno) return TosSendReconciliation.RETRYABLE
        val submitted = bocBase64.cellFromBase64().hash().toByteArray()
        val receipt = node.getTransactions(address, limit = 32, testnet = testnet).firstOrNull { transaction ->
            transaction.inMsgHash?.let { encoded ->
                runCatching { java.util.Base64.getDecoder().decode(encoded).contentEquals(submitted) }.getOrDefault(false)
            } == true
        }
        return if (receipt?.executionSuccessful == true) TosSendReconciliation.CONFIRMED
            else TosSendReconciliation.AMBIGUOUS
    }

    /** getTokenData — partially replaces JettonsApi.getJettonInfo / NFTApi
     *  (returns raw jetton/nft content). */
    fun getTokenData(address: String, testnet: Boolean = false): JSONObject {
        return rpc.callObject("getTokenData", JSONObject().put("address", address), testnet)
    }

    // ---------------------------------------------------------------------
    // Aggregate queries served by the TOS in-node wc=0 wallet index
    // (getAccountTokens / getAccountNfts). See doc/tos-wc0-wallet-index.md.
    // ---------------------------------------------------------------------

    /** Node getAccountTokens returns the owner's token-wallet addresses (raw wc:hex). */
    fun getAccountJettonWallets(owner: String, testnet: Boolean = false): List<String> {
        // Retry transport failures only; decode outside the retry so incompatible data is not hidden.
        val result = withRetry {
            rpc.callObject("getAccountTokens", JSONObject().put("address", owner), testnet)
        } ?: return emptyList()
        val arr = result.getJSONArray("tokens")
        return (0 until arr.length()).map {
            val entry = arr.getJSONObject(it)
            val wallet = entry.getString("token_wallet")
            require(wallet.isNotBlank() && entry.getString("token_master").isNotBlank()) {
                "Invalid token position"
            }
            wallet
        }
    }

    /** node getAccountNfts -> the owner's NFT item addresses (raw wc:hex). */
    fun getAccountNftItems(owner: String, testnet: Boolean = false): List<String> {
        val result = rpc.callObject("getAccountNfts", JSONObject().put("address", owner), testnet)
        if (result.has("index_state")) {
            val state = result.getJSONObject("index_state")
            require(state.opt("complete") == true &&
                (!state.has("ownership_complete") || state.opt("ownership_complete") == true)) {
                "NFT ownership index is incomplete"
            }
        }
        val entries = result.getJSONArray("nfts")
        return (0 until entries.length()).map { index ->
            val item = entries.getJSONObject(index).get("nft_item")
            require(item is String && item.isNotBlank()) { "Invalid NFT item address" }
            item
        }
    }

    /** Only a complete refresh may replace the account's cached collectibles. */
    fun getAccountNftData(owner: String, testnet: Boolean, limit: Int): List<TosNftItemData>? {
        val node = snapshot(testnet)
        val addresses = withRetry { node.getAccountNftItems(owner, testnet) } ?: return null
        return addresses.take(limit).map { address ->
            withRetry { node.getNftItemData(address, testnet) } ?: return null
        }
    }

    /** Discovery hints only, never signing or balance proof. One endpoint per read.
     * Nonempty index rows are retained even when a token balance may now be zero.
     * An incomplete index cannot establish that an account has no assets. */
    fun getRecoveryAssets(owner: String, testnet: Boolean = false): TosRecoveryAssets {
        val node = snapshot(testnet)
        val params = JSONObject().put("address", owner).put("limit", 1)
        val tokens = node.rpc.callObject("getAccountTokens", params, testnet)
        val nfts = node.rpc.callObject("getAccountNfts", params, testnet)
        require(tokens.getString("@type") == "wallet.accountTokens")
        require(nfts.getString("@type") == "wallet.accountNfts")
        val tokenRows = tokens.getJSONArray("tokens")
        val nftRows = nfts.getJSONArray("nfts")
        require(tokenRows.length() <= 1 && nftRows.length() <= 1)
        if (tokenRows.length() > 0) require(tokenRows.getJSONObject(0).getString("token_wallet").isNotBlank())
        if (nftRows.length() > 0) require(nftRows.getJSONObject(0).getString("nft_item").isNotBlank())
        val complete = tokens.optJSONObject("index_state")?.opt("complete") == true &&
            nfts.optJSONObject("index_state")?.opt("complete") == true
        return TosRecoveryAssets(tokenRows.length() > 0, nftRows.length() > 0, complete)
    }

    /** jetton-wallet get_wallet_data() -> (balance, jetton_master).
     *  TOS runGetMethod returns the stack top-first, so for the standard return
     *  (balance, owner, jetton, code) the layout is [code, jetton, owner, balance]. */
    fun getJettonWalletData(jettonWallet: String, testnet: Boolean = false): TosJettonWalletData? {
        val result = runGetMethod(jettonWallet, "get_wallet_data", emptyList(), testnet)
        if (!result.success) {
            return null
        }
        val n = result.stack.length()
        if (n < 4) {
            return null
        }
        val balance = stackReadBigInteger(result.stack, n - 1) ?: return null
        val master = stackReadCellBytes(result.stack, n - 3)?.let { parseAddressFromBoc(it) }
        return TosJettonWalletData(jettonWallet, balance, master)
    }

    /** nft-item get_nft_data() -> (index, collection, owner).
     *  Stack is top-first; the standard return (init, index, collection, owner, content)
     *  is laid out as [content, owner, collection, index, init]. */
    fun getNftItemData(nftItem: String, testnet: Boolean = false): TosNftItemData? {
        val result = runGetMethod(nftItem, "get_nft_data", emptyList(), testnet)
        if (!result.success) {
            return null
        }
        val n = result.stack.length()
        if (n < 4) {
            return null
        }
        val index = stackReadBigInteger(result.stack, n - 2) ?: java.math.BigInteger.ZERO
        val collection = stackReadCellBytes(result.stack, n - 3)?.let { parseAddressFromBoc(it) }
        val owner = stackReadCellBytes(result.stack, n - 4)?.let { parseAddressFromBoc(it) }
        return TosNftItemData(nftItem, index, collection, owner)
    }

    /** master.get_wallet_address(owner) — resolve the owner's jetton wallet address for a known master. */
    fun getJettonWalletAddress(owner: String, jettonMaster: String, testnet: Boolean = false): String? {
        val ownerBoc = addressToSliceBoc(owner) ?: return null
        val result = runGetMethod(jettonMaster, "get_wallet_address", listOf(stackSlice(ownerBoc)), testnet)
        if (!result.success) return null
        val boc = stackReadCellBytes(result.stack, 0) ?: return null
        return parseAddressFromBoc(boc)
    }

    /** TODO(price): fiat rates need an external price source / TOS price service. Not served by a bare node. Returns empty. */
    fun getRates(tokens: List<String>, currencies: List<String>): Map<String, Nothing> = emptyMap()

    companion object {
        /** wc=0 all-zero address, used to probe node sync_utime etc. */
        const val ZERO_ADDRESS = "0:0000000000000000000000000000000000000000000000000000000000000000"

        // ----- runGetMethod stack builders -----
        fun stackNum(value: Long): JSONArray = JSONArray().put("num").put(value.toString())
        fun stackCell(bocBase64: String): JSONArray =
            JSONArray().put("cell").put(JSONObject().put("bytes", bocBase64))
        fun stackSlice(bocBase64: String): JSONArray =
            JSONArray().put("slice").put(JSONObject().put("bytes", bocBase64))

        /** Read the index-th num from the result stack (accepts ["num","123"] / hex 0x..). */
        fun stackReadNumber(stack: JSONArray, index: Int): Long? {
            val entry = stack.optJSONArray(index) ?: return null
            val raw = entry.optString(1).ifBlank { return null }
            return if (raw.startsWith("0x") || raw.startsWith("0X")) {
                raw.substring(2).toLongOrNull(16)
            } else {
                raw.toLongOrNull()
            }
        }

        /** Read the index-th num as a BigInteger (jetton balances may exceed Long). */
        fun stackReadBigInteger(stack: JSONArray, index: Int): BigInteger? {
            val entry = stack.optJSONArray(index) ?: return null
            val raw = entry.optString(1).ifBlank { return null }
            return try {
                if (raw.startsWith("0x") || raw.startsWith("0X")) BigInteger(raw.substring(2), 16)
                else BigInteger(raw)
            } catch (e: Throwable) {
                null
            }
        }

        /** Read the index-th cell/slice as a base64 BOC. */
        fun stackReadCellBytes(stack: JSONArray, index: Int): String? {
            val entry = stack.optJSONArray(index) ?: return null
            val type = entry.optString(0)
            if (type != "cell" && type != "slice") return null
            return when (val v = entry.opt(1)) {
                is JSONObject -> v.optString("bytes").takeIf { it.isNotBlank() }
                is String -> v.takeIf { it.isNotBlank() }
                else -> null
            }
        }

        /** owner address -> a slice stored in a cell, base64 BOC (input to get_wallet_address). */
        fun addressToSliceBoc(address: String): String? = try {
            val addr = AddrStd(address.toRawAddress())
            CellBuilder.createCell { storeAddress(addr) }.base64()
        } catch (e: Throwable) {
            null
        }

        /** Parse an address (raw wc:hex) from a result cell base64 BOC. */
        fun parseAddressFromBoc(boc: String): String? = try {
            (boc.cellFromBase64().beginParse().loadAddress() as? AddrStd)?.toAccountId()
        } catch (e: Throwable) {
            null
        }
    }
}
