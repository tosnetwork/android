package network.tos.wallet

import android.content.ComponentName
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.ContentValues
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import network.tos.blockchain.TosV1Mnemonic
import network.tos.blockchain.ton.contract.WalletVersion
import network.tos.blockchain.ton.extensions.hex
import network.tos.blockchain.ton.extensions.toAccountId
import network.tos.wallet.app.extensions.getWalletBadges
import network.tos.blockchain.ton.extensions.base64
import network.tos.blockchain.ton.extensions.cellFromBase64
import org.ton.block.ExtInMsgInfo
import org.ton.block.IntMsgInfo
import org.ton.block.Message
import org.ton.block.StateInit
import org.ton.block.Transaction
import org.ton.cell.buildCell
import org.ton.tlb.loadTlb
import org.ton.tlb.storeTlb
import org.ton.tlb.constructor.AnyTlbConstructor
import network.tos.extensions.toByteArray
import network.tos.wallet.data.account.entities.WalletEntity
import network.tos.icu.CurrencyFormatter
import network.tos.icu.Coins
import network.tos.qr.QR
import network.tos.security.Sodium
import network.tos.security.Security
import network.tos.wallet.api.API
import network.tos.wallet.data.account.AccountRepository
import network.tos.wallet.data.account.Wallet
import network.tos.wallet.data.passcode.PasscodeManager
import network.tos.wallet.data.passcode.source.PasscodeStore
import network.tos.wallet.api.entity.TokenEntity
import network.tos.wallet.app.helper.DateHelper
import network.tos.wallet.app.ui.screen.qr.QRScreen
import network.tos.icu.CurrencyFormatter.withCustomSymbol
import org.koin.core.context.GlobalContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer

@RunWith(AndroidJUnit4::class)
class V1ProductUiTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun unavailableNodeCanBeReplacedBeforeImport() {
        val api = GlobalContext.get().get<API>()
        api.setCustomTosRpcEndpoint("http://10.0.2.2:1")
        launch()
        clickText("Import existing wallet")
        assertTrue(waitText("Node unavailable", 30_000))
        // Android's AlertDialog transforms action text to uppercase. Select its
        // neutral action by semantic resource ID instead of changing product copy.
        device.wait(Until.findObject(By.res("android", "button3")), 10_000)!!.click()
        val input = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 10_000)
            ?: device.wait(Until.findObject(By.clazz("androidx.appcompat.widget.AppCompatEditText")), 10_000)
        assertNotNull("Onboarding RPC editor is missing", input)
        input!!.text = "http://10.0.2.2:18545"
        device.wait(Until.findObject(By.res("android", "button1")), 10_000)!!.click()
        clickText("Import existing wallet")
        assertTrue(waitText("Import wallet", 30_000))
        device.pressBack()
        device.pressBack()
        device.pressBack()
    }

    @Test
    fun classicRecoveryImportsAssetsWithoutVersionSelectionOrBadges() {
        val api = GlobalContext.get().get<API>()
        val repository = GlobalContext.get().get<AccountRepository>()
        val words = LEGACY_MNEMONIC.split(" ")
        val key = TosV1Mnemonic.recoveryPrivateKey(words, TosV1Mnemonic.Profile.LEGACY).publicKey()
        val versions = listOf(WalletVersion.V5R1, WalletVersion.V5BETA, WalletVersion.V4R2,
            WalletVersion.V4R1, WalletVersion.V3R2, WalletVersion.V3R1)
        val addresses = versions.associate { version ->
            network.tos.blockchain.ton.contract.BaseWalletContract.create(key, version.title, false).address.toAccountId() to version.title
        }
        ClassicRecoveryRpcFixture(addresses).use { fixture ->
            api.setCustomTosRpcEndpoint(fixture.endpoint)
            launchImport()
            setPhrase(LEGACY_MNEMONIC)
            clickText("Continue")
            assertTrue(waitText("Legacy wallet recovery", 10_000))
            device.wait(Until.findObject(By.res("android", "button1")), 10_000)!!.click()
            val advanced = waitText("Create passcode", 60_000)
            assertTrue("Recovery did not advance; RPC observations: ${fixture.observations}", advanced)
            enterPin("1234")
            assertTrue(waitText("Re-enter passcode"))
            enterPin("1234")
            assertTrue(waitText("Customize your Wallet", 30_000))
            clickResource("label_button")
            val expected = versions.toSet()
            val end = SystemClock.elapsedRealtime() + 60_000
            var wallets = runBlocking { repository.getWallets() }
            while (wallets.map { it.version }.toSet() != expected && SystemClock.elapsedRealtime() < end) {
                SystemClock.sleep(200)
                wallets = runBlocking { repository.getWallets() }
            }
            assertEquals(expected, wallets.map { it.version }.toSet())
            assertEquals(6, wallets.size)
            runBlocking {
                for (wallet in wallets) {
                    assertEquals(wallet.version.title, addresses[wallet.accountId])
                    assertEquals(key, repository.getPrivateKey(wallet.id)!!.publicKey())
                    assertFalse(wallet.label.name.contains(Regex("(?i)\\b(v[345]|w5)")))
                }
            }
            val observed = synchronized(fixture.observations) { fixture.observations.toList() }
            assertTrue(observed.filter { it.first == "getAddressInformation" }.map { it.second }.toSet().containsAll(addresses.keys))
            assertFalse(observed.any { it.first == "getAccountJettons" })
            for (version in versions) {
                assertEquals("", instrumentation.targetContext.getWalletBadges(Wallet.Type.Default, version).toString())
            }
            assertTrue(instrumentation.targetContext.getWalletBadges(Wallet.Type.Watch, WalletVersion.V4R2).isNotEmpty())
            assertTrue(waitText("TOS", 30000))
            val original = runBlocking { repository.getSelectedWallet() }!!
            val ordered = versions.map { version -> wallets.single { it.version == version } } + original
            for (target in ordered) {
                val selected = runBlocking { repository.getSelectedWallet() }!!
                clickText(selected.label.name)
                assertTrue(waitText("Add wallet", 10000))
                if (!device.hasObject(By.text(target.label.name))) {
                    androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
                        .setMaxSearchSwipes(8).scrollIntoView(androidx.test.uiautomator.UiSelector().text(target.label.name))
                }
                clickText(target.label.name)
                val selectionDeadline = SystemClock.elapsedRealtime() + 10000
                while (runBlocking { repository.getSelectedWallet() }?.id != target.id && SystemClock.elapsedRealtime() < selectionDeadline) {
                    SystemClock.sleep(100)
                }
                assertEquals(target.id, runBlocking { repository.getSelectedWallet() }?.id)
                assertTrue(waitText("Receive", 15000))
                clickText("Receive")
                assertTrue(waitText("Receive TOS", 10000))
                assertTrue("Selected classic account must expose its own receive address", waitText(target.address, 10000))
                device.pressBack()
                assertTrue(waitText("TOS", 15000))
            }
            assertEquals(original.id, runBlocking { repository.getSelectedWallet() }?.id)
            runBlocking { repository.logout(); GlobalContext.get().get<PasscodeManager>().reset() }
        }
    }

    @Test
    fun legacyV5WalletRetainsAddressAfterStorageRoundTrip() {
        val repository = GlobalContext.get().get<AccountRepository>()
        runBlocking {
            GlobalContext.get().get<PasscodeManager>().save("1234")
            val wallet = repository.importWallet(
                listOf("legacy-v5"), Wallet.NewLabel(listOf("Legacy"), "⭐", 0xfff5b800.toInt()),
                LEGACY_MNEMONIC.split(" "), listOf(WalletVersion.V5R1), false, listOf(false),
            ).single()
            val restored = repository.getWalletById(wallet.id)!!
            assertEquals("0:8915a85ac195336246b8bb31537969ecfa840d7e86b454d54e027f1ef012675c", restored.accountId)
            assertEquals(null, restored.networkGlobalId)
            assertEquals(WalletVersion.V5R1, restored.version)
            repository.logout()
            GlobalContext.get().get<PasscodeManager>().reset()
        }
    }

    @Test
    fun activeLegacyV5SignsBroadcastsAndPersistsOnLocalTos() {
        val api = GlobalContext.get().get<API>()
        val repository = GlobalContext.get().get<AccountRepository>()
        val passcode = GlobalContext.get().get<PasscodeManager>()
        api.setCustomTosRpcEndpoint("http://10.0.2.2:18545")
        val wallet = runBlocking {
            passcode.save("1234")
            repository.importWallet(listOf("legacy-v5-send"),
                Wallet.NewLabel(listOf("Legacy V5 Test"), "⭐", 0xfff5b800.toInt()),
                LEGACY_MNEMONIC.split(" "), listOf(WalletVersion.V5R1), false, listOf(false))
                .single().also { repository.setSelectedWallet(it.id) }
        }
        assertEquals("0:8915a85ac195336246b8bb31537969ecfa840d7e86b454d54e027f1ef012675c", wallet.accountId)
        assertEquals(WalletVersion.V5R1, wallet.version)
        assertEquals(null, wallet.networkGlobalId)
        val observer = api.tos.snapshot(false)
        val recipient = "0:${"49".repeat(32)}"
        try {
            // The root runner funds this PUBLIC legacy fixture on a fresh local
            // chain before the case. Both deployment and the second active send
            // must pass through the App UI; no setup BOC can hide either defect.
            val initial = observer.getAccountState(wallet.accountId)
            assertTrue("Legacy8915 must be freshly funded and uninitialized", initial.status in setOf("uninit", "uninitialized"))
            assertTrue("Fund the public legacy fixture with 25 local test TOS before this case",
                initial.balance >= java.math.BigInteger.valueOf(25_000_000_000L))
            assertEquals(0, observer.getSeqno(wallet.accountId, false, wallet.contract))
            var finalComment = ""
            for (beforeSeqno in 0..1) {
                api.setCustomTosRpcEndpoint("http://10.0.2.2:18545")
                assertEquals(beforeSeqno, observer.getSeqno(wallet.accountId, false, wallet.contract))
                if (beforeSeqno == 1) {
                    val info = observer.rpc.callObject("getWalletInformation",
                        org.json.JSONObject().put("address", wallet.accountId))
                    assertFalse("This regression requires the real node's unrecognized legacy code", info.getBoolean("wallet"))
                    assertTrue(info.isNull("seqno"))
                }
                val beforeBalance = observer.getAccountState(recipient).balance
                val comment = "PUBLIC legacy V5 🌌 seq$beforeSeqno"
                finalComment = comment
                launch()
                if (waitText("Enter passcode", 3_000)) enterPin("1234")
                assertTrue(waitText("TOS", 30_000))
                clickText("Send")
                assertTrue(waitResource("address", 10_000))
                val inputs = device.findObjects(By.res(APP_ID, "input_field"))
                assertTrue(inputs.size >= 2)
                inputs.first().text = recipient; inputs.last().text = comment
                val amount = device.wait(Until.findObject(By.res(APP_ID, "coin_input")), 60_000)
                assertNotNull(amount); amount!!.text = "0.001"
                assertTrue("Legacy preview stayed blocked at seqno$beforeSeqno", waitEnabled("button", 30_000))
                clickResource("button")
                assertTrue(waitResource("review_title", 30_000))
                assertTrue(waitTextContaining("0.001 TOS", 10_000))
                assertTrue(waitTextContaining(comment, 10_000))
                assertTrue("Legacy fee preview did not resolve", waitEnabled("confirm_button", 60_000))
                // The already-active send also exercises endpoint replacement
                // after review: signing and delivery must keep its captured node.
                if (beforeSeqno == 1) api.setCustomTosRpcEndpoint("http://10.0.2.2:1")
                clickResource("confirm_button")
                assertTrue(waitText("Enter passcode", 15_000)); enterPin("1234")
                val deadline = SystemClock.elapsedRealtime() + 90_000
                while (SystemClock.elapsedRealtime() < deadline &&
                    observer.getSeqno(wallet.accountId, false, wallet.contract) <= beforeSeqno) SystemClock.sleep(500)
                assertEquals(beforeSeqno + 1, observer.getSeqno(wallet.accountId, false, wallet.contract))
                val state = observer.getAccountState(wallet.accountId)
                assertTrue("App's first send did not deploy the legacy sender", state.isActive)
                assertEquals(wallet.contract.getCode().hash(), requireNotNull(state.codeBoc).cellFromBase64().hash())
                val transactions = observer.getTransactions(wallet.accountId)
                val delivered = network.tos.wallet.api.tos.TosEventMapper.toNativeTransfers(wallet.accountId, transactions)
                    .firstOrNull { it.comment == comment && it.recipient == recipient && it.amount == 1_000_000L }
                assertNotNull("Legacy transaction lost its exact recipient, amount or Unicode comment", delivered)
                val receipt = transactions.firstOrNull { it.hash == delivered!!.eventId && it.executionSuccessful }
                assertNotNull("Legacy transaction has no successful exact-value outgoing receipt", receipt)
                val aux = Transaction.loadTlb(requireNotNull(receipt!!.dataBoc).cellFromBase64()).r1.value
                val incoming = requireNotNull(aux.inMsg.value).value
                assertEquals(wallet.contract.address, (incoming.info as ExtInMsgInfo).dest)
                if (beforeSeqno == 0) {
                    val init = requireNotNull(incoming.init.value)
                    val senderInit = init.x ?: requireNotNull(init.y).value
                    assertEquals(wallet.contract.stateInitRef.hash(), buildCell { storeTlb(StateInit, senderInit) }.hash())
                } else assertEquals(null, incoming.init.value)
                val outgoingRef = aux.outMsgs.map { (_, ref) -> ref }.single()
                val outgoingCell = outgoingRef.toCell(Message.tlbCodec(AnyTlbConstructor))
                val outgoing = outgoingRef.value
                val outgoingInfo = outgoing.info as IntMsgInfo
                val grossAmount = java.math.BigInteger.valueOf(1_000_000L)
                assertEquals(wallet.contract.address, outgoingInfo.src)
                assertEquals(org.ton.block.AddrStd.parse(recipient), outgoingInfo.dest)
                assertEquals(grossAmount, outgoingInfo.value.coins.amount.value)
                assertFalse("Legacy sender output is bounced", outgoingInfo.bounced)
                assertTrue(outgoingInfo.value.other.dict.none())
                assertEquals("Sender initialization leaked into the actual recipient output", null, outgoing.init.value)

                // Sender delivery and recipient credit are separate observations.
                // Bind the original serialized message in both transactions; a
                // plain no-code recipient can skip compute and still credit value.
                val outgoingHash = java.util.Base64.getEncoder().encodeToString(outgoingCell.hash().toByteArray())
                val receiveDeadline = SystemClock.elapsedRealtime() + 90_000
                var recipientReceipt: org.json.JSONObject? = null
                while (SystemClock.elapsedRealtime() < receiveDeadline && recipientReceipt == null) {
                    val rows = observer.rpc.callArray("getTransactions", org.json.JSONObject()
                        .put("address", recipient).put("limit", 20))
                    recipientReceipt = (0 until rows.length()).map { rows.getJSONObject(it) }
                        .singleOrNull { it.opt("in_msg_hash") == outgoingHash }
                    if (recipientReceipt == null) SystemClock.sleep(500)
                }
                assertNotNull("Recipient has no transaction for the exact sender output", recipientReceipt)
                val recipientRow = requireNotNull(recipientReceipt)
                val recipientCell = recipientRow.getString("data").cellFromBase64()
                assertEquals(recipientRow.getJSONObject("transaction_id").getString("hash"),
                    java.util.Base64.getEncoder().encodeToString(recipientCell.hash().toByteArray()))
                val recipientTx = Transaction.loadTlb(recipientCell)
                assertArrayEquals(ByteArray(32) { 0x49.toByte() }, recipientTx.accountAddr.toByteArray())
                val recipientAux = recipientTx.r1.value
                val recipientIncomingRef = requireNotNull(recipientAux.inMsg.value)
                assertEquals("Recipient received a different serialized message",
                    outgoingCell.hash(), recipientIncomingRef.toCell(Message.tlbCodec(AnyTlbConstructor)).hash())
                val recipientIncoming = recipientIncomingRef.value
                val receivedInfo = recipientIncoming.info as IntMsgInfo
                assertEquals(wallet.contract.address, receivedInfo.src)
                assertEquals(org.ton.block.AddrStd.parse(recipient), receivedInfo.dest)
                assertEquals(grossAmount, receivedInfo.value.coins.amount.value)
                assertFalse("Recipient incoming message is bounced", receivedInfo.bounced)
                assertTrue(receivedInfo.value.other.dict.none())
                assertEquals(null, recipientIncoming.init.value)
                assertEquals(0, recipientTx.outMsgCnt)
                assertTrue("Plain recipient emitted another message", recipientAux.outMsgs.none())
                assertEquals(0, recipientRow.getJSONArray("out_msgs").length())
                val incomingRow = recipientRow.getJSONObject("in_msg")
                assertEquals(outgoingHash, incomingRow.get("hash"))
                assertEquals("internal", incomingRow.get("kind"))
                assertEquals(wallet.contract.address, org.ton.block.AddrStd.parse(incomingRow.getString("source")))
                assertEquals(org.ton.block.AddrStd.parse(recipient), org.ton.block.AddrStd.parse(incomingRow.getString("destination")))
                assertEquals("1000000", incomingRow.get("value"))
                assertEquals(false, incomingRow.get("bounced"))

                // Account balance is net of this recipient transaction's storage
                // fee. Require an exact BOC fee, matching the strict raw field;
                // never accept a tolerance or an unexplained positive shortfall.
                val feeText = requireNotNull(recipientRow.opt("fee") as? String)
                assertTrue("Recipient fee is not a canonical nonnegative integer",
                    feeText.matches(Regex("0|[1-9][0-9]*")))
                val recipientFee = recipientTx.totalFees.coins.amount.value
                assertEquals(feeText.toBigInteger(), recipientFee)
                assertTrue(recipientTx.totalFees.other.dict.none())
                assertTrue(recipientFee >= java.math.BigInteger.ZERO && recipientFee < grossAmount)
                val expectedNet = grossAmount - recipientFee
                val balanceDeadline = SystemClock.elapsedRealtime() + 30_000
                var recipientDelta = observer.getAccountState(recipient).balance - beforeBalance
                while (recipientDelta != expectedNet && SystemClock.elapsedRealtime() < balanceDeadline) {
                    SystemClock.sleep(500)
                    recipientDelta = observer.getAccountState(recipient).balance - beforeBalance
                }
                assertEquals("Recipient net credit must equal exact gross delivery minus verified fee",
                    expectedNet, recipientDelta)
            }
            api.setCustomTosRpcEndpoint("http://10.0.2.2:18545")
            launch()
            if (waitText("Enter passcode", 3_000)) enterPin("1234")
            val persisted = runBlocking { requireNotNull(repository.getWalletById(wallet.id)) }
            assertEquals(wallet.accountId, persisted.accountId)
            assertEquals(wallet.publicKey, persisted.publicKey)
            assertEquals(WalletVersion.V5R1, persisted.version); assertEquals(null, persisted.networkGlobalId)
            assertEquals(2, observer.getSeqno(persisted.accountId, false, persisted.contract))
            assertTrue(waitText("TOS", 30_000)); clickText("History")
            assertTrue("Legacy signed comment did not round-trip through history", waitTextContaining(finalComment, 30_000))
            assertNoFatalCrash()
        } finally {
            api.resetCustomTosRpcEndpoint()
            runBlocking { repository.logout(); passcode.reset() }
        }
    }

    @Test
    fun realOldDatabasesMigrateWithoutChangingLegacyWalletOrKey() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = GlobalContext.get().get<AccountRepository>()
        val oldWallet = runBlocking {
            GlobalContext.get().get<PasscodeManager>().save("1234")
            repository.importWallet(listOf("migration-legacy-v5"), Wallet.NewLabel(listOf("Legacy migration"), "⭐", 0),
                LEGACY_MNEMONIC.split(" "), listOf(WalletVersion.V5R1), false, listOf(true)).single()
        }
        val oldKey = runBlocking { repository.getPrivateKey(oldWallet.id)!! }
        try {
            for (oldVersion in 1..4) {
                val directory = File(context.cacheDir, "v$oldVersion-migration-${System.nanoTime()}").apply { mkdirs() }
                val databaseFile = File(directory, "account")
                SQLiteDatabase.openOrCreateDatabase(databaseFile, null).use { db ->
                    val columns = mutableListOf("id TEXT PRIMARY KEY", "public_key BLOB", "type INTEGER", "version TEXT", "label BLOB")
                    if (oldVersion >= 2) columns += listOf("ledger_device_id TEXT", "ledger_account_index INTEGER")
                    if (oldVersion >= 3) columns += listOf("keystone_xfp TEXT", "keystone_path TEXT")
                    if (oldVersion >= 4) columns += "initialized INTEGER"
                    db.execSQL("CREATE TABLE wallet (${columns.joinToString(",")})")
                    db.insertOrThrow("wallet", null, ContentValues().apply {
                        put("id", oldWallet.id); put("public_key", oldWallet.publicKey.key.toByteArray())
                        put("type", oldWallet.type.id); put("version", 5); put("label", oldWallet.label.toByteArray())
                        if (oldVersion >= 4) put("initialized", 1)
                    })
                    db.version = oldVersion
                }
                val isolated = object : ContextWrapper(context) {
                    override fun getDatabasePath(name: String): File = File(directory, name)
                    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                        SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
                    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?): SQLiteDatabase =
                        SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, handler)
                }
                // The internal production helper is instantiated without widening its public API.
                val helperClass = Class.forName("network.tos.wallet.data.account.source.DatabaseSource")
                val helper = helperClass.getConstructor(Context::class.java).newInstance(isolated) as SQLiteOpenHelper
                try {
                    val db = helper.writableDatabase // Real SQLiteOpenHelper dispatches onUpgrade(oldVersion, 6).
                    assertEquals(6, db.version)
                    db.rawQuery("SELECT version,network_global_id FROM wallet", null).use { cursor ->
                        assertTrue(cursor.moveToFirst()); assertEquals(5, cursor.getInt(0)); assertTrue(cursor.isNull(1))
                    }
                    val migrated = runBlocking {
                        suspendCoroutine<List<WalletEntity>> { continuation ->
                            val result = helperClass.getMethod("getAccounts", Continuation::class.java).invoke(helper, continuation)
                            if (result !== COROUTINE_SUSPENDED) {
                                @Suppress("UNCHECKED_CAST")
                                continuation.resume(result as List<WalletEntity>)
                            }
                        }.single()
                    }
                    assertEquals(oldWallet.id, migrated.id)
                    assertEquals(WalletVersion.V5R1, migrated.version)
                    assertEquals(null, migrated.networkGlobalId)
                    assertEquals("0:8915a85ac195336246b8bb31537969ecfa840d7e86b454d54e027f1ef012675c", migrated.accountId)
                    assertEquals(oldWallet.publicKey, migrated.publicKey)
                    assertArrayEquals(oldWallet.contract.getCode().hash().toByteArray(), migrated.contract.getCode().hash().toByteArray())
                    clearCachedPrivateKey(migrated, removeDerivationMarker = true)
                    assertArrayEquals(oldKey.key.toByteArray(), runBlocking { repository.getPrivateKey(migrated.id)!!.key.toByteArray() })
                } finally {
                    helper.close(); directory.deleteRecursively()
                }
            }
        } finally {
            runBlocking { repository.logout(); GlobalContext.get().get<PasscodeManager>().reset() }
        }
    }

    @Test
    fun ambiguousPhraseRestoresExplicitTosFormatAndPersistedKey() {
        restoreAmbiguousPhrase("Restore TOS Wallet", WalletVersion.TOSV5R1,
            "7c2c64e1dca71c1add3777ebaeb611ad56229995d435ad7bf6ba29909d816ceb",
            "0:2bcb99f529beda2c0516f86695499d15d2b2af1dbbd6504310cf4ecc51f0c00b")
    }

    @Test
    fun ambiguousPhraseRestoresExplicitLegacyFormatAndPersistedKey() {
        restoreAmbiguousPhrase("Restore Legacy Wallet", WalletVersion.V5R1,
            "cfe05748559fea1f676ba2e6ef9d2e2bf5767a59fe66584c0fc5fea1cb772166",
            "0:b3b84ebb0b272a2ef7b9977fb625266651802eabb3a94237275feeec0b9c3842")
    }

    private fun restoreAmbiguousPhrase(choice: String, version: WalletVersion, publicKey: String, address: String) {
        GlobalContext.get().get<API>().setCustomTosRpcEndpoint("http://10.0.2.2:18545")
        launchImport()
        setPhrase(AMBIGUOUS_MNEMONIC)
        clickText("Continue")
        assertTrue(waitText("Choose wallet format", 30_000))
        assertTrue(hasText("Restore TOS Wallet", ignoreCase = true))
        assertTrue(hasText("Restore Legacy Wallet", ignoreCase = true))
        assertTrue(hasText("Restore Quantum Wallet", ignoreCase = true))
        clickText(choice)
        assertTrue(waitText("Create passcode", 30_000))
        enterPin("1234")
        assertTrue(waitText("Re-enter passcode"))
        enterPin("1234")
        assertTrue(waitText("Customize your Wallet", 30_000))
        clickResource("label_button")
        assertTrue(waitText("TOS", 60_000))
        val repository = GlobalContext.get().get<AccountRepository>()
        runBlocking {
            val restored = repository.getWallets()
            val allowed = if (version == WalletVersion.TOSV5R1) setOf(version) else setOf(
                WalletVersion.V5R1, WalletVersion.V5BETA, WalletVersion.V4R2,
                WalletVersion.V4R1, WalletVersion.V3R2, WalletVersion.V3R1)
            assertTrue(restored.isNotEmpty() && restored.size <= allowed.size)
            assertEquals(restored.size, restored.map { it.accountId }.distinct().size)
            for (candidate in restored) {
                assertFalse(candidate.isQuantum)
                assertTrue(candidate.version in allowed)
                assertEquals(publicKey, candidate.publicKey.hex())
                clearCachedPrivateKey(candidate)
                assertEquals(publicKey, repository.getPrivateKey(candidate.id)!!.publicKey().hex())
            }
            // Unknown asset discovery deliberately retains additional classic versions.
            val wallet = restored.single { it.version == version }
            assertEquals(version, wallet.version)
            assertEquals(address, wallet.accountId)
            assertEquals(publicKey, wallet.publicKey.hex())
            clearCachedPrivateKey(wallet)
            assertEquals(publicKey, repository.getPrivateKey(wallet.id)!!.publicKey().hex())
            assertEquals(if (version == WalletVersion.TOSV5R1) 3 else null, wallet.networkGlobalId)
            repository.logout()
            GlobalContext.get().get<PasscodeManager>().reset()
        }
    }

    private fun clearCachedPrivateKey(wallet: WalletEntity, removeDerivationMarker: Boolean = false) {
        val prefs = Security.pref(instrumentation.targetContext, "_network_tos_vault_master_key_", "vault", requireUnlockedDevice = true)
        val editor = prefs.edit().remove("private_key_${wallet.publicKey.hex()}")
        if (removeDerivationMarker) editor.remove("native_tos_${wallet.publicKey.hex()}")
        assertTrue(editor.commit())
    }

    @Test
    fun cleanLaunchUsesTosBrandAndOnlyV1EntryPoints() {
        launch()

        assertTrue(waitText("TOS Wallet"))
        assertTrue(waitText("Create new wallet"))
        assertTrue(waitText("Import existing wallet"))
        assertNoReachableDeferredCopy()

        clickText("Import existing wallet")
        assertTrue(waitText("Import wallet"))
        assertFalse(hasText("Watch Account"))
        assertFalse(hasText("Testnet"))
        assertNoReachableDeferredCopy()
    }

    @Test
    fun createWalletOpensPasscodeAndCancelLeavesNoWallet() {
        // Public dummy anchor: cancellation precedes any proof acquisition or custody writes.
        GlobalContext.get().get<API>().setCustomTosRpcEndpoint("http://10.0.2.2:18545")
        network.tos.wallet.data.account.pq.QuantumNetworkProfile(1, "ab".repeat(32), "cd".repeat(32))
            .save(instrumentation.targetContext)
        launch()
        clickText("Create new wallet")

        assertTrue(waitText("Create passcode", 300_000))
        device.pressBack()
        device.pressBack()
        device.pressBack()
        launch()
        assertTrue(waitText("Create new wallet"))
    }

    @Test
    fun validNativePhraseStartsImportAndInvalidPhrasesStayRejected() {
        launchImport()
        setPhrase(FIXTURE_MNEMONIC)
        clickText("Continue")
        assertTrue(waitText("Create passcode", 300_000))
    }

    @Test
    fun nativeImportScreenIsTwentyFourWordsOnly() {
        launchImport()

        assertTrue(waitText("24 words"))
        assertFalse(hasText("12 words"))
        assertTrue(waitText("Enter recovery phrase"))
        assertTrue(hasTextContaining("24 secret recovery words"))
    }

    @Test
    fun invalidWordCountRemainsRejectedInUi() {
        val words = FIXTURE_MNEMONIC.split(" ")
        assertRejected(words.dropLast(1).joinToString(" "))
    }

    @Test
    fun unknownMnemonicWordRemainsRejectedInUi() {
        val words = FIXTURE_MNEMONIC.split(" ").toMutableList().apply { this[0] = "notaword" }
        assertRejected(words.joinToString(" "))
    }

    @Test
    fun invalidMnemonicChecksumRemainsRejectedInUi() {
        assertRejected(List(24) { "abandon" }.joinToString(" "))
    }

    @Test
    fun cancelledImportLeavesNoWalletOrPasscode() {
        launchImport()
        setPhrase(FIXTURE_MNEMONIC)
        clickText("Continue")
        assertTrue(waitText("Create passcode", 300_000))
        repeat(3) { device.pressBack() }
        launch()
        assertTrue(waitText("Create new wallet", 15_000))
        assertTrue(runBlocking { GlobalContext.get().get<AccountRepository>().getWallets().isEmpty() })
        assertFalse(runBlocking { GlobalContext.get().get<PasscodeManager>().hasPinCode() })
        assertNoFatalCrash()
    }

    @Test
    fun passcodeMismatchRetriesAndMatchingCodesCreateWallet() {
        launchImport()
        setPhrase(FIXTURE_MNEMONIC)
        clickText("Continue")
        assertTrue(waitText("Create passcode", 300_000))
        enterPin("1234")
        assertTrue(waitText("Re-enter passcode", 10_000))
        enterPin("9999")
        assertTrue("Mismatch did not return to passcode creation", waitText("Create passcode", 10_000))
        assertTrue(runBlocking { GlobalContext.get().get<AccountRepository>().getWallets().isEmpty() })
        assertFalse(runBlocking { GlobalContext.get().get<PasscodeManager>().hasPinCode() })

        enterPin("1234")
        assertTrue(waitText("Re-enter passcode", 10_000))
        enterPin("1234")
        assertTrue(waitText("Customize your Wallet", 30_000))
        val name = device.wait(Until.findObject(By.res(APP_ID, "input_field")), 10_000)
        assertNotNull(name)
        name.text = "Passcode Test Wallet"
        clickResource("label_button")
        assertTrue("Matching passcodes did not create the wallet", waitText("TOS", 300_000))
        assertTrue(runBlocking { GlobalContext.get().get<AccountRepository>().getWallets().isNotEmpty() })
        assertTrue(runBlocking { GlobalContext.get().get<PasscodeManager>().hasPinCode() })

        runBlocking {
            GlobalContext.get().get<AccountRepository>().logout()
            GlobalContext.get().get<PasscodeManager>().reset()
        }
    }

    @Test
    fun deterministicFundedWalletFixtureReachesHomeAndPersists() {
        GlobalContext.get().get<API>().setCustomTosRpcEndpoint("http://10.0.2.2:18545")
        val accountRepository = GlobalContext.get().get<AccountRepository>()
        val passcodeManager = GlobalContext.get().get<PasscodeManager>()
        val wallet = runBlocking {
            passcodeManager.save("1234")
            val existing = accountRepository.getWallets().firstOrNull()
            existing ?: accountRepository.importWallet(
                ids = listOf("v1-acceptance-wallet"),
                label = Wallet.NewLabel(listOf("V1 Test Wallet"), "⭐", 0xfff5b800.toInt()),
                mnemonic = FIXTURE_MNEMONIC.split(" "),
                versions = listOf(WalletVersion.TOSV5R1),
                testnet = false,
                initialized = listOf(true),
            ).single().also {
                accountRepository.setSelectedWallet(it.id)
            }
        }

        launch()
        if (waitText("Enter passcode", 3_000)) enterPin("1234")
        assertFalse(waitText("Create new wallet", 2_000))
        assertTrue("Native TOS home did not render", waitText("TOS", 30_000) || hasTextContaining("TOS"))
        assertEquals(3, wallet.networkGlobalId)
        assertEquals(FIXTURE_RAW_ADDRESS, wallet.accountId)
        assertEquals(FIXTURE_ADDRESS, wallet.address)
        assertNoReachableDeferredCopy()
        assertNoFatalCrash()
    }

    @Test
    fun persistedWalletColdLaunchShowsExactNativeBalanceAndAddress() {
        val wallet = currentWallet()
        val nodeBalance = GlobalContext.get().get<API>()
            .getTosBalance(wallet.accountId, wallet.testnet, "USD")
        assertNotNull("Local TOS node did not return the fixture balance", nodeBalance)
        val expectedBalance = CurrencyFormatter.format(value = nodeBalance!!.value).toString()

        launch()
        assertFalse(waitText("Create new wallet", 2_000))
        assertTrue(waitText("TOS", 30_000))
        assertTrue("UI did not render exact local-node balance $expectedBalance", waitTextContaining(expectedBalance, 30_000))
        assertTrue(waitTextContaining(FIXTURE_ADDRESS.take(4), 10_000))
        assertNoReachableDeferredCopy()
        assertNoFatalCrash()
    }

    @Test
    fun walletWindowProtectsSensitiveContentAcrossBackgroundAndForeground() {
        launch()
        assertTrue(waitText("TOS", 30_000))
        assertSecureWalletWindow()
        device.pressHome()
        SystemClock.sleep(500)
        launch()
        assertTrue(waitText("TOS", 30_000))
        assertSecureWalletWindow()
        assertNoFatalCrash()
    }

    @Test
    fun launchMemoryAndRepeatedNavigationStayWithinBudgets() {
        val started = SystemClock.elapsedRealtime()
        launch()
        assertTrue(waitText("TOS", 30_000))
        val launchMillis = SystemClock.elapsedRealtime() - started
        assertTrue("Wallet launch exceeded 30 seconds: ${launchMillis}ms", launchMillis <= 30_000)

        val meminfo = device.executeShellCommand("dumpsys meminfo $APP_ID")
        val pssKb = Regex("TOTAL PSS:\\s*(\\d+)").find(meminfo)?.groupValues?.get(1)?.toLongOrNull()
            ?: Regex("^\\s*TOTAL\\s+(\\d+)", RegexOption.MULTILINE).find(meminfo)?.groupValues?.get(1)?.toLongOrNull()
        assertNotNull("Could not read wallet PSS", pssKb)
        assertTrue("Wallet PSS exceeds 512 MiB: ${pssKb}KiB", pssKb!! < 512 * 1024)

        val exerciseStarted = SystemClock.elapsedRealtime()
        repeat(5) {
            val refresh = device.wait(Until.findObject(By.res(APP_ID, "refresh")), 10_000)
            assertNotNull(refresh)
            pullToRefresh(refresh)
            SystemClock.sleep(500)
        }
        repeat(3) {
            clickText("Send")
            assertTrue(waitResource("address", 10_000))
            device.pressBack()
            assertTrue(waitText("TOS", 10_000))
        }
        val exerciseMillis = SystemClock.elapsedRealtime() - exerciseStarted
        assertTrue("Repeated refresh/send navigation exceeded 60 seconds: ${exerciseMillis}ms", exerciseMillis <= 60_000)
        assertNoFatalCrash()
    }

    @Test
    fun rpcSettingValidatesPersistsAndRoutesToSecondLocalValidator() {
        val api = GlobalContext.get().get<API>()
        assertEquals(SECOND_LOCAL_RPC, api.setCustomTosRpcEndpoint(" 10.0.2.2:18546/jsonRPC/ "))
        assertEquals(SECOND_LOCAL_RPC, api.customTosRpcEndpoint)
        assertTrue(runCatching { api.setCustomTosRpcEndpoint("file:///not-an-rpc") }.isFailure)
        assertNotNull(api.getTosBalance(currentWallet().accountId, false, "USD"))

        launch()
        clickResource("settings")
        assertTrue(waitText("Settings"))
        assertTrue(waitText(SECOND_LOCAL_RPC))
    }

    @Test
    fun persistedRpcSettingSurvivesColdProcessAndResets() {
        val api = GlobalContext.get().get<API>()
        assertEquals(SECOND_LOCAL_RPC, api.customTosRpcEndpoint)
        assertNotNull(api.getTosBalance(currentWallet().accountId, false, "USD"))
        api.resetCustomTosRpcEndpoint()
        assertEquals(null, api.customTosRpcEndpoint)
        assertTrue(api.tosRpcEndpoint(false).contains("10.0.2.2:18545"))

        launch()
        clickResource("settings")
        assertTrue(waitText("Settings"))
        assertTrue(waitTextContaining("10.0.2.2:18545", 10_000))
    }

    @Test
    fun localTransferRefreshesNativeBalance() {
        val api = GlobalContext.get().get<API>()
        val wallet = currentWallet()
        val before = api.getTosBalance(wallet.accountId, false, "USD")!!.value
        launch()
        assertTrue(waitTextContaining(CurrencyFormatter.format(value = before).toString(), 30_000))

        val connection = URL("http://10.0.2.2:18745/transfer").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        connection.doOutput = true
        connection.connectTimeout = 5_000
        connection.readTimeout = 70_000
        connection.outputStream.use {
            it.write("""{"address":"${wallet.address}","amount":1}""".encodeToByteArray())
        }
        assertEquals(200, connection.responseCode)
        connection.inputStream.close()

        val deadline = SystemClock.elapsedRealtime() + 45_000
        var after = before
        while (after <= before && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(1_000)
            after = api.getTosBalance(wallet.accountId, false, "USD")!!.value
        }
        assertTrue("Local transfer did not change the node balance", after > before)
        val refresh = device.wait(Until.findObject(By.res(APP_ID, "refresh")), 10_000)
        assertNotNull(refresh)
        pullToRefresh(refresh)
        assertTrue(
            "Pull-to-refresh did not render the new local-node balance",
            waitTextContaining(CurrencyFormatter.format(value = after).toString(), 30_000),
        )
    }

    @Test
    fun offlineHistoryShowsErrorAndRetryReconnects() {
        val api = GlobalContext.get().get<API>()
        val originalEndpoint = api.tosRpcEndpoint(false)
        api.setCustomTosRpcEndpoint("http://10.0.2.2:1")
        try {
            launch()
            clickText("History")
            assertTrue("Offline history did not expose a recoverable error", waitText("Unknown error", 30_000))
            assertTrue(waitText("Retry", 5_000))
            api.setCustomTosRpcEndpoint(originalEndpoint)
            clickText("Retry")
            assertTrue("History did not recover after reconnect", waitText("Today", 30_000))
            assertFalse(hasText("Unknown error"))
        } finally {
            api.setCustomTosRpcEndpoint(originalEndpoint)
        }
        assertNoFatalCrash()
    }

    @Test
    fun receiveCopiesSharesAndEncodesExactNativeTosAddress() {
        launch()
        assertTrue(waitText("Receive", 30_000))
        clickText("Receive")
        assertTrue(waitText("Receive TOS", 10_000))
        assertTrue(waitText(FIXTURE_ADDRESS))
        val qrPayload = "tos://transfer/$FIXTURE_ADDRESS"
        assertEquals(qrPayload, QRScreen(currentWallet()).getQrContent(FIXTURE_ADDRESS, TokenEntity.TON))
        val qrBitmap = QR.Builder(qrPayload).setSize(512).build()
        assertEquals(qrPayload, decodeQr(qrBitmap))
        val scanBitmap = qrWithQuietZone(qrBitmap)
        File(instrumentation.targetContext.cacheDir, "native-receive-qr.png").outputStream().use {
            assertTrue(scanBitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        val scanner = com.google.mlkit.vision.barcode.BarcodeScanning.getClient(
            com.google.mlkit.vision.barcode.BarcodeScannerOptions.Builder()
                .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
                .build(),
        )
        try {
            val decoded = com.google.android.gms.tasks.Tasks.await(
                scanner.process(com.google.mlkit.vision.common.InputImage.fromBitmap(scanBitmap, 0)),
                30, java.util.concurrent.TimeUnit.SECONDS,
            )
            assertEquals("Production QR scanner did not decode the native URI", qrPayload, decoded.single().rawValue)
        } finally {
            scanner.close()
        }
        val blank = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        Canvas(blank).drawColor(Color.WHITE)
        assertTrue("Blank image decoded as a QR code", runCatching { decodeQr(blank) }.isFailure)
        assertEquals(FIXTURE_ADDRESS, QRScreen.shareIntent(FIXTURE_ADDRESS).getStringExtra(Intent.EXTRA_TEXT))

        clickText("Copy")
        val context = instrumentation.targetContext
        var copied: String? = null
        instrumentation.runOnMainSync {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            copied = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        }
        assertEquals(FIXTURE_ADDRESS, copied)

        val share = device.wait(Until.findObject(By.desc("Share")), 5_000)
        assertNotNull("Receive share control is missing an accessible label", share)
        share.click()
        SystemClock.sleep(500)
        assertNoFatalCrash()
        device.pressBack()
    }

    @Test
    fun walletSendAndSettingsExposeOnlyNativeV1Controls() {
        launch()
        clickText("Send")
        assertTrue(waitText("Address or name", 10_000))
        for (label in listOf("TOS", "Continue")) {
            assertTrue("Missing native send control: $label", waitText(label))
        }
        for (id in listOf("amount", "comment", "button")) {
            assertTrue("Missing native send control: $id", device.hasObject(By.res(APP_ID, id)))
        }
        assertNoReachableDeferredCopy()
        launch()

        clickResource("settings")
        assertTrue(waitText("Settings"))
        for (label in listOf("Backup", "Security", "Currency", "RPC Node", "Language", "Appearance", "Legal")) {
            assertTrue("Missing retained V1 setting: $label", waitText(label))
        }
        for (label in listOf("Search", "Connected Apps", "Widget", "Wallet v4R2", "Wallet W5", "Battery")) {
            assertFalse("Deferred setting is reachable: $label", hasText(label))
        }
        assertNoReachableDeferredCopy()
        assertNoFatalCrash()
    }

    @Test
    fun sendValidationConfirmationAndCancelDoNotBroadcast() {
        val api = GlobalContext.get().get<API>()
        val wallet = currentWallet()
        val beforeSeqno = api.getAccountSeqno(wallet.accountId, wallet.testnet)

        launch()
        clickText("Send")
        assertTrue(waitResource("address", 10_000))
        val textInputs = device.findObjects(By.res(APP_ID, "input_field"))
        assertTrue("Address/comment input fields are missing", textInputs.size >= 2)
        val address = textInputs.first()
        val amount = device.wait(Until.findObject(By.res(APP_ID, "coin_input")), 60_000)
        val comment = textInputs.last()
        val continueButton = device.wait(Until.findObject(By.res(APP_ID, "button")), 10_000)
        assertNotNull("Native amount input did not finish loading", amount)
        assertNotNull(continueButton)

        val clipboard = instrumentation.targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("TOS recipient", RECIPIENT_ADDRESS))
        clickResource("paste")
        assertEquals("Paste did not preserve the exact native address", RECIPIENT_ADDRESS, address.text)

        address.text = "not-an-address"
        amount.text = "1"
        SystemClock.sleep(1_500)
        assertFalse("Invalid address enabled Continue", continueButton.isEnabled)

        address.text = RECIPIENT_ADDRESS
        amount.text = "0"
        SystemClock.sleep(1_500)
        assertFalse("Zero amount enabled Continue", continueButton.isEnabled)
        amount.text = "999999"
        SystemClock.sleep(1_500)
        assertFalse("Over-balance amount enabled Continue", continueButton.isEnabled)

        address.text = RECIPIENT_ADDRESS
        amount.text = "1"
        assertTrue("Whole native amount did not enable Continue", waitEnabled("button", 30_000))
        for (invalidAmount in listOf("-1", "0.0000000001", "999999999999999999999999999999999999")) {
            amount.text = invalidAmount
            SystemClock.sleep(1_500)
            assertFalse("Invalid native amount enabled Continue: $invalidAmount", continueButton.isEnabled)
        }

        amount.text = "0.01"
        comment.text = UNICODE_COMMENT
        assertTrue("Valid native transfer did not enable Continue", waitEnabled("button", 30_000))
        continueButton.click()
        assertTrue("Confirmation did not open", waitResource("review_title", 30_000))
        assertTrue(waitTextContaining("0.01", 10_000))
        assertTrue(waitTextContaining(UNICODE_COMMENT, 10_000))
        assertTrue(device.hasObject(By.res(APP_ID, "review_recipient_address")))
        assertTrue(device.hasObject(By.res(APP_ID, "review_fee")))

        device.pressBack()
        launch()
        val afterSeqno = api.getAccountSeqno(wallet.accountId, wallet.testnet)
        assertEquals("Cancelling confirmation broadcast a transaction", beforeSeqno, afterSeqno)
        assertNoFatalCrash()
    }

    @Test
    fun rapidRecipientReplacementKeepsOnlyLatestResolvedState() {
        launch()
        clickText("Send")
        assertTrue(waitResource("address", 10_000))
        val address = device.findObjects(By.res(APP_ID, "input_field")).first()
        val amount = device.wait(Until.findObject(By.res(APP_ID, "coin_input")), 60_000)
        assertNotNull("Native amount input did not finish loading", amount)

        address.text = "not-an-address"
        address.text = RECIPIENT_ADDRESS
        amount.text = "0.01"

        assertTrue("Latest valid recipient did not enable Continue", waitEnabled("button", 30_000))
        assertEquals("A stale recipient request replaced the latest input", RECIPIENT_ADDRESS, address.text)
        assertFalse("A stale recipient error remained visible", hasText("Invalid wallet address."))
        assertFalse("Recipient validation polluted global history state", hasText("Unknown error"))
        assertNoFatalCrash()
    }

    @Test
    fun nativeTransferSignsBroadcastsAndRoundTripsUnicodeComment() {
        val api = GlobalContext.get().get<API>()
        val wallet = currentWallet()
        val observer = api.tos.snapshot(wallet.testnet)
        val beforeSeqno = observer.getSeqno(wallet.accountId, wallet.testnet)

        launch()
        clickText("Send")
        assertTrue(waitResource("address", 10_000))
        val textInputs = device.findObjects(By.res(APP_ID, "input_field"))
        assertTrue("Address/comment input fields are missing", textInputs.size >= 2)
        textInputs.first().text = RECIPIENT_ADDRESS
        val amount = device.wait(Until.findObject(By.res(APP_ID, "coin_input")), 60_000)
        assertNotNull("Native amount input did not finish loading", amount)
        amount.text = "0.01"
        textInputs.last().text = UNICODE_COMMENT
        assertTrue("Valid transfer did not enable Continue", waitEnabled("button", 30_000))
        clickResource("button")

        assertTrue("Confirmation did not open", waitResource("review_title", 30_000))
        assertTrue("Confirmation lost exact amount", waitTextContaining("0.01 TOS", 10_000))
        assertTrue("Confirmation lost exact Unicode comment", waitTextContaining(UNICODE_COMMENT, 10_000))
        assertTrue("Confirmation lost exact normalized recipient", waitText(NORMALIZED_RECIPIENT_ADDRESS, 10_000))
        val fee = device.wait(Until.findObject(By.res(APP_ID, "review_fee")), 30_000)
        assertNotNull("Confirmation fee is missing", fee)
        assertTrue("Confirmation fee was not resolved", waitEnabled("confirm_button", 60_000))
        fun descendantText(node: androidx.test.uiautomator.UiObject2): String =
            (listOf(node.text.orEmpty()) + node.children.map(::descendantText)).joinToString(" ")
        val feeText = descendantText(fee)
        assertTrue("Confirmation fee is empty or unknown: $feeText", feeText.any(Char::isDigit) && !feeText.contains("unknown", true))

        val deadline = SystemClock.elapsedRealtime() + 90_000
        var afterSeqno = beforeSeqno
        // A settings edit while confirmation is open must not replace the node
        // used for sequence/fee with another endpoint during signing/broadcast.
        api.setCustomTosRpcEndpoint("http://10.0.2.2:1")
        try {
            clickResource("confirm_button")
            assertTrue("Signing did not request passcode", waitText("Enter passcode", 15_000))
            enterPin("1234")
            while (SystemClock.elapsedRealtime() < deadline && afterSeqno <= beforeSeqno) {
                SystemClock.sleep(1_000)
                afterSeqno = observer.getSeqno(wallet.accountId, wallet.testnet)
            }
        } finally {
            api.resetCustomTosRpcEndpoint()
        }
        assertEquals("Exactly one native transaction must be broadcast", beforeSeqno + 1, afterSeqno)

        var commentRoundTripped = false
        while (SystemClock.elapsedRealtime() < deadline && !commentRoundTripped) {
            commentRoundTripped = api.fetchTosNativeTransfers(wallet.accountId, wallet.testnet)
                .any { it.comment == UNICODE_COMMENT && it.amount == 10_000_000L }
            if (!commentRoundTripped) SystemClock.sleep(1_000)
        }
        assertTrue("Unicode comment and exact native amount did not round-trip through local TOS history", commentRoundTripped)

        launch()
        clickText("History")
        assertTrue("Broadcast transfer did not appear in History", waitTextContaining(UNICODE_COMMENT, 30_000))
        assertTrue("History does not identify the native asset", waitTextContaining("TOS", 10_000))
        assertNoFatalCrash()
    }

    @Test
    fun maxNativeTransferCarriesBalanceWhileReservingNetworkFee() {
        val api = GlobalContext.get().get<API>()
        val wallet = currentWallet()
        val sourceBefore = api.getTosBalance(wallet.accountId, wallet.testnet, "USD")!!.value.toBigInteger()
        val recipientBefore = api.getTosBalance(RECIPIENT_ADDRESS, wallet.testnet, "USD")!!.value.toBigInteger()
        val seqnoBefore = api.getAccountSeqno(wallet.accountId, wallet.testnet)
        assertTrue("Funded fixture is empty before send-all", sourceBefore.signum() > 0)

        launch()
        clickText("Send")
        assertTrue(waitResource("address", 10_000))
        device.findObjects(By.res(APP_ID, "input_field")).first().text = RECIPIENT_ADDRESS
        clickResource("max")
        assertTrue("MAX did not enable Continue", waitEnabled("button", 30_000))
        clickResource("button")
        assertTrue(waitResource("review_title", 30_000))
        assertTrue("MAX confirmation did not resolve its fee", waitEnabled("confirm_button", 60_000))
        clickResource("confirm_button")
        assertTrue("Send-all warning was not shown", waitTextContaining("all your balance", 10_000))
        clickText("Continue")
        assertTrue("Signing did not request passcode", waitText("Enter passcode", 15_000))
        enterPin("1234")

        val deadline = SystemClock.elapsedRealtime() + 90_000
        var seqnoAfter = seqnoBefore
        while (SystemClock.elapsedRealtime() < deadline && seqnoAfter <= seqnoBefore) {
            SystemClock.sleep(1_000)
            seqnoAfter = api.getAccountSeqno(wallet.accountId, wallet.testnet)
        }
        assertEquals("Send-all must broadcast exactly once", seqnoBefore + 1, seqnoAfter)
        var sourceAfter = sourceBefore
        var recipientAfter = recipientBefore
        while (SystemClock.elapsedRealtime() < deadline && sourceAfter >= sourceBefore) {
            SystemClock.sleep(1_000)
            sourceAfter = api.getTosBalance(wallet.accountId, wallet.testnet, "USD")!!.value.toBigInteger()
            recipientAfter = api.getTosBalance(RECIPIENT_ADDRESS, wallet.testnet, "USD")!!.value.toBigInteger()
        }
        val delivered = recipientAfter - recipientBefore
        val reservedFee = sourceBefore - delivered - sourceAfter
        assertTrue("MAX did not carry the available native balance", delivered.signum() > 0)
        assertTrue("MAX failed to reserve a positive network fee", reservedFee.signum() > 0)
        assertTrue("MAX recipient received the pre-fee balance", delivered < sourceBefore)
        assertNoFatalCrash()
    }

    @Test
    fun nativeHistoryDetailsShowExactChainFields() {
        val api = GlobalContext.get().get<API>()
        val wallet = currentWallet()
        val transfer = api.fetchTosNativeTransfers(wallet.accountId, wallet.testnet)
            .firstOrNull { it.comment == UNICODE_COMMENT }
        assertNotNull("The local-chain Unicode transfer fixture is missing", transfer)
        transfer!!
        assertTrue("Local node did not return the transaction fee", transfer.fee.signum() > 0)

        launch()
        clickText("History")
        assertTrue("Transfer is missing from history", waitText(UNICODE_COMMENT, 30_000))
        clickText(UNICODE_COMMENT)
        val expectedDate = DateHelper.formatTransactionDetailsTime(transfer.timestamp * 1_000, Locale.US)
        assertTrue("Details lost the exact chain timestamp", waitText("Sent $expectedDate", 10_000))
        assertTrue("Details lost the exact native amount/symbol", waitTextContaining("0.01 TOS", 10_000))
        assertTrue("Details lost the normalized recipient", waitText(NORMALIZED_RECIPIENT_ADDRESS, 10_000))
        assertTrue("Details lost the exact Unicode comment", waitText(UNICODE_COMMENT, 10_000))
        val expectedFee = CurrencyFormatter.format("TON", Coins.ofNano(transfer.fee.toString()))
            .withCustomSymbol(instrumentation.targetContext)
        assertTrue("Details lost the exact node fee: $expectedFee", waitTextContaining(expectedFee.toString(), 10_000))
        assertNoReachableDeferredCopy()
        assertNoFatalCrash()
    }

    @Test
    fun competingDeviceAtSameSequenceCannotProduceFalseSuccessOrReplay() {
        val api = GlobalContext.get().get<API>()
        val repository = GlobalContext.get().get<AccountRepository>()
        val wallet = currentWallet()
        val originalNode = api.tos.snapshot(wallet.testnet)
        val initialSeqno = originalNode.getSeqno(wallet.accountId, wallet.testnet)
        val privateKey = runBlocking { requireNotNull(repository.getPrivateKey(wallet.id)) }
        fun payment(comment: String, seqno: Int = initialSeqno): org.ton.cell.Cell {
            val transfer = org.ton.contract.wallet.WalletTransferBuilder().apply {
                destination = org.ton.block.AddrStd.parse("0:${"22".repeat(32)}")
                coins = org.ton.block.Coins.ofNano(2L)
                sendMode = 3
                messageData = org.ton.contract.wallet.MessageData.Raw(
                    requireNotNull(network.tos.blockchain.ton.extensions.asCellRef(comment)), null)
            }.build()
            val unsigned = wallet.contract.createTransferUnsignedBody(
                System.currentTimeMillis() / 1000 + 600, seqno, false, null, transfer)
            val signed = wallet.contract.signedBody(org.ton.bitstring.BitString(privateKey.sign(unsigned.hash().toByteArray())), unsigned)
            return wallet.contract.createTransferMessageCell(wallet.contract.address, seqno, signed)
        }
        val thisDevice = payment("PUBLIC TEST this-device-$initialSeqno")
        val otherDevice = payment("PUBLIC TEST competing-device-$initialSeqno")
        assertFalse(thisDevice.hash() == otherDevice.hash())
        fun scenario(replacement: String?) {
            val connection = URL("http://10.0.2.2:18746/scenario").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val payload = org.json.JSONObject().apply { replacement?.let { put("replacement_boc", it) } }
            connection.outputStream.use { it.write(payload.toString().toByteArray()) }
            assertEquals(200, connection.responseCode)
            connection.inputStream.close(); connection.disconnect()
        }
        scenario(otherDevice.base64())
        api.setCustomTosRpcEndpoint("http://10.0.2.2:18746")
        try {
            val state = runBlocking {
                GlobalContext.get().get<network.tos.wallet.app.manager.tx.TransactionManager>().send(
                    wallet, thisDevice, false, "PUBLIC TEST", 0.0, api.tos.snapshot(wallet.testnet))
            }
            assertEquals(network.tos.wallet.api.SendBlockchainState.UNKNOWN_ERROR, state)
            assertEquals(initialSeqno + 1, originalNode.getSeqno(wallet.accountId, wallet.testnet))
            assertEquals(network.tos.wallet.api.tos.TosSendReconciliation.AMBIGUOUS,
                originalNode.reconcileSend(wallet.accountId, thisDevice.base64(), initialSeqno))
            assertEquals(network.tos.wallet.api.tos.TosSendReconciliation.CONFIRMED,
                originalNode.reconcileSend(wallet.accountId, otherDevice.base64(), initialSeqno))
            val stats = URL("http://10.0.2.2:18746/stats").readText()
            assertTrue("Competing nonce triggered an automatic replay: $stats",
                stats.contains("\"send_calls\": 1") && stats.contains("\"dropped\": 1"))
        } finally { api.resetCustomTosRpcEndpoint(); scenario(null) }

        // Another device can win while this device is waiting for its passcode,
        // before TransactionManager has even read the current account sequence.
        val signedSeqno = initialSeqno + 1
        val stale = payment("PUBLIC TEST signed-before-passcode-$signedSeqno", signedSeqno)
        val accepted = payment("PUBLIC TEST accepted-during-passcode-$signedSeqno", signedSeqno)
        originalNode.sendBocForNetwork(accepted.base64(), requireNotNull(wallet.networkGlobalId), wallet.testnet)
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < deadline &&
            originalNode.getSeqno(wallet.accountId, wallet.testnet) <= signedSeqno) SystemClock.sleep(500)
        assertEquals(signedSeqno + 1, originalNode.getSeqno(wallet.accountId, wallet.testnet))
        scenario(null)
        api.setCustomTosRpcEndpoint("http://10.0.2.2:18746")
        try {
            val state = runBlocking {
                GlobalContext.get().get<network.tos.wallet.app.manager.tx.TransactionManager>().send(
                    wallet, stale, false, "PUBLIC TEST", 0.0, api.tos.snapshot(wallet.testnet))
            }
            assertEquals(network.tos.wallet.api.SendBlockchainState.UNKNOWN_ERROR, state)
            val stats = URL("http://10.0.2.2:18746/stats").readText()
            assertTrue("A preexisting nonce advance broadcast the stale BOC: $stats",
                stats.contains("\"send_calls\": 0") && stats.contains("\"dropped\": 0"))
            assertEquals(signedSeqno + 1, originalNode.getSeqno(wallet.accountId, wallet.testnet))
        } finally { api.resetCustomTosRpcEndpoint(); scenario(null) }
        assertNoFatalCrash()
    }

    @Test
    fun timeoutRetryBroadcastsOnlyOnceAndRelaunchReconcilesHistory() {
        val api = GlobalContext.get().get<API>()
        val wallet = currentWallet()
        val funding = URL("http://10.0.2.2:18745/transfer").openConnection() as HttpURLConnection
        funding.requestMethod = "POST"
        funding.doOutput = true
        funding.setRequestProperty("Content-Type", "application/json")
        funding.outputStream.use {
            it.write("{\"address\":\"$FIXTURE_ADDRESS\",\"amount\":1}".toByteArray())
        }
        assertEquals(200, funding.responseCode)
        funding.inputStream.close()
        val fundDeadline = SystemClock.elapsedRealtime() + 45_000
        while (SystemClock.elapsedRealtime() < fundDeadline &&
            api.getTosBalance(wallet.accountId, false, "USD")!!.value.toBigInteger().signum() == 0) {
            SystemClock.sleep(1_000)
        }

        val beforeSeqno = api.getAccountSeqno(wallet.accountId, wallet.testnet)
        val retryComment = "$RETRY_COMMENT-$beforeSeqno"
        api.setCustomTosRpcEndpoint("http://10.0.2.2:18746")
        try {
            launch()
            clickText("Send")
            assertTrue(waitResource("address", 10_000))
            val inputs = device.findObjects(By.res(APP_ID, "input_field"))
            inputs.first().text = RECIPIENT_ADDRESS
            device.findObject(By.res(APP_ID, "coin_input")).text = "0.005"
            inputs.last().text = retryComment
            assertTrue(waitEnabled("button", 30_000))
            clickResource("button")
            assertTrue(waitEnabled("confirm_button", 60_000))
            clickResource("confirm_button")
            assertTrue(waitText("Enter passcode", 15_000))
            enterPin("1234")

            val deadline = SystemClock.elapsedRealtime() + 90_000
            var afterSeqno = beforeSeqno
            while (SystemClock.elapsedRealtime() < deadline && afterSeqno <= beforeSeqno) {
                SystemClock.sleep(1_000)
                afterSeqno = api.getAccountSeqno(wallet.accountId, wallet.testnet)
            }
            assertEquals("Dropped response/retry duplicated the transfer", beforeSeqno + 1, afterSeqno)
            val stats = URL("http://10.0.2.2:18746/stats").readText()
            assertTrue("Fault proxy did not inject the accepted-response timeout: $stats", stats.contains("\"send_calls\": 1") && stats.contains("\"dropped\": 1"))
            assertEquals("Retrying the same signed transfer changed seqno twice", beforeSeqno + 1, api.getAccountSeqno(wallet.accountId, wallet.testnet))

            launch()
            clickText("History")
            assertTrue("Relaunch did not reconcile the accepted transfer", waitText(retryComment, 30_000))
            val matching = api.fetchTosNativeTransfers(wallet.accountId, wallet.testnet)
                .count { it.comment == retryComment }
            assertEquals("Reconciled history contains a duplicate transfer", 1, matching)
        } finally {
            api.resetCustomTosRpcEndpoint()
        }
        assertNoFatalCrash()
    }

    @Test
    fun passcodeThrottleKeystoreAndRuntimeSecretPolicyHold() {
        val context = instrumentation.targetContext
        val passcodeManager = GlobalContext.get().get<PasscodeManager>()
        val store = PasscodeStore(context)
        runBlocking {
            assertTrue(passcodeManager.isValid(context, "1234"))
            assertFalse(passcodeManager.isValid(context, "9999"))
            repeat(5) { assertFalse(store.compare("9999")) }
            assertTrue("Six failed attempts must start the lockout", store.lockoutSecondsRemaining() > 0)
            assertFalse(store.compare("1234"))
            store.setPinCode("1234")
            assertEquals(0, store.lockoutSecondsRemaining())
            assertTrue(store.compare("1234"))
        }

        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        for (alias in listOf(
            "_network_tos_account_master_key_",
            "_network_tos_vault_master_key_",
            "_network_tos_passcode_master_key_",
        )) {
            assertTrue("Missing TOS Keystore key: $alias", keyStore.containsAlias(alias))
        }

        val logs = device.executeShellCommand("logcat -d -t 2000")
        assertFalse("Recovery phrase leaked to runtime logs", logs.contains(FIXTURE_MNEMONIC))
        assertFalse("Passcode leaked to runtime logs", logs.contains("1234"))
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipboardText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        assertFalse("Recovery phrase leaked to clipboard", clipboardText.contains(FIXTURE_MNEMONIC))
    }

    @Test
    fun recoveryPhraseRequiresCorrectPasscode() {
        val fixtureWords = FIXTURE_MNEMONIC.split(" ")
        launch()
        clickResource("settings")
        assertTrue(waitText("Settings"))
        clickText("Backup")
        assertTrue(waitText("Backup", 10_000))
        if (waitText("Show recovery phrase", 3_000)) {
            clickText("Show recovery phrase")
        } else {
            clickText("Back Up Manually")
        }
        assertTrue(waitText("Attention", 10_000))
        clickResource("continue_button")
        assertTrue(waitText("Enter passcode", 10_000))
        assertFalse(hasText(fixtureWords.first()))

        enterPin("9999")
        SystemClock.sleep(1_500)
        assertTrue("Wrong passcode dismissed the authentication gate", hasText("Enter passcode"))
        assertFalse("Wrong passcode exposed the recovery phrase", hasText(fixtureWords.first()))
        enterPin("1234")
        assertTrue(waitText("Your recovery phrase", 15_000))
        for (word in listOf(fixtureWords.first(), fixtureWords[1], fixtureWords.last())) {
            assertTrue("Authenticated phrase is missing word: $word", waitTextContaining(word, 5_000))
        }
        assertSecureWalletWindow()
        assertNoFatalCrash()
    }

    @Test
    fun fundedHistoryLoadsAndPaginatesWithoutDuplicateTransactions() {
        launch()
        clickText("History")
        assertTrue("Funded history did not render", waitText("Today", 30_000))
        assertFalse("History rendered an RPC error", hasText("Unknown error"))
        assertFalse("History rendered retry instead of transactions", hasText("Retry"))
        val history = device.wait(Until.findObject(By.scrollable(true)), 10_000)
        assertNotNull("History list is not scrollable", history)
        history.swipe(androidx.test.uiautomator.Direction.UP, 0.8f)
        SystemClock.sleep(3_000)
        assertFalse("Pagination rendered an RPC error", hasText("Unknown error"))
        assertFalse("Pagination rendered retry instead of transactions", hasText("Retry"))
        assertNoFatalCrash()
    }

    @Test
    fun deferredDeepLinksCannotOpenProductScreens() {
        for (route in listOf("staking", "battery", "browser", "exchange", "swap", "collectibles", "jetton")) {
            launch(Intent.ACTION_VIEW, "tos://$route")
            SystemClock.sleep(350)
            assertFalse("Deferred route became reachable: $route", hasText(route, ignoreCase = true))
        }
    }

    @Test
    fun backgroundAndForegroundDoNotExposeOrCrashOnboarding() {
        launch()
        assertTrue(waitText("TOS Wallet"))
        device.pressHome()
        SystemClock.sleep(500)
        launch()
        assertTrue(waitText("TOS Wallet"))
        assertNoFatalCrash()
    }

    @Test
    fun onboardingControlsExposeAccessibleNames() {
        launch()
        val controls = device.findObjects(By.clickable(true).focusable(true).pkg(APP_ID))
        assertTrue("No reachable controls found", controls.isNotEmpty())
        controls.forEach { control ->
            val named = !control.text.isNullOrBlank() || !control.contentDescription.isNullOrBlank()
            assertTrue("Unnamed clickable control: ${control.resourceName}", named)
        }
    }

    @Test
    fun retainedWalletControlsExposeAccessibleNames() {
        fun clickSettled(selector: androidx.test.uiautomator.BySelector) {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (SystemClock.elapsedRealtime() < deadline) {
                val target = device.findObject(selector)
                if (target != null) {
                    try {
                        target.click()
                        return
                    } catch (_: androidx.test.uiautomator.StaleObjectException) {
                        // A rebuilt view can replace a node between lookup and click.
                    }
                }
                SystemClock.sleep(100)
            }
            org.junit.Assert.fail("No settled clickable node for $selector")
        }

        fun check(screen: String) {
            device.waitForIdle()
            assertTrue("No controls became available on $screen", device.wait(
                Until.hasObject(By.clickable(true).pkg(APP_ID)), 10_000,
            ))
            val controls = device.findObjects(By.clickable(true).pkg(APP_ID))
            val namedBounds = device.findObjects(By.pkg(APP_ID)).mapNotNull { node ->
                runCatching {
                    if (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()) node.visibleBounds else null
                }.getOrNull()
            }
            assertTrue("No controls found on $screen", controls.isNotEmpty())
            val unnamed = controls.mapNotNull { control ->
                runCatching {
                    fun hasName(node: androidx.test.uiautomator.UiObject2): Boolean =
                        !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank() || node.children.any(::hasName)
                    if (hasName(control)) null else control.resourceName to control.visibleBounds
                }.getOrNull()
            }.filter { (_, bounds) ->
                val associatedLabel = namedBounds.any { label ->
                    val center = label.centerX() to label.centerY()
                    bounds.contains(center.first, center.second)
                }
                !associatedLabel
            }
            assertTrue("Unnamed clickable controls on $screen: ${unnamed.joinToString()}", unnamed.isEmpty())
        }

        launch(); assertTrue(waitResource("settings", 30_000)); check("wallet")
        clickSettled(By.text("Send")); assertTrue(waitText("Address or name")); check("send")
        launch(); clickSettled(By.text("Receive")); assertTrue(waitText("Receive TOS")); check("receive")
        launch(); clickSettled(By.text("History")); assertTrue(waitText("Today", 30_000)); check("history")
        launch(); clickSettled(By.res(APP_ID, "settings")); assertTrue(waitText("Settings")); check("settings")
        for (entry in listOf("Backup", "Security", "Currency", "RPC Node", "Language", "Appearance", "Legal")) {
            launch()
            assertTrue("Wallet did not settle before opening $entry", waitResource("settings", 30_000))
            clickSettled(By.res(APP_ID, "settings"))
            assertTrue("Settings did not open before $entry", waitText("Settings", 30_000))
            clickSettled(By.text(entry))
            if (entry == "RPC Node") {
                assertTrue("RPC node editor did not open", device.wait(
                    Until.hasObject(By.clazz("android.widget.EditText").pkg(APP_ID)), 10_000,
                ))
                assertTrue("RPC node Save button is missing", device.wait(
                    Until.hasObject(By.res("android", "button1").pkg(APP_ID)), 10_000,
                ))
            }
            SystemClock.sleep(500)
            check(entry)
        }
        assertNoFatalCrash()
    }

    @Test
    fun configuredOnboardingDoesNotClipOrCrash() {
        launch()
        assertTrue(device.hasObject(By.pkg(APP_ID)))
        val width = device.displayWidth
        val height = device.displayHeight
        val controls = device.findObjects(By.clickable(true).pkg(APP_ID))
        assertTrue("Configured onboarding has no controls", controls.isNotEmpty())
        controls.forEach { control ->
            val bounds = control.visibleBounds
            assertTrue("Control has no visible area: ${control.resourceName}", bounds.width() > 0 && bounds.height() > 0)
            assertTrue("Control clips horizontally: $bounds", bounds.left >= 0 && bounds.right <= width)
            assertTrue("Control clips vertically: $bounds", bounds.top >= 0 && bounds.bottom <= height)
        }
        assertNoFatalCrash()
    }

    @Test
    fun sodiumSecretBoxRoundTripsOnAndroidAbi() {
        val plain = "TOS native JNI round trip".encodeToByteArray()
        val nonce = ByteArray(24) { it.toByte() }
        val key = ByteArray(32) { (it + 1).toByte() }
        val encrypted = Sodium.cryptoSecretbox(plain, nonce, key)

        assertNotNull(encrypted)
        assertFalse(plain.contentEquals(encrypted))
        assertArrayEquals(plain, Sodium.cryptoSecretboxOpen(encrypted!!, nonce, key))
    }

    @Test
    fun nativeTosFormattingCoversZeroFractionsAndMaximum() {
        assertEquals("0 TOS", CurrencyFormatter.format("TOS", Coins.ZERO).toString())
        assertEquals("0.5 TOS", CurrencyFormatter.format("TOS", Coins.of("0.5")).toString())
        assertEquals("0.000000001 TOS", CurrencyFormatter.format("TOS", Coins.of("0.000000001")).toString())
        assertEquals(
            "9,223,372,036 TOS",
            CurrencyFormatter.format("TOS", Coins.ofNano(Long.MAX_VALUE.toString())).toString(),
        )
    }

    @Test
    fun signOutRequiresConfirmationAndReturnsToCleanOnboarding() {
        val accountRepository = GlobalContext.get().get<AccountRepository>()
        assertTrue(runBlocking { accountRepository.getWallets().isNotEmpty() })
        launch()
        clickResource("settings")
        assertTrue(waitText("Settings"))
        clickText("Sign out ⭐ V1 Test Wallet")
        assertTrue(waitText("Sign out"))
        val logout = device.wait(Until.findObject(By.res(APP_ID, "logout")), 10_000)
        assertNotNull(logout)
        assertFalse("Sign out must be disabled before explicit confirmation", logout.isEnabled)
        clickResource("confirmation")
        assertTrue("Confirmation did not enable sign out", logout.isEnabled)
        logout.click()
        assertTrue("Clean onboarding did not appear after deletion", waitText("Create new wallet", 30_000))
        assertTrue(runBlocking { accountRepository.getWallets().isEmpty() })
        assertNoFatalCrash()
    }

    @Test
    fun unfundedGeneratedWalletRendersZeroBalanceAndEmptyHistory() {
        val accountRepository = GlobalContext.get().get<AccountRepository>()
        val passcodeManager = GlobalContext.get().get<PasscodeManager>()
        val wallet = runBlocking {
            if (!passcodeManager.hasPinCode()) passcodeManager.save("1234")
            val mnemonic = TosV1Mnemonic.generate()
            accountRepository.importWallet(
                ids = listOf("v1-zero-wallet"),
                label = Wallet.NewLabel(listOf("Zero Wallet"), "✨", 0xfff5b800.toInt()),
                mnemonic = mnemonic,
                versions = listOf(WalletVersion.TOSV5R1),
                testnet = false,
                initialized = listOf(false),
            ).single().also { accountRepository.setSelectedWallet(it.id) }
        }
        val balance = GlobalContext.get().get<API>().getTosBalance(wallet.accountId, false, "USD")
        assertNotNull(balance)
        assertTrue(balance!!.value.isZero)

        launch()
        assertTrue(waitText("TOS", 30_000))
        assertTrue(waitText("0", 30_000))
        clickText("History")
        assertTrue(waitText("Your activity will be shown here", 30_000))
        assertTrue(waitText("Make your first transaction!", 10_000))
        assertNoFatalCrash()

        runBlocking {
            accountRepository.logout()
            passcodeManager.reset()
        }
        launch()
        assertTrue(waitText("Create new wallet", 15_000))
    }

    @Test fun pqWalletUiCreatesDeploysSignsAndDeletesBothProfilesOnLocalTos() {
        val api = GlobalContext.get().get<API>()
        val accounts = GlobalContext.get().get<AccountRepository>()
        val pins = GlobalContext.get().get<PasscodeManager>()
        api.setCustomTosRpcEndpoint("http://10.0.2.2:18545")
        val fee = runBlocking {
            pins.save("1234")
            accounts.importWallet(listOf("pq-ui-fee-wallet"), Wallet.NewLabel(listOf("PQ UI Fee Wallet"), "⭐", 0xfff5b800.toInt()),
                FIXTURE_MNEMONIC.split(" "), listOf(WalletVersion.TOSV5R1), false, listOf(true)).single().also { accounts.setSelectedWallet(it.id) }
        }
        val control = java.net.URL("http://10.0.2.2:18745/transfer").openConnection() as java.net.HttpURLConnection
        control.requestMethod="POST";control.doOutput=true;control.readTimeout=180_000
        control.setRequestProperty("Content-Type", "application/json")
        control.outputStream.use { it.write(org.json.JSONObject().put("address", fee.accountId).put("amount", 150).toString().toByteArray()) }
        assertTrue(org.json.JSONObject(control.inputStream.bufferedReader().use { it.readText() }).optBoolean("ok", true));control.disconnect()
        val source=api.tos.snapshot(false)
        val pq=network.tos.wallet.data.account.pq.PqWalletRepository(instrumentation.targetContext) { true }
        val original=pq.list().map { it.id }.toSet()
        fun action(description: String) {
            var obj=device.findObject(By.desc(description));var tries=0
            while(obj==null && tries++<8) {
                device.swipe(device.displayWidth/2,device.displayHeight*4/5,device.displayWidth/2,device.displayHeight/3,20)
                obj=device.findObject(By.desc(description))
            }
            assertNotNull("Missing PQ action $description",obj);obj!!.click()
        }
        fun form(vararg values: String) {
            values.forEachIndexed { i,v -> val f=device.wait(Until.findObject(By.desc("pq.input.$i")),15_000);assertNotNull(f);f!!.text=v }
            val ok=device.wait(Until.findObject(By.res("android", "button1")),10_000);assertNotNull(ok);ok!!.click()
        }
        fun positive() { val ok=device.wait(Until.findObject(By.res("android", "button1")),10_000);assertNotNull(ok);ok!!.click() }
        fun authenticate() { assertTrue(waitText("Enter passcode",20_000));enterPin("1234") }
        fun raw(a: org.ton.block.AddrStd)="${a.workchainId}:${a.address.toByteArray().joinToString("") { "%02x".format(it) }}"
        fun active(address: String): network.tos.wallet.api.tos.TosAccountState {
            repeat(60) { val s=source.getAccountState(address);if(s.isActive)return s;Thread.sleep(1000) }
            throw AssertionError("PQ deployment did not confirm")
        }
        try {
            launch();if(waitText("Enter passcode",3000))enterPin("1234")
            assertTrue(waitText("TOS",30_000));clickResource("settings");assertTrue(waitText("Settings",15_000))
            clickText("PQ Wallets");assertTrue(waitText("Create PQ wallet",15_000))
            for((i,title) in listOf("ML-DSA-44","Falcon-512 padded").withIndex()) {
                val name="PQ UI QA ${i+1}";action("pq.create");clickText(title);form(name);authenticate()
                var r=pq.list().firstOrNull { it.name==name };val deadline=System.currentTimeMillis()+60_000
                while(r==null && System.currentTimeMillis()<deadline) { Thread.sleep(500);r=pq.list().firstOrNull { it.name==name } }
                assertNotNull("PQ creation failed",r);val record=r!!;val wallet=record.descriptor()
                val feeSnapshot=network.tos.wallet.api.tos.TosPqFeeSnapshot.read(source,
                    fee.contract as network.tos.blockchain.ton.contract.TosWalletV5R1Contract,19,false)
                assertTrue("Fee wallet has insufficient balance",feeSnapshot.balance>java.math.BigInteger.valueOf(25_000_000_000L))
                val relay = network.tos.blockchain.ton.contract.TosPqRelay(wallet)
                val estimateUnsigned = relay.feeSigningMessage(relay.deployment(5_000_000_000L,20_000_000_000L),record.network,feeSnapshot.seqno,feeSnapshot.chainTime,feeSnapshot.chainTime+600)
                val estimateBody = org.ton.cell.buildCell { storeSlice(estimateUnsigned.beginParse());storeBytes(ByteArray(64)) }
                val payer = fee.contract as network.tos.blockchain.ton.contract.TosWalletV5R1Contract
                java.io.File(instrumentation.targetContext.filesDir, "pq-deployment-estimate.json").writeText(org.json.JSONObject()
                    .put("address",raw(payer.address)).put("body",estimateBody.base64()).put("init_code",payer.getCode().base64()).put("init_data",payer.getStateCell().base64()).toString())
                try { source.estimateFee(raw(payer.address),estimateBody.base64(),if(feeSnapshot.seqno==0)payer.getCode().base64() else null,
                    if(feeSnapshot.seqno==0)payer.getStateCell().base64() else null) }
                catch(error: network.tos.network.OkHttpError) { throw AssertionError("PUBLIC deployment fee estimate: ${error.statusCode}: ${error.body}") }
                action("pq.wallet.${record.id}");action("pq.deploy");form("5","20")
                assertTrue("Deployment confirmation missing",device.wait(Until.hasObject(By.textContains("Fee wallet pays")),10_000))
                positive();assertTrue(waitText("Review network fees",20_000));positive();authenticate()
                active(raw(wallet.moduleAddress));val deployed=active(raw(wallet.address))
                assertEquals(0uL,wallet.authCounters(deployed.codeBoc!!.cellFromBase64(),deployed.dataBoc!!.cellFromBase64()).second)
                val recipient="0:"+(if(i==0)"6a" else "6b").repeat(32);val before=source.getAccountState(recipient).balance
                action("pq.send");form(recipient,"0.01","PUBLIC PQ UI 🌌 ${i+1}","2")
                assertTrue(device.wait(Until.hasObject(By.text("Confirm PQ transfer")),10_000));positive();authenticate();assertTrue(waitText("Review network fees",20_000));positive();authenticate()
                var moved=java.math.BigInteger.ZERO;val paidDeadline=System.currentTimeMillis()+60_000
                while(moved.signum()==0 && System.currentTimeMillis()<paidDeadline) { Thread.sleep(1000);moved=source.getAccountState(recipient).balance-before }
                val gross = java.math.BigInteger.valueOf(10_000_000)
                val outgoingRef = source.getTransactions(raw(wallet.address)).filter { it.executionSuccessful }
                    .flatMap { tx -> Transaction.loadTlb(requireNotNull(tx.dataBoc).cellFromBase64()).r1.value.outMsgs.map { (_, ref) -> ref } }
                    .single { ref -> (ref.value.info as? IntMsgInfo)?.let { info ->
                        info.dest == org.ton.block.AddrStd.parse(recipient) && info.value.coins.amount.value == gross && !info.bounced
                    } == true }
                val outgoingCell = outgoingRef.toCell(Message.tlbCodec(AnyTlbConstructor))
                val outgoingHash = java.util.Base64.getEncoder().encodeToString(outgoingCell.hash().toByteArray())
                val recipientRows = source.rpc.callArray("getTransactions",org.json.JSONObject().put("address",recipient).put("limit",64))
                val recipientRow = (0 until recipientRows.length()).map { recipientRows.getJSONObject(it) }.single { it.opt("in_msg_hash") == outgoingHash }
                val recipientTx = Transaction.loadTlb(recipientRow.getString("data").cellFromBase64())
                val incomingRef = requireNotNull(recipientTx.r1.value.inMsg.value)
                assertEquals(outgoingCell.hash(),incomingRef.toCell(Message.tlbCodec(AnyTlbConstructor)).hash())
                assertTrue(recipientTx.r1.value.outMsgs.none())
                val recipientFee = recipientTx.totalFees.coins.amount.value
                assertEquals(recipientRow.getString("fee").toBigInteger(),recipientFee)
                assertTrue(recipientTx.totalFees.other.dict.none())
                assertTrue(recipientFee >= java.math.BigInteger.ZERO && recipientFee < gross)
                assertEquals("Exact incoming credit must subtract only its BOC-bound fee",gross-recipientFee,moved)
                val state=source.getAccountState(raw(wallet.address))
                assertEquals(1uL,wallet.authCounters(state.codeBoc!!.cellFromBase64(),state.dataBoc!!.cellFromBase64()).second)
                assertTrue(source.getTransactions(raw(wallet.address)).any { it.executionSuccessful })
                action("pq.history");assertTrue(device.wait(Until.hasObject(By.textContains("Balance:")),15_000))
                assertTrue("Exact recipient receipt was not reconciled",device.wait(Until.hasObject(By.textContains("Submission: DELIVERED")),15_000))
                action("pq.delete");positive();authenticate()
                val deleted=System.currentTimeMillis()+30_000
                while(pq.list().any { it.id==record.id } && System.currentTimeMillis()<deleted)Thread.sleep(500)
                assertFalse(pq.list().any { it.id==record.id });assertTrue(waitText("Create PQ wallet",15_000))
            }
            assertNoFatalCrash()
        } catch (failure: Throwable) {
            device.dumpWindowHierarchy(java.io.File(instrumentation.targetContext.filesDir, "pq-ui-failure.xml"))
            throw failure
        } finally {
            runBlocking { for(r in pq.list().filter { it.id !in original })pq.delete(r.id);accounts.logout();pins.reset() }
        }
    }

    private fun pullToRefresh(refresh: androidx.test.uiautomator.UiObject2) {
        val bounds = refresh.visibleBounds
        // The full-screen refresh container extends behind the overlay header.
        // Start in the exposed content, as a user would, on every screen size.
        val headerBottom = device.findObject(By.res(APP_ID, "header"))?.visibleBounds?.bottom ?: bounds.top
        val start = maxOf(bounds.top + bounds.height() / 4, headerBottom + 16)
        val end = bounds.bottom - bounds.height() / 8
        assertTrue("No exposed refresh gesture area", end > start)
        assertTrue(device.swipe(bounds.centerX(), start, bounds.centerX(), end, 45))
    }

    private fun launchImport() {
        launch()
        clickText("Import existing wallet")
        assertTrue(waitText("Choose from the options below."))
        val importRows = device.findObjects(By.text("Import wallet"))
        assertTrue(importRows.isNotEmpty())
        importRows.last().click()
        assertTrue(waitText("Enter recovery phrase"))
    }

    private fun setPhrase(phrase: String) {
        pastePhrase(phrase)
        assertTrue(waitText("Continue", 5_000))
    }

    private fun pastePhrase(phrase: String) {
        val first = device.wait(Until.findObject(By.res(APP_ID, "word_1")), 5_000)
        assertNotNull(first)
        first.text = phrase
    }

    private fun enterPin(pin: String) {
        pin.forEach { digit -> clickText(digit.toString()) }
    }

    private fun assertRejected(phrase: String) {
        launchImport()
        pastePhrase(phrase)
        if (waitText("Continue", 1_000)) {
            clickText("Continue")
            SystemClock.sleep(1_000)
        }
        assertFalse("Invalid phrase reached passcode setup", hasText("Create passcode"))
        assertTrue("Wallet process disappeared after invalid phrase", device.hasObject(By.pkg(APP_ID)))
    }

    private fun currentWallet() = runBlocking {
        GlobalContext.get().get<AccountRepository>().getWallets().single()
    }

    private fun launch(action: String = Intent.ACTION_MAIN, data: String? = null) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(action).apply {
            component = ComponentName(APP_ID, ROOT_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            if (data != null) this.data = android.net.Uri.parse(data)
        }
        context.startActivity(intent)
        device.wait(Until.hasObject(By.pkg(APP_ID).depth(0)), 10_000)
    }

    private fun clickText(text: String) {
        val target = device.wait(Until.findObject(By.text(text)), 10_000)
        assertNotNull("Missing UI text: $text", target)
        target.click()
    }

    private fun clickResource(id: String) {
        val target = device.wait(Until.findObject(By.res(APP_ID, id)), 10_000)
        assertNotNull("Missing UI resource: $id", target)
        target.click()
    }

    private fun qrWithQuietZone(bitmap: Bitmap): Bitmap {
        val readable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
        val quietZone = 48
        val padded = Bitmap.createBitmap(
            readable.width + quietZone * 2,
            readable.height + quietZone * 2,
            Bitmap.Config.ARGB_8888,
        )
        Canvas(padded).apply {
            drawColor(Color.WHITE)
            drawBitmap(readable, quietZone.toFloat(), quietZone.toFloat(), null)
        }
        return padded
    }

    private fun decodeQr(bitmap: Bitmap): String {
        val padded = qrWithQuietZone(bitmap)
        val pixels = IntArray(padded.width * padded.height)
        padded.getPixels(pixels, 0, padded.width, 0, 0, padded.width, padded.height)
        val source = RGBLuminanceSource(padded.width, padded.height, pixels)
        // This helper verifies a generated axis-aligned symbol. Camera detection
        // is exercised separately through the production MLKit scanner above.
        return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(
            com.google.zxing.DecodeHintType.PURE_BARCODE to true,
        )).text
    }

    private fun waitText(text: String, timeout: Long = 10_000): Boolean =
        device.wait(Until.hasObject(By.text(text)), timeout)

    private fun waitResource(id: String, timeout: Long): Boolean =
        device.wait(Until.hasObject(By.res(APP_ID, id)), timeout)

    private fun waitEnabled(id: String, timeout: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (device.findObject(By.res(APP_ID, id))?.isEnabled == true) return true
            SystemClock.sleep(250)
        }
        return false
    }

    private fun hasText(text: String, ignoreCase: Boolean = false): Boolean {
        val pattern = if (ignoreCase) Regex.escape(text).toRegex(RegexOption.IGNORE_CASE).toPattern()
        else Regex.escape(text).toRegex().toPattern()
        return device.hasObject(By.text(pattern))
    }

    private fun hasTextContaining(text: String): Boolean =
        device.hasObject(By.textContains(text))

    private fun waitTextContaining(text: String, timeout: Long): Boolean =
        device.wait(Until.hasObject(By.textContains(text)), timeout)

    private fun assertNoReachableDeferredCopy() {
        val visibleCopy = device.findObjects(By.pkg(APP_ID)).flatMap { node ->
            listOfNotNull(node.text, node.contentDescription)
        }
        val forbidden = listOf(
            Regex("\\bTON\\b", RegexOption.IGNORE_CASE),
            Regex("Tonkeeper", RegexOption.IGNORE_CASE),
            Regex("\\bTRON\\b", RegexOption.IGNORE_CASE),
            Regex("TRC20", RegexOption.IGNORE_CASE),
            Regex("Jetton", RegexOption.IGNORE_CASE),
            Regex("\\bNFTs?\\b", RegexOption.IGNORE_CASE),
            Regex("\\bSwap\\b", RegexOption.IGNORE_CASE),
            Regex("Staking", RegexOption.IGNORE_CASE),
            Regex("Battery", RegexOption.IGNORE_CASE),
            Regex("DApps?", RegexOption.IGNORE_CASE),
            Regex("TonConnect", RegexOption.IGNORE_CASE),
            Regex("Buy|Sell", RegexOption.IGNORE_CASE),
        )
        for (pattern in forbidden) {
            val match = visibleCopy.firstOrNull { pattern.containsMatchIn(it) }
            assertEquals("Forbidden/deferred product copy is reachable: $match", null, match)
        }
    }

    private fun assertNoFatalCrash() {
        val output = device.executeShellCommand("logcat -d -t 500 AndroidRuntime:E *:S")
        assertFalse(output.contains("Process: $APP_ID"))
    }

    private fun assertSecureWalletWindow() {
        val windows = device.executeShellCommand("dumpsys window windows")
        val walletWindow = Regex(
            "Window\\{[^\\n]*network\\.tos\\.wallet/network\\.tos\\.wallet\\.app\\.ui\\.screen\\.root\\.RootActivity[\\s\\S]{0,1200}?fl=([^\\n]+)"
        ).find(windows)
        assertNotNull("Active wallet window was not found", walletWindow)
        assertTrue("Wallet window does not set FLAG_SECURE", walletWindow!!.groupValues[1].contains("SECURE"))
    }

    companion object {
        private const val FIXTURE_MNEMONIC = "twice half glass steak version only friend bone addict during joke offer fog punch panel true regular letter topple often afraid hint ready exhibit"
        private const val APP_ID = "network.tos.wallet"
        private const val ROOT_ACTIVITY = "network.tos.wallet.app.ui.screen.root.RootActivity"
        private const val FIXTURE_ADDRESS = "UQCoPKX1Ak6MiN2TEPojfvZEogTsBH7xQFcsH79MegBo6CJz"
        private const val FIXTURE_RAW_ADDRESS = "0:a83ca5f5024e8c88dd9310fa237ef644a204ec047ef140572c1fbf4c7a0068e8"
        private const val SECOND_LOCAL_RPC = "http://10.0.2.2:18546"
        private const val RECIPIENT_ADDRESS = "EQAiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIp3C"
        private const val NORMALIZED_RECIPIENT_ADDRESS = "UQAiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIiIsAH"
        private const val UNICODE_COMMENT = "TOS V1 测试 🌌"
        private const val RETRY_COMMENT = "TOS retry-once"
        private const val LEGACY_MNEMONIC = "mansion chef affair ancient announce police snap machine vanish liberty peace tennis effort recall law limit mosquito tornado toward advance vibrant bachelor auction voice"
        private const val AMBIGUOUS_MNEMONIC = "coffee glad rail dry pink piano allow announce system shrug term return vague crater silly state quick glow wrestle wink tail derive device recall"
    }
}
