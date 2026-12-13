package network.tos.wallet

import android.content.ComponentName
import android.content.Intent
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import network.tos.security.Security
import network.tos.security.pq.*
import network.tos.wallet.api.API
import network.tos.wallet.data.account.AccountRepository
import network.tos.wallet.data.account.pq.QuantumCreationRecord
import network.tos.wallet.data.account.pq.QuantumNetworkProfile
import network.tos.wallet.data.passcode.PasscodeManager
import network.tos.wallet.data.passcode.source.PasscodeStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.math.BigInteger

/** Run each UI case in a cleared disposable installation. Live creation requires a fresh chain anchor. */
@RunWith(AndroidJUnit4::class)
class QuantumCreationUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private var coldRecovery = false
    private var privateBackupExport = false
    private var displayedBackup: List<String>? = null
    private val revisitBackupChallenge get() = InstrumentationRegistry.getArguments().getString("quantumBackupBackNavigation") == "true"
    @get:Rule val failureEvidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            if (InstrumentationRegistry.getArguments().getString("quantumPrepareProbeFunding") == "true") runCatching {
                // Proof-session state contains only public chain trust/checkpoint data, never custody material.
                val wallet = runBlocking { repository.getWallets() }.single()
                val id = java.util.UUID.fromString(wallet.id)
                require(id.toString() == wallet.id)
                val checkpoint = File(context.noBackupFilesDir, "quantum-proof-checkpoints/$id/checkpoint.json")
                check(checkpoint.length() in 1..1048576)
                File(context.cacheDir, "quantum-proof-failure-public.json").writeText(org.json.JSONObject()
                    .put("wallet_id", id.toString()).put("observed_at", System.currentTimeMillis() / 1000)
                    .put("checkpoint_text", checkpoint.readText()).toString())
            }
            // Capture before runner cleanup closes the failed product screen.
            runCatching { captureActualPaymentStatus() }
            val secretScreen = privateBackupExport || coldRecovery || revisitBackupChallenge || device.hasObject(By.text("Back up your recovery phrase")) ||
                device.hasObject(By.text("Confirm your recovery phrase"))
            if (!secretScreen) runCatching { device.dumpWindowHierarchy(File(context.cacheDir, "quantum-ui-failure.xml")) }
            if (!secretScreen) runCatching { device.takeScreenshot(File(context.cacheDir, "quantum-ui-failure.png")) }
            File(context.cacheDir, "quantum-ui-failure.txt").writeText(description.displayName + "\n" + error.toString())
        }
    }
    private val repository get() = GlobalContext.get().get<AccountRepository>()
    private val api get() = GlobalContext.get().get<API>()
    /** Diagnostics only: read the rendered status TextView even when it is outside the scroll viewport. */
    private fun captureActualPaymentStatus() {
        var text = "[No attached actual payment status TextView]"
        instrumentation.runOnMainSync {
            val activities = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filter { it.packageName == context.packageName }
            val matches = arrayListOf<android.view.View>()
            activities.forEach { it.window.decorView.findViewsWithText(matches, "quantum.payment.status",
                android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION) }
            val statuses = matches.filter { it.contentDescription?.toString() == "quantum.payment.status" }
                .filterIsInstance<android.widget.TextView>()
            if (statuses.isNotEmpty()) text = statuses.joinToString("\n") { it.text.toString() }
            val recoveryViews = arrayListOf<android.view.View>()
            activities.forEach { it.window.decorView.findViewsWithText(recoveryViews, "quantum.recovery.status",
                android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION) }
            val recovery = recoveryViews.filter { it.contentDescription?.toString() == "quantum.recovery.status" }
                .filterIsInstance<android.widget.TextView>()
            if (recovery.isNotEmpty()) text += "\nRecovery: " + recovery.joinToString("\n") { it.text.toString() }
            val fragments = java.util.ArrayDeque<androidx.fragment.app.Fragment>()
            activities.filterIsInstance<androidx.fragment.app.FragmentActivity>().forEach {
                fragments.addAll(it.supportFragmentManager.fragments)
            }
            var visited = 0
            while (fragments.isNotEmpty() && visited++ < 128) {
                val fragment = fragments.removeFirst()
                if (fragment.javaClass.name in setOf("network.tos.wallet.app.ui.screen.pq.QuantumRecoveryControlScreen",
                        "network.tos.wallet.app.ui.screen.pq.QuantumPaymentScreen")) {
                    runCatching {
                        val field = fragment.javaClass.getDeclaredField("diagnosticFailureStack").apply { isAccessible = true }
                        (field.get(fragment) as? String)?.let { text += "\n${fragment.javaClass.simpleName} debug frames: " + it }
                    }
                }
                if (fragment.isAdded) fragments.addAll(fragment.childFragmentManager.fragments)
            }
        }
        File(context.cacheDir, "quantum-ui-failure-status.txt").writeText(text.take(16384))
    }
    private fun launch(pending: Boolean = false) {
        if (!pending) assertTrue(runBlocking { repository.getWallets().isEmpty() })
        context.startActivity(Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(context.packageName, "network.tos.wallet.app.ui.screen.root.RootActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        assertTrue(device.wait(Until.hasObject(By.text("Create new wallet")), 15000))
    }
    private fun chooseQuantumRecovery(algorithm: String = "ML-DSA-44") {
        click("Restore Quantum Wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Choose the PRIMARY signing algorithm")), 15000))
        for (algorithm in listOf("ML-DSA-44", "ML-DSA-65", "ML-DSA-87")) {
            assertTrue(device.hasObject(By.textStartsWith(algorithm)))
        }
        checkNotNull(device.findObject(By.textStartsWith(algorithm))).click()
    }

    private fun click(text: String) { checkNotNull(device.wait(Until.findObject(By.text(text)), 15000)) { "Missing $text" }.click() }
    private fun pin() {
        val pad = By.res(context.packageName, "num_pad")
        assertTrue(device.wait(Until.hasObject(pad), 15000))
        "1234".forEachIndexed { index, digit ->
            var center: android.graphics.Point? = null
            repeat(3) { attempt ->
                if (center == null) {
                    device.waitForIdle(3000)
                    val key = checkNotNull(device.wait(Until.findObject(By.text(digit.toString()).enabled(true)
                        .hasAncestor(pad)), 10000)) { "Missing actual passcode key at index $index" }
                    try {
                        val bounds = key.visibleBounds
                        check(!bounds.isEmpty) { "Passcode key is not visible at index $index" }
                        center = android.graphics.Point(bounds.centerX(), bounds.centerY())
                    } catch (_: androidx.test.uiautomator.StaleObjectException) {
                        // Only retry the accessibility snapshot, BEFORE any touch is dispatched.
                        File(context.cacheDir, "quantum-pin-driver.log").appendText("key_index=$index stale_snapshot_attempt=$attempt\n")
                    }
                }
            }
            val point = checkNotNull(center) { "Passcode key did not stabilize at index $index" }
            assertTrue("Actual passcode touch was rejected at index $index", device.click(point.x, point.y))
            File(context.cacheDir, "quantum-pin-driver.log").appendText("key_index=$index one_touch_dispatched\n")
            device.waitForIdle(3000)
        }
    }
    private fun resource(id: String) = checkNotNull(device.wait(Until.findObject(By.res(context.packageName, id)), 15000))

    @androidx.annotation.RequiresApi(26)
    private fun capturePublicHistoryPage() {
        var resumed: android.app.Activity? = null
        instrumentation.runOnMainSync {
            resumed = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .firstOrNull { it.packageName == context.packageName }
        }
        val activity = checkNotNull(resumed)
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val frame = java.util.concurrent.CountDownLatch(1)
        var originalFlags = 0
        instrumentation.runOnMainSync {
            originalFlags = activity.window.attributes.flags
            // Only the disposable public history page is captured. Production
            // privacy defaults and failure/secret screens are never changed.
            activity.window.clearFlags(secure)
            activity.window.decorView.postOnAnimation { frame.countDown() }
        }
        try {
            assertTrue("Product page must normally retain FLAG_SECURE", (originalFlags and secure) != 0)
            assertTrue(frame.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val file = File(context.cacheDir, "quantum-history-product.png")
            var size = intArrayOf(0, 0)
            var captureFlags = 0
            instrumentation.runOnMainSync {
                size = intArrayOf(activity.window.decorView.width, activity.window.decorView.height)
                captureFlags = activity.window.attributes.flags
            }
            assertEquals("Window must allow this public test capture", 0, captureFlags and secure)
            val image = android.graphics.Bitmap.createBitmap(size[0], size[1], android.graphics.Bitmap.Config.ARGB_8888)
            val copied = java.util.concurrent.CountDownLatch(1)
            var copyStatus = android.view.PixelCopy.ERROR_UNKNOWN
            instrumentation.runOnMainSync {
                android.view.PixelCopy.request(activity.window, image, { status ->
                    copyStatus = status; copied.countDown()
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            }
            assertTrue(copied.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("Actual Window frame must be copied", android.view.PixelCopy.SUCCESS, copyStatus)
            file.outputStream().use { assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            val visible = (200 until image.height - 200 step 16).any { y ->
                (0 until image.width step 16).any { x ->
                    val pixel = image.getPixel(x, y)
                    maxOf(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel)) > 80
                }
            }
            image.recycle()
            assertTrue("History screenshot must contain actual page content", visible)
        } finally {
            instrumentation.runOnMainSync {
                if ((originalFlags and secure) != 0) activity.window.addFlags(secure) else activity.window.clearFlags(secure)
            }
        }
        var restored = false
        instrumentation.runOnMainSync { restored = (activity.window.attributes.flags and secure) != 0 }
        assertTrue("Product privacy flag must be restored after evidence capture", restored)
    }

    /** Read only the displayed backup, never repository custody or test fixtures. */
    private fun confirmDisplayedQuantumBackup() {
        click("Reveal recovery phrase")
        assertTrue(device.wait(Until.hasObject(By.text("I have written it down")), 30000))
        val words = arrayListOf<String>()
        instrumentation.runOnMainSync {
            val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).single()
            fun visit(view: android.view.View) {
                if (view is uikit.widget.PhraseWord) words.add(view.text.toString().substringAfter(".  "))
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
            visit(activity.window.decorView)
        }
        assertEquals("Displayed recovery word count", 24, words.size)
        click("I have written it down")
        assertTrue(device.wait(Until.hasObject(By.text("Confirm your recovery phrase")), 15000))
        val inputs = device.findObjects(By.res(context.packageName, "word_input_text"))
        assertEquals(3, inputs.size)
        inputs.forEach { input ->
            val index = input.parent.findObject(By.res(context.packageName, "word_input_index"))
                .text.removeSuffix(":").toInt() - 1
            input.text = words[index]
        }
        if (coldRecovery) displayedBackup = words.toList()
        try {
            device.pressBack()
            click("Confirm and continue")
            assertTrue(device.wait(Until.hasObject(By.text("Customize your Wallet")), 15000))
            if (revisitBackupChallenge) {
                device.pressBack()
                if (!device.wait(Until.hasObject(By.text("Confirm your recovery phrase")), 3000)) device.pressBack()
                assertTrue("Back navigation must restore the backup challenge", device.wait(Until.hasObject(By.text("Confirm your recovery phrase")), 15000))
                val repeated = device.findObjects(By.res(context.packageName, "word_input_text"))
                assertEquals(3, repeated.size)
                repeated.forEach { input ->
                    val index = input.parent.findObject(By.res(context.packageName, "word_input_index"))
                        .text.removeSuffix(":").toInt() - 1
                    input.text = words[index]
                }
                device.pressBack()
                click("Confirm and continue")
                assertTrue(device.wait(Until.hasObject(By.text("Customize your Wallet")), 15000))
            }
        } finally { words.clear() }
    }

    @Test fun temporaryProofCleanupRemovesNativeFilesAndRefusesUnexpectedEntries() {
        val id = java.util.UUID.randomUUID()
        val session = QuantumProofSession(context, id, "{}".toByteArray())
        val directory = File(context.noBackupFilesDir, "quantum-proof-checkpoints/$id")
        fun owned(name: String, bytes: ByteArray) = File(directory, name).also {
            it.writeBytes(bytes); android.system.Os.chmod(it.absolutePath, 0x180)
        }
        try {
            owned("checkpoint.json", "{}".toByteArray())
            owned("checkpoint.lock", byteArrayOf())
            owned("initialized", byteArrayOf(1))
            val unexpected = owned("unrelated", byteArrayOf(7))
            assertTrue(runCatching { session.removeCheckpoint() }.isFailure)
            assertTrue(File(directory, "checkpoint.json").exists())
            assertArrayEquals(byteArrayOf(7), unexpected.readBytes())
            assertTrue(unexpected.delete())
            val marker = File(directory, "initialized")
            assertTrue(marker.delete())
            android.system.Os.symlink(File(directory, "checkpoint.json").absolutePath, marker.absolutePath)
            assertTrue(runCatching { session.removeCheckpoint() }.isFailure)
            assertTrue(File(directory, "checkpoint.json").exists())
            android.system.Os.remove(marker.absolutePath)
            owned("initialized", byteArrayOf(1))
            session.removeCheckpoint()
            assertFalse(directory.exists())
        } finally { directory.deleteRecursively() }
    }

    @Test fun localNetworkCreatesWithMandatoryBackupAndProtectedKeys() {
        val args = InstrumentationRegistry.getArguments()
        val profile = QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash")))
        api.setCustomTosRpcEndpoint(requireNotNull(args.getString("quantumRpc")))
        profile.save(context)
        launch(); click("Create new wallet")
        val reachedPin = device.wait(Until.hasObject(By.text("Create passcode")), 30000)
        if (!reachedPin) runBlocking { repository.preflightQuantumNetwork() }
        assertTrue("Creation did not reach PIN after successful network preflight", reachedPin); pin()
        assertTrue(device.wait(Until.hasObject(By.text("Re-enter passcode")), 15000)); pin()
        val version = args.getString("quantumWalletVersion", "1").toInt()
        val selectedAlgorithm = when (version) {
            1 -> "ML-DSA-44"
            2 -> "ML-DSA-87"
            3 -> "ML-DSA-65"
            else -> error("Unsupported test wallet version")
        }
        val selector = resource("select_primary_algorithm")
        assertTrue(selector.text.startsWith("ML-DSA-44"))
        if (version != 1) {
            selector.click()
            checkNotNull(device.wait(Until.findObject(By.textStartsWith(selectedAlgorithm)), 15000)).click()
            assertTrue(selector.text.startsWith(selectedAlgorithm))
        }
        confirmDisplayedQuantumBackup()
        resource("input_field").text = "Quantum local backup"
        resource("label_button").click(); pin()
        val deadline = android.os.SystemClock.elapsedRealtime() + 90000
        var wallets = runBlocking { repository.getWallets() }
        while (wallets.isEmpty() && android.os.SystemClock.elapsedRealtime() < deadline) {
            assertFalse(device.hasObject(By.text("Wallet creation did not finish")))
            android.os.SystemClock.sleep(500); wallets = runBlocking { repository.getWallets() }
        }
        val wallet = wallets.single()
        assertTrue(wallet.isQuantum)
        assertNull(wallet.classicalPublicKey)
        assertNull(runBlocking { repository.getPrivateKey(wallet.id) })
        assertTrue(device.wait(Until.hasObject(By.text("TOS")), 30000))
        assertEquals(wallet.id, runBlocking { repository.getSelectedWallet() }?.id)
        val record = QuantumCreationRecord.decode(File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").readBytes())
        assertEquals(profile.globalId, record.profile.globalId)
        assertEquals(profile.rootHash, record.profile.rootHash)
        assertEquals(profile.fileHash, record.profile.fileHash)
        assertEquals(wallet.quantumIdentity, record.identity)
        val authority = record.identity.wallet.initialAuthority
        assertEquals(version, authority.contract.version)
        val binding = QuantumSeedVault.Context(authority.namespace, authority.globalId, 0, 0, authority.contract)
        val prefs = Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true)
        val vault = QuantumSeedVault(prefs)
        val key = QuantumDeviceKey.get(false)
        assertArrayEquals(authority.primaryKey, vault.publicKey(wallet.id, QuantumRole.PRIMARY, binding, key))
        assertArrayEquals(authority.rescueKey, vault.publicKey(wallet.id, QuantumRole.RESCUE, binding, key))
        File(context.cacheDir, "quantum-local-backup-public.json").writeBytes(record.encode())
        if (coldRecovery) {
            coldControl("stage", org.json.JSONObject().put("words", org.json.JSONArray(checkNotNull(displayedBackup)))
                .put("public", publicRecoveryIdentity(record)))
            displayedBackup = null
        }
    }

    /** Actual App entropy, authentication, system document grant, write/readback and production inspection. */
    @Test fun createdWalletExportsEncryptedFileThroughSystemPicker() {
        privateBackupExport = true // Never dump an App hierarchy/screenshot on this test's failure.
        localNetworkCreatesWithMandatoryBackupAndProtectedKeys()
        val wallet = runBlocking { repository.getWallets() }.single()
        val record = QuantumCreationRecord.decode(File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").readBytes())
        val backups = GlobalContext.get().get<network.tos.wallet.data.backup.BackupRepository>()
        if (InstrumentationRegistry.getArguments().getString("quantumRecoveryControlSigning") == "true") {
            deployCreatedWalletForRecoveryControl(wallet, record)
        }
        fun backupCount() = runBlocking { backups.stream.first().count { it.walletId == wallet.id } }
        val initialCount = backupCount()
        instrumentation.runOnMainSync {
            val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filterIsInstance<network.tos.wallet.app.ui.screen.root.RootActivity>().single()
            // Navigation only; all export business actions use the real visible controls.
            activity.add(network.tos.wallet.app.ui.screen.backup.main.BackupScreen.newInstance(wallet))
        }
        checkNotNull(device.wait(Until.findObject(By.desc("quantum.backup.export")), 15000)).click()
        assertTrue(device.wait(Until.hasObject(By.desc("quantum.backup.export.password")), 15000))
        val random = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val password = android.util.Base64.encodeToString(random, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE).toCharArray()
        random.fill(0)
        fun fillPasswords() {
            instrumentation.runOnMainSync {
                val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).single { it.packageName == context.packageName }
                for (identifier in listOf("quantum.backup.export.password", "quantum.backup.export.confirmation")) {
                    val found = arrayListOf<android.view.View>()
                    activity.window.decorView.findViewsWithText(found, identifier, android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    val field = found.filterIsInstance<android.widget.EditText>().single { it.contentDescription == identifier }
                    // Do not put the secret in Espresso action descriptions or failure assertions.
                    field.setText(password, 0, password.size)
                }
            }
        }
        fun startSave() {
            fillPasswords()
            val button = checkNotNull(device.wait(Until.findObject(By.desc("quantum.backup.export.create").enabled(true)), 10000))
            button.click(); pin()
            assertTrue("Expected real system CreateDocument", device.wait(Until.hasObject(By.pkg("com.android.documentsui")), 90000))
        }
        val createdDocument = java.util.concurrent.atomic.AtomicReference<String>()
        val documentObserver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                createdDocument.set(intent?.getStringExtra("documentId"))
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(context, documentObserver,
            android.content.IntentFilter("network.tos.wallet.test.EXPORT_DOCUMENT_CREATED"),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        try {
            startSave()
            // API24 Back first dismisses the filename keyboard or roots drawer.
            repeat(3) {
                if (device.hasObject(By.pkg("com.android.documentsui"))) {
                    device.pressBack()
                    device.wait(Until.hasObject(By.desc("quantum.backup.export.create")), 2000)
                }
            }
            assertTrue(device.wait(Until.hasObject(By.desc("quantum.backup.export.create")), 15000))
            assertEquals(initialCount, backupCount())
            assertTrue(File(context.noBackupFilesDir, "quantum-backup-export").listFiles()!!.isEmpty())
            startSave()
            if (device.wait(Until.findObject(By.res("android", "title").text("Public TOS backup fixtures")), 1500) == null) {
                checkNotNull(device.wait(Until.findObject(By.desc("Show roots")), 10000)).click()
            }
            var selectedRoot = false
            repeat(3) {
                if (!selectedRoot) {
                    device.waitForIdle(3000)
                    try {
                        checkNotNull(device.wait(Until.findObject(By.res("android", "title").text("Public TOS backup fixtures")), 10000)).click()
                        selectedRoot = true
                    } catch (_: androidx.test.uiautomator.StaleObjectException) {
                        // Re-query only the real system row after its drawer animation.
                    }
                }
            }
            assertTrue("System destination root must be selected", selectedRoot)
            checkNotNull(device.wait(Until.findObject(By.text(java.util.regex.Pattern.compile("(?i)save")).enabled(true)), 10000)).click()
            assertTrue("Export must confirm successful readback", device.wait(Until.hasObject(By.desc("quantum.backup.export.status")
                .textStartsWith("Encrypted backup saved and read back successfully.")), 45000))
            assertEquals(initialCount + 1, backupCount())
            assertTrue(File(context.noBackupFilesDir, "quantum-backup-export").listFiles()!!.isEmpty())
            val id = createdDocument.get().orEmpty()
            assertTrue("Expected only a public document identifier", id.matches(Regex("saved-[0-9a-f-]{36}")))
            val uri = android.provider.DocumentsContract.buildDocumentUri("${instrumentation.context.packageName}.public.backups", id)
            val cipher = checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(count > 0 && output.size() + count <= 262201)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            try {
                fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val inspection = QuantumBackupInspection.inspect(cipher, password.copyOf(), record.profile.globalId,
                    hex(record.profile.rootHash), hex(record.profile.fileHash), record.identity.wallet.initialAuthority.namespace)
                assertEquals(record.identity, inspection.birth)
                assertEquals(setOf(QuantumRole.PRIMARY, QuantumRole.RESCUE), inspection.roles.map { it.role }.toSet())
                assertTrue(inspection.roles.all { it.account == 0L && it.generation == 0L && it.sourceProfile == 2 })
                if (InstrumentationRegistry.getArguments().getString("quantumEncryptedColdRecovery") == "true") {
                    coldControl("stage-file", org.json.JSONObject().put("password", String(password))
                        .put("documentId", id).put("public", publicRecoveryIdentity(record))
                        .put("cipherSha256", java.security.MessageDigest.getInstance("SHA-256").digest(cipher)
                            .joinToString("") { "%02x".format(it) }))
                }
                File(context.cacheDir, "quantum-created-export-public.json").writeText(org.json.JSONObject()
                    .put("cipherBytes", cipher.size).put("cancelDidNotRegister", true).put("savedAndReadBack", true)
                    .put("cipherSha256", java.security.MessageDigest.getInstance("SHA-256").digest(cipher).joinToString("") { "%02x".format(it) })
                    .toString())
            } finally { cipher.fill(0) }
        } finally { password.fill('\u0000'); context.unregisterReceiver(documentObserver) }
    }

    @Test fun encryptedFileRestoresAfterUninstallWithSameIdentityAndRecoveryIsolation() {
        privateBackupExport = true
        assertTrue(runBlocking { repository.getWallets() }.isEmpty())
        assertFalse(runBlocking { GlobalContext.get().get<PasscodeManager>().hasPinCode() })
        assertFalse(File(context.noBackupFilesDir, "quantum-creation").exists())
        assertFalse(File(context.noBackupFilesDir, "quantum-recovery-records").exists())
        assertEquals("R2 device wrapping key absent", assertThrows(IllegalStateException::class.java) { QuantumDeviceKey.get(false) }.message)
        val args = InstrumentationRegistry.getArguments()
        val profile = QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash")))
        profile.save(context); api.setCustomTosRpcEndpoint(requireNotNull(args.getString("quantumRpc")))
        val payload = coldControl("restore-file")
        val password = payload.getString("password").toCharArray()
        payload.remove("password")
        try {
            launch(); click("Import existing wallet")
            checkNotNull(device.wait(Until.findObject(By.res(context.packageName, "action_cell_title").text("Import wallet")), 10000)).click()
            checkNotNull(device.wait(Until.findObject(By.res(context.packageName, "quantum_backup_file")), 10000)).click()
            pin(); pin()
            checkNotNull(device.wait(Until.findObject(By.desc("quantum.backup.choose")), 15000)).click()
            assertTrue(device.wait(Until.hasObject(By.pkg("com.android.documentsui")), 15000))
            if (device.wait(Until.findObject(By.res("android", "title").text("Public TOS backup fixtures")), 1500) == null) {
                checkNotNull(device.wait(Until.findObject(By.desc("Show roots")), 10000)).click()
            }
            device.waitForIdle(3000)
            checkNotNull(device.wait(Until.findObject(By.res("android", "title").text("Public TOS backup fixtures")), 10000)).click()
            click("Encrypted-wallet-backup.tosqbk")
            assertTrue(device.wait(Until.hasObject(By.text("Encrypted backup selected. Enter its password to review the original wallet.")), 15000))
            instrumentation.runOnMainSync {
                val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).single { it.packageName == context.packageName }
                val views = arrayListOf<android.view.View>()
                activity.window.decorView.findViewsWithText(views, "quantum.backup.password", android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                views.filterIsInstance<android.widget.EditText>().single { it.contentDescription == "quantum.backup.password" }
                    .setText(password, 0, password.size)
            }
            checkNotNull(device.wait(Until.findObject(By.desc("quantum.backup.review").enabled(true)), 10000)).click()
            assertTrue(device.wait(Until.hasObject(By.text("Confirm Recovery Network")), 10000))
            assertTrue(device.hasObject(By.textContains(profile.rootHash)))
            assertTrue(device.hasObject(By.textContains(profile.fileHash)))
            checkNotNull(device.findObject(By.res("android", "button1"))).click()
            assertTrue(device.wait(Until.hasObject(By.text("Review Recovery Wallet")), 90000))
            assertTrue(device.hasObject(By.textContains(payload.getJSONObject("public").getString("address"))))
            checkNotNull(device.findObject(By.res("android", "button1"))).click()
            assertTrue(device.wait(Until.hasObject(By.text("TOS")), 90000))
            val wallet = runBlocking { repository.getWallets() }.single()
            val identity = requireNotNull(wallet.quantumIdentity)
            assertEquals(payload.getJSONObject("public").getString("identity_cell_hash"),
                identity.cell.hash().toByteArray().joinToString("") { "%02x".format(it) })
            assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(identity))
            assertFalse("File import must not fabricate a creation record", File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").exists())
            fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val stored = QuantumRecoveryMaterialVault(Security.pref(context, "_network_tos_quantum_creation_key_",
                "quantum_creation_custody", requireUnlockedDevice = true)).inspectStored(java.util.UUID.fromString(wallet.id),
                identity, hex(payload.getString("cipherSha256")), QuantumDeviceKey.get(false), profile.globalId,
                hex(profile.rootHash), hex(profile.fileHash), identity.wallet.initialAuthority.namespace)
            assertEquals(identity, stored.birth)
            assertEquals(setOf(QuantumRole.PRIMARY, QuantumRole.RESCUE), stored.roles.map { it.role }.toSet())
            assertTrue(stored.roles.all { it.account == 0L && it.generation == 0L && it.sourceProfile == 2 })
            runBlocking { repository.readQuantumAccount(wallet) } // Fresh authenticated account read through published recovery record.
            assertTrue(coldControl("verify-file", publicRecoveryIdentity(identity, profile)).getBoolean("matched"))
            if (args.getString("quantumRecoveryControlSigning") == "true") signActualRecoveredControl(wallet)
        } finally { password.fill('\u0000') }
    }

    private fun authenticateRecoveryTest(title: String, cancel: Boolean = false): Boolean {
        lateinit var activity: network.tos.wallet.app.ui.screen.root.RootActivity
        instrumentation.runOnMainSync {
            activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                .filterIsInstance<network.tos.wallet.app.ui.screen.root.RootActivity>().single()
        }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Boolean> {
                runBlocking { GlobalContext.get().get<PasscodeManager>().confirmation(activity, title) }
            }
            assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 15000))
            if (cancel) device.pressBack() else pin()
            return result.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }
    }

    /** Setup uses the real funding node and native signing service; not claimed as payment UI acceptance. */
    private fun deployCreatedWalletForRecoveryControl(wallet: network.tos.wallet.data.account.entities.WalletEntity,
                                                       record: QuantumCreationRecord) {
        assertTrue(coldControl("fund-created", publicRecoveryIdentity(record)).getBoolean("funded"))
        val deadline = android.os.SystemClock.elapsedRealtime() + 60000
        var snapshot = runBlocking { repository.readQuantumAccount(wallet) }
        while (snapshot.balance < java.math.BigInteger("10000000000") && android.os.SystemClock.elapsedRealtime() < deadline) {
            android.os.SystemClock.sleep(500); snapshot = runBlocking { repository.readQuantumAccount(wallet) }
        }
        assertEquals(java.math.BigInteger("10000000000"), snapshot.balance)
        val intent = network.tos.blockchain.ton.contract.QuantumPaymentIntent(
            org.ton.block.AddrStd.parse("0:" + "71".repeat(32)), java.math.BigInteger("1000000000"), false)
        val prepared = runBlocking { repository.prepareQuantumPayment(wallet, intent) }
        assertTrue(authenticateRecoveryTest("Authorize local recovery test deployment"))
        val quote = runBlocking { repository.authorizeQuantumPayment(wallet, prepared) }
        runBlocking { repository.submitQuantumPayment(wallet, quote) }
        val activeDeadline = android.os.SystemClock.elapsedRealtime() + 60000
        do {
            snapshot = runBlocking { repository.readQuantumAccount(wallet) }
            if (snapshot.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active) break
            android.os.SystemClock.sleep(500)
        } while (android.os.SystemClock.elapsedRealtime() < activeDeadline)
        assertTrue("Actual App-created wallet must be deployed before backup", snapshot.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active)
    }

    private fun signActualRecoveredControl(wallet: network.tos.wallet.data.account.entities.WalletEntity) {
        if (InstrumentationRegistry.getArguments().getString("quantumRecoveryControlUI") == "true") {
            recoveryControlThroughProductUI(wallet)
            return
        }
        val identity = requireNotNull(wallet.quantumIdentity)
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        val beforeState = (before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        assertNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        assertFalse(authenticateRecoveryTest("Authorize locking the recovered primary key", cancel = true))
        assertNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        val plan = runBlocking { repository.prepareQuantumRecoveryControl(wallet,
            network.tos.wallet.data.account.pq.QuantumPreparedRecoveryControl.Kind.LOCK_PRIMARY) }
        assertTrue(authenticateRecoveryTest("Authorize locking the recovered primary key"))
        val operation = runBlocking { repository.reserveQuantumRecoveryControl(plan) }
        runBlocking { repository.signQuantumRecoveryControl(plan, operation) }
        val signed = checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        assertEquals("SIGNED", signed.phase); assertEquals(operation, signed.operation)
        assertEquals(plan.request.digest.joinToString("") { "%02x".format(it) }, signed.requestHash)
        val estimate = runBlocking { repository.estimateQuantumRecoveryControl(wallet, java.math.BigInteger("1000000000")) }
        assertEquals(operation, estimate.operation); assertEquals(signed.requestHash, estimate.requestHash)
        assertEquals(before.balance, estimate.observedBalance)
        assertEquals(estimate.observedBalance - estimate.estimatedBalance, estimate.estimatedFee)
        assertTrue(estimate.estimatedFee.signum() >= 0 && estimate.estimatedFee <= java.math.BigInteger("1000000000"))
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.signQuantumRecoveryControl(plan, operation) } }
        val after = runBlocking { repository.readQuantumAccount(wallet) }
        val afterState = (after.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        assertEquals(beforeState.cell.hash(), afterState.cell.hash())
        assertEquals(before.balance, after.balance)
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(identity))
        var finalState = afterState
        var finalBalance = after.balance
        var finalStatus = signed
        var verifiedTransaction: network.tos.wallet.data.account.pq.QuantumHistoryTransaction? = null
        if (InstrumentationRegistry.getArguments().getString("quantumSubmitRecoveryControl") == "true") {
            fun confirmSend(cancel: Boolean): Boolean {
                val answer = java.util.concurrent.CompletableFuture<Boolean>()
                instrumentation.runOnMainSync {
                    val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .filterIsInstance<network.tos.wallet.app.ui.screen.root.RootActivity>().single()
                    androidx.appcompat.app.AlertDialog.Builder(activity).setTitle("Lock primary key")
                        .setMessage("Wallet: ${wallet.accountId}\nEstimated network fee: ${estimate.estimatedFee} nanoTOS\nConfirm sending this recovery control.")
                        .setNegativeButton("Cancel") { _, _ -> answer.complete(false) }
                        .setPositiveButton("Send") { _, _ -> answer.complete(true) }.show()
                }
                checkNotNull(device.wait(Until.findObject(By.res("android", if (cancel) "button2" else "button1")), 10000)).click()
                return answer.get(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertFalse(confirmSend(true))
            assertEquals("SIGNED", runBlocking { repository.pendingQuantumRecoveryControl(wallet) }!!.phase)
            assertTrue(confirmSend(false))
            runBlocking { repository.submitQuantumRecoveryControl(estimate) }
            finalStatus = checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
            assertEquals("UNKNOWN", finalStatus.phase)
            assertThrows(IllegalStateException::class.java) { runBlocking { repository.submitQuantumRecoveryControl(estimate) } }
            val deadline = android.os.SystemClock.elapsedRealtime() + 60000
            val expected = network.tos.blockchain.ton.contract.QuantumSelfPayState(beforeState.authority, beforeState.walletId,
                beforeState.seqno, beforeState.retired or 2, beforeState.epoch + 1u, 0u, 0u)
            do {
                val observed = runBlocking { repository.readQuantumAccount(wallet) }
                val state = (observed.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
                val history = runBlocking { repository.readQuantumHistory(wallet) }
                verifiedTransaction = history.transactions.singleOrNull { it.inbound?.hash == finalStatus.messageRootHash }
                if (verifiedTransaction != null && state.cell.hash() == expected.cell.hash()) {
                    finalState = state; finalBalance = observed.balance; break
                }
                android.os.SystemClock.sleep(500)
            } while (android.os.SystemClock.elapsedRealtime() < deadline)
            val transaction = checkNotNull(verifiedTransaction)
            assertTrue(transaction.successfulExecution && !transaction.otherFeeCurrencies && transaction.outbound.isEmpty())
            assertEquals(0L, transaction.skippedActions)
            assertTrue(transaction.messagesCreated == null || transaction.messagesCreated == 0L)
            assertEquals(expected.cell.hash(), finalState.cell.hash())
            assertEquals(before.balance - finalBalance, java.math.BigInteger(transaction.feesNano))
            val controlOutcome = runBlocking { repository.readQuantumRecoveryControlOutcome(wallet) }
            assertEquals(operation, controlOutcome.operation)
            assertEquals(network.tos.wallet.data.account.pq.QuantumRecoveryControlOutcomeReader.Status.Executed, controlOutcome.status)
            assertEquals(transaction.hash, controlOutcome.transactionHash)
            assertEquals(transaction.feesNano, controlOutcome.feesNano)
            assertEquals(true, controlOutcome.currentStateMatchesExpected)
            if (InstrumentationRegistry.getArguments().getString("quantumCompleteRecoveryControl") == "true") {
                runBlocking { repository.completeQuantumRecoveryControl(wallet, controlOutcome) }
                finalStatus = checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
                assertEquals("COMPLETED", finalStatus.phase)
                assertEquals(signed.operation, finalStatus.operation)
                assertEquals(signed.requestHash, finalStatus.requestHash)
                assertEquals(signed.messageRootHash, finalStatus.messageRootHash)
                assertThrows(IllegalStateException::class.java) { runBlocking { repository.submitQuantumRecoveryControl(estimate) } }
                assertThrows(IllegalStateException::class.java) { runBlocking { repository.completeQuantumRecoveryControl(wallet, controlOutcome) } }
            }
            assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(identity))
        }
        File(context.cacheDir, "quantum-recovery-control-public.json").writeText(org.json.JSONObject()
            .put("operation", operation.toString()).put("request_hash", signed.requestHash).put("phase", finalStatus.phase)
            .put("state_hash", finalState.cell.hash().toByteArray().joinToString("") { "%02x".format(it) })
            .put("balance", finalBalance.toString()).put("cancelled_before_signing", true)
            .put("transaction_hash", verifiedTransaction?.hash).put("actual_fee", verifiedTransaction?.feesNano)
            .put("estimated_fee", estimate.estimatedFee.toString()).put("quote_expires", estimate.expiresAt).toString())
    }

    private fun pressRecovery(id: String) {
            device.waitForIdle(3000)
            if (device.findObject(By.desc(id))?.visibleBounds?.isEmpty != false) {
                androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
                    .setMaxSearchSwipes(10).scrollIntoView(androidx.test.uiautomator.UiSelector().description(id))
            }
            device.waitForIdle(3000)
            checkNotNull(device.wait(Until.findObject(By.desc(id).enabled(true)), 15000)).click()
        }
    private fun recoveryStatus(value: String): String {
            androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
                .setMaxSearchSwipes(10).scrollIntoView(androidx.test.uiautomator.UiSelector().description("quantum.recovery.status"))
            val deadline = android.os.SystemClock.elapsedRealtime() + 60000
            do {
                var rendered: String? = null
                instrumentation.runOnMainSync {
                    val activities = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .filter { it.packageName == context.packageName }
                    val views = arrayListOf<android.view.View>()
                    activities.forEach { it.window.decorView.findViewsWithText(views, "quantum.recovery.status",
                        android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION) }
                    rendered = views.filterIsInstance<android.widget.TextView>().firstOrNull {
                        it.contentDescription?.toString() == "quantum.recovery.status" && it.isShown &&
                            it.getGlobalVisibleRect(android.graphics.Rect())
                    }?.text?.toString()
                }
                rendered?.let {
                    if (it.contains(value)) return it
                    check(!it.startsWith("Unable to complete")) { "Product recovery step refused" }
                }
                android.os.SystemClock.sleep(100)
            } while (android.os.SystemClock.elapsedRealtime() < deadline)
            error("Expected visible recovery status: $value")
        }
    private fun recoveryControlThroughProductUI(wallet: network.tos.wallet.data.account.entities.WalletEntity) {
        val identity = requireNotNull(wallet.quantumIdentity)
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        val beforeState = (before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        val press = ::pressRecovery
        val status = ::recoveryStatus
        resource("send").click()
        press("quantum.payment.recovery")
        status("No saved")
        press("quantum.recovery.review"); status("Ready to authenticate")
        press("quantum.recovery.sign")
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 15000))
        device.pressBack(); status("Ready to authenticate")
        assertNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        press("quantum.recovery.sign"); pin(); status("Lock signed and saved")
        val signed = checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        assertEquals("SIGNED", signed.phase)
        press("quantum.recovery.estimate"); status("Estimated fee:")
        device.pressHome()
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        device.waitForIdle(3000)
        if (device.hasObject(By.res(context.packageName, "num_pad"))) pin()
        press("quantum.recovery.send"); status("Estimate the saved lock before confirming")
        assertFalse(device.hasObject(By.text("Send primary-key lock?")))
        assertEquals("SIGNED", runBlocking { repository.pendingQuantumRecoveryControl(wallet) }!!.phase)
        press("quantum.recovery.estimate")
        val fee = Regex("Estimated fee: ([0-9]+)").find(status("Estimated fee:"))!!.groupValues[1]
        press("quantum.recovery.send")
        assertTrue(device.wait(Until.hasObject(By.text("Send primary-key lock?")), 10000))
        checkNotNull(device.findObject(By.res("android", "button2"))).click()
        assertEquals("SIGNED", runBlocking { repository.pendingQuantumRecoveryControl(wallet) }!!.phase)
        assertEquals(before.balance, runBlocking { repository.readQuantumAccount(wallet) }.balance)
        press("quantum.recovery.send")
        checkNotNull(device.wait(Until.findObject(By.res("android", "button1")), 10000)).click()
        status("Lock submitted")
        val deadline = android.os.SystemClock.elapsedRealtime() + 60000
        var result: network.tos.wallet.data.account.pq.QuantumRecoveryControlOutcomeReader.Result
        do {
            result = runBlocking { repository.readQuantumRecoveryControlOutcome(wallet) }
            if (result.status == network.tos.wallet.data.account.pq.QuantumRecoveryControlOutcomeReader.Status.Executed && result.currentStateMatchesExpected == true) break
            android.os.SystemClock.sleep(500)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        assertEquals(true, result.currentStateMatchesExpected)
        press("quantum.recovery.verify"); status("Recovery control verified and recorded")
        val completed = checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        assertEquals("COMPLETED", completed.phase); assertEquals(signed.operation, completed.operation)
        assertEquals(signed.messageRootHash, completed.messageRootHash)
        var successorPublic: org.json.JSONObject? = null
        if (InstrumentationRegistry.getArguments().getString("quantumStageSuccessor") == "true") {
            val prefs = Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true)
            val stageKey = "quantum.successor.material.v1.${wallet.id}"
            assertFalse(prefs.contains(stageKey))
            press("quantum.recovery.successor.generate")
            assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 15000))
            device.pressBack(); status("Recovery control verified and recorded")
            assertFalse(prefs.contains(stageKey))
            press("quantum.recovery.successor.generate"); pin(); status("Replacement keys saved on this device")
            val staged = runBlocking { repository.stageQuantumSuccessorMaterial(wallet, resume = true) }
            assertFalse(staged.inspection.snapshot.primaryKey.contentEquals(beforeState.authority.primaryKey))
            assertFalse(staged.inspection.snapshot.rescueKey.contentEquals(beforeState.authority.rescueKey))
            assertEquals(network.tos.blockchain.ton.contract.QuantumPolicy.REQUIRED, staged.inspection.snapshot.policy)
            assertTrue(staged.inspection.roles.all { it.sourceProfile == 3 })
            assertThrows(IllegalStateException::class.java) { runBlocking { repository.stageQuantumSuccessorMaterial(wallet) } }
            press("quantum.recovery.successor.resume"); pin(); status("Saved replacement keys verified")
            val resumed = runBlocking { repository.stageQuantumSuccessorMaterial(wallet, resume = true) }
            assertArrayEquals(staged.inspection.encryptedDigest, resumed.inspection.encryptedDigest)
            fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it) }
            successorPublic = org.json.JSONObject().put("authority_hash", hex(staged.inspection.snapshot.hash))
                .put("material_digest", hex(staged.inspection.encryptedDigest)).put("pin_cancelled_without_storage", true)
            if (InstrumentationRegistry.getArguments().getString("quantumSignSuccessorProbe") == "true") {
                assertNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                val readyDeadline = android.os.SystemClock.elapsedRealtime() + 130000
                var preparationReady = false
                var waitingObserved = false
                do {
                    try { runBlocking { repository.requireQuantumProbePreparationReady(wallet) }; preparationReady = true }
                    catch (waiting: network.tos.wallet.data.account.pq.QuantumPriorControlNotExpired) {
                        assertTrue(waiting.provenShardTime <= waiting.authorizationDeadline)
                        assertEquals(completed.deadline, waiting.authorizationDeadline)
                        if (!waitingObserved) {
                            assertThrows(network.tos.wallet.data.account.pq.QuantumPriorControlNotExpired::class.java) {
                                runBlocking { repository.reserveQuantumRecoveryProbe(wallet) }
                            }
                            assertNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                            press("quantum.recovery.probe.prepare")
                            status("The previous authorization has not yet expired")
                            assertFalse(device.hasObject(By.res(context.packageName, "num_pad")))
                        }
                        waitingObserved = true
                        assertNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                        android.os.SystemClock.sleep(1000)
                    }
                } while (!preparationReady && android.os.SystemClock.elapsedRealtime() < readyDeadline)
                assertTrue(preparationReady)
                press("quantum.recovery.probe.prepare")
                assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 15000))
                device.pressBack(); status("Ready to prepare the replacement-key check")
                assertNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                press("quantum.recovery.probe.prepare"); pin(); status("Possession message: RESERVED")
                val reserved = checkNotNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                assertNull(reserved.bodyDigest)
                press("quantum.recovery.probe.sign")
                assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 15000))
                device.pressBack(); status("Possession message: RESERVED")
                assertEquals(reserved, runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                press("quantum.recovery.probe.sign"); pin(); status("Possession message: SIGNED")
                val proof = checkNotNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                assertEquals(reserved.operation, proof.operation); assertEquals(reserved.digest, proof.digest)
                assertEquals(reserved.address, proof.address); assertEquals(reserved.materialDigest, proof.materialDigest)
                assertEquals(hex(staged.inspection.encryptedDigest), proof.materialDigest); assertNotNull(proof.bodyDigest)
                assertThrows(IllegalStateException::class.java) { runBlocking { repository.signQuantumRecoveryProbe(wallet, proof.operation) } }
                assertThrows(IllegalStateException::class.java) { runBlocking { repository.reserveQuantumRecoveryProbe(wallet) } }
                assertEquals(proof, runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                val probePublic = org.json.JSONObject().put("operation", proof.operation.toString()).put("phase", proof.phase)
                    .put("address", proof.address).put("digest", proof.digest).put("material_digest", proof.materialDigest)
                    .put("body_digest", proof.bodyDigest).put("deadline", proof.deadline)
                    .put("preparation_after_authenticated_expiry", true).put("preparation_wait_observed", waitingObserved)
                successorPublic.put("probe", probePublic)
                if (InstrumentationRegistry.getArguments().getString("quantumPrepareProbeFunding") == "true") {
                    val stop = android.os.SystemClock.elapsedRealtime() + 130000
                    var prepared: network.tos.wallet.data.account.pq.QuantumPreparedProbeFunding? = null
                    do {
                        try { prepared = runBlocking { repository.prepareQuantumProbeFunding(wallet, java.math.BigInteger("10000000")) } }
                        catch (waiting: network.tos.wallet.data.account.pq.QuantumPriorControlNotExpired) {
                            assertTrue(waiting.provenShardTime <= waiting.authorizationDeadline)
                            assertEquals(completed.deadline, waiting.authorizationDeadline)
                            waitingObserved = true; android.os.SystemClock.sleep(1000)
                        }
                    } while (prepared == null && android.os.SystemClock.elapsedRealtime() < stop)
                    val funding = checkNotNull(prepared)
                    assertEquals(proof.operation, funding.probeOperation)
                    assertEquals(network.tos.blockchain.ton.contract.QuantumAuthRole.RESCUE, funding.request.role)
                    assertTrue(funding.expiresAt <= proof.deadline)
                    assertEquals(proof, runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                    assertEquals(completed, runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
                    probePublic.put("funding_prepared", true).put("handoff_wait_observed", waitingObserved)
                        .put("funding_request_digest", hex(funding.request.digest)).put("funding_deadline", funding.expiresAt)
                    if (InstrumentationRegistry.getArguments().getString("quantumSignProbeFundingUI") == "true") {
                        val fundingBalance = runBlocking { repository.readQuantumAccount(wallet) }.balance
                        assertNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                        press("quantum.recovery.funding.review"); status("Ready to authenticate key-check funding")
                        press("quantum.recovery.funding.sign")
                        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 15000))
                        device.pressBack(); status("Ready to authenticate key-check funding")
                        assertNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                        press("quantum.recovery.funding.sign"); pin(); status("Funding message: SIGNED")
                        val funded = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                        assertEquals("SIGNED", funded.phase); assertEquals(64, funded.signatureDigest!!.length)
                        val resumedFunding = runBlocking { repository.resumeQuantumProbeFunding(wallet, funded.operation) }
                        assertArrayEquals(funding.request.digest, resumedFunding.request.digest)
                        assertEquals(fundingBalance, runBlocking { repository.readQuantumAccount(wallet) }.balance)
                        assertEquals(proof, runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                        assertEquals(completed, runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
                        press("quantum.recovery.funding.sign"); status("Funding message: SIGNED")
                        assertFalse(device.hasObject(By.res(context.packageName, "num_pad")))
                        assertEquals(funded, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                        probePublic.put("funding_operation", funded.operation.toString()).put("funding_phase", funded.phase)
                            .put("funding_signature_digest", funded.signatureDigest).put("funding_pin_cancelled", true)
                        if (InstrumentationRegistry.getArguments().getString("quantumEstimateProbeFunding") == "true") {
                            val cap = BigInteger("100000000")
                            val quote = runBlocking { repository.estimateQuantumProbeFunding(wallet, funded.operation, cap) }
                            assertEquals(funded.operation, quote.operation)
                            assertEquals(resumedFunding.amount, quote.amount)
                            assertEquals(resumedFunding.probeAddressText, quote.address)
                            assertEquals(fundingBalance, quote.observedBalance)
                            assertTrue(quote.estimatedFee.signum() > 0 && quote.estimatedFee <= cap)
                            assertEquals(quote.amount + quote.estimatedFee, quote.estimatedDebit)
                            assertEquals(quote.observedBalance - quote.estimatedDebit, quote.estimatedBalance)
                            assertTrue(quote.expiresAt <= resumedFunding.expiresAt)
                            val refused = assertThrows(IllegalStateException::class.java) {
                                runBlocking { repository.estimateQuantumProbeFunding(wallet, funded.operation, BigInteger.ONE) }
                            }
                            assertEquals("Probe funding estimate exceeds approved limit", refused.message)
                            press("quantum.recovery.funding.estimate")
                            val displayed = status("Key-check funding estimate ready.")
                            assertTrue(displayed.contains(resumedFunding.probeAddressText))
                            fun displayedNano(label: String): BigInteger = java.math.BigDecimal(
                                Regex("$label: ([0-9]+(?:\\.[0-9]+)?) TOS").find(displayed)!!.groupValues[1])
                                .movePointRight(9).toBigIntegerExact()
                            assertEquals(resumedFunding.amount, displayedNano("Send value"))
                            assertEquals(displayedNano("Send value") + displayedNano("Estimated fee"), displayedNano("Estimated total debit"))
                            device.pressHome()
                            context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                            device.waitForIdle(3000)
                            if (device.hasObject(By.res(context.packageName, "num_pad"))) pin()
                            status("Funding estimate cleared.")
                            // The next stage force-stops this process. Do not spend the signed
                            // challenge lifetime estimating a quote that must be discarded.
                            press("quantum.recovery.funding.send"); status("Estimate the saved funding before confirming")
                            assertFalse(device.hasObject(By.text("Send key-check funding?")))
                            assertEquals(funded, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                            assertEquals(fundingBalance, runBlocking { repository.readQuantumAccount(wallet) }.balance)
                            probePublic.put("funding_quote_verified", true).put("funding_quote_ui_verified", true)
                                .put("funding_message_root_hash", quote.messageRootHash)
                                .put("funding_quote_background_cleared", true).put("funding_quote_fee", quote.estimatedFee.toString())
                                .put("funding_quote_debit", quote.estimatedDebit.toString()).put("funding_quote_deadline", quote.expiresAt)
                        }
                    }
                }
            }
        }
        val history = runBlocking { repository.readQuantumHistory(wallet) }
        val tx = history.transactions.single { it.inbound?.hash == completed.messageRootHash }
        assertEquals(result.transactionHash, tx.hash); assertEquals(result.feesNano, tx.feesNano)
        val after = runBlocking { repository.readQuantumAccount(wallet) }
        val state = (after.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        val expected = network.tos.blockchain.ton.contract.QuantumSelfPayState(beforeState.authority, beforeState.walletId,
            beforeState.seqno, beforeState.retired or 2, beforeState.epoch + 1u, 0u, 0u)
        assertEquals(expected.cell.hash(), state.cell.hash())
        assertEquals(before.balance - after.balance, java.math.BigInteger(tx.feesNano))
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(identity))
        File(context.cacheDir, "quantum-recovery-control-public.json").writeText(org.json.JSONObject()
            .put("operation", completed.operation.toString()).put("request_hash", completed.requestHash).put("phase", completed.phase)
            .put("state_hash", state.cell.hash().toByteArray().joinToString("") { "%02x".format(it) })
            .put("balance", after.balance.toString()).put("cancelled_before_signing", true)
            .put("transaction_hash", tx.hash).put("actual_fee", tx.feesNano).put("estimated_fee", fee)
            .put("product_ui", true).put("background_quote_cleared", true).put("successor", successorPublic).toString())
    }

    @Test fun recoveryControlJournalSurvivesProcessRestartWithoutUnlockOrResubmit() {
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val expected = org.json.JSONObject(File(context.cacheDir, "quantum-recovery-control-public.json").readText())
        val signed = checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) })
        assertEquals(expected.getString("operation"), signed.operation.toString())
        assertEquals(expected.getString("request_hash"), signed.requestHash); assertEquals(expected.getString("phase"), signed.phase)
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
        val actual = runBlocking { repository.readQuantumAccount(wallet) }
        val state = (actual.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        assertEquals(expected.getString("state_hash"), state.cell.hash().toByteArray().joinToString("") { "%02x".format(it) })
        assertEquals(expected.getString("balance"), actual.balance.toString())
        if (expected.has("successor") && !expected.isNull("successor")) {
            context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
            assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "send")), 15000))
            assertTrue(authenticateRecoveryTest("Verify saved replacement keys after restart"))
            val staged = runBlocking { repository.stageQuantumSuccessorMaterial(wallet, resume = true) }
            fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it) }
            assertEquals(expected.getJSONObject("successor").getString("authority_hash"), hex(staged.inspection.snapshot.hash))
            assertEquals(expected.getJSONObject("successor").getString("material_digest"), hex(staged.inspection.encryptedDigest))
            if (expected.getJSONObject("successor").has("probe")) {
                val saved = expected.getJSONObject("successor").getJSONObject("probe")
                val proof = checkNotNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
                assertEquals("SIGNED", proof.phase); assertEquals(saved.getString("operation"), proof.operation.toString())
                if (saved.has("funding_operation")) {
                    val funding = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                    assertEquals(saved.getString("funding_operation"), funding.operation.toString())
                    assertEquals("SIGNED", funding.phase)
                    assertEquals(saved.getString("funding_signature_digest"), funding.signatureDigest)
                }
                assertEquals(saved.getString("address"), proof.address); assertEquals(saved.getString("digest"), proof.digest)
                assertEquals(saved.getString("material_digest"), proof.materialDigest); assertEquals(saved.getString("body_digest"), proof.bodyDigest)
                assertEquals(saved.getLong("deadline"), proof.deadline)
                assertThrows(IllegalStateException::class.java) { runBlocking { repository.signQuantumRecoveryProbe(wallet, proof.operation) } }
            }
        }
        if (signed.phase == "COMPLETED") {
            val replacement = runBlocking { repository.prepareQuantumRecoveryControl(wallet,
                network.tos.wallet.data.account.pq.QuantumPreparedRecoveryControl.Kind.LOCK_PRIMARY) }
            assertThrows(IllegalStateException::class.java) { runBlocking { repository.reserveQuantumRecoveryControl(replacement) } }
        }
    }

    @Test fun confirmedProbeFundingUsesOneSavedMessageAndAuthenticatesProbe() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val saved = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals("SIGNED", saved.phase)
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        val prior = (before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        assertFalse(runBlocking { repository.readQuantumRecoveryProbeVerification(wallet) }.verified)
        val quote = runBlocking { repository.estimateQuantumProbeFunding(wallet, saved.operation, BigInteger("100000000")) }
        val original = org.json.JSONObject(File(context.cacheDir, "quantum-recovery-control-public.json").readText())
            .getJSONObject("successor").getJSONObject("probe")
        assertEquals(original.getString("funding_message_root_hash"), quote.messageRootHash)
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
        resource("send").click(); pressRecovery("quantum.payment.recovery")
        recoveryStatus("Saved recovery operation:")
        pressRecovery("quantum.recovery.funding.send"); recoveryStatus("Estimate the saved funding before confirming")
        assertFalse(device.hasObject(By.text("Send key-check funding?")))
        pressRecovery("quantum.recovery.funding.estimate"); recoveryStatus("Key-check funding estimate ready.")
        pressRecovery("quantum.recovery.funding.send")
        assertTrue(device.wait(Until.hasObject(By.text("Send key-check funding?")), 10000))
        checkNotNull(device.findObject(By.res("android", "button2"))).click()
        assertEquals(saved, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals(before.balance, runBlocking { repository.readQuantumAccount(wallet) }.balance)
        pressRecovery("quantum.recovery.funding.send")
        val attempt = org.json.JSONObject().put("operation", saved.operation.toString())
            .put("message_root_hash", quote.messageRootHash).put("probe_body_hash", quote.probeBodyHash)
            .put("probe_address", quote.address).put("signed_deadline", original.getLong("funding_deadline"))
            .put("reference_quote_expiry", quote.expiresAt).put("confirmation_requested_ms", System.currentTimeMillis())
        File(context.cacheDir, "quantum-funding-attempt-public.json").writeText(attempt.toString())
        checkNotNull(device.wait(Until.findObject(By.res("android", "button1")), 10000)).click()
        recoveryStatus("Funding message: UNKNOWN")
        val submitted = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals(saved.operation, submitted.operation); assertEquals(saved.signatureDigest, submitted.signatureDigest)
        assertEquals("UNKNOWN", submitted.phase)
        attempt.put("phase_after_confirmation", submitted.phase)
        File(context.cacheDir, "quantum-funding-attempt-public.json").writeText(attempt.toString())
        val duplicate = assertThrows(IllegalStateException::class.java) { runBlocking { repository.submitQuantumProbeFunding(quote) } }
        assertTrue("Repeated submission must fail at the saved phase or authenticated changed state, not only quote expiry",
            duplicate.stackTrace.first().methodName in setOf("signedForEstimate", "observeCompletedRecoveryLock"))
        pressRecovery("quantum.recovery.funding.send"); recoveryStatus("Estimate the saved funding before confirming")
        assertFalse(device.hasObject(By.text("Send key-check funding?")))
        val deadline = android.os.SystemClock.elapsedRealtime() + 60000
        var transaction: network.tos.wallet.data.account.pq.QuantumHistoryTransaction? = null
        var verified: AccountRepository.RecoveryProbeVerification? = null
        do {
            transaction = runBlocking { repository.readQuantumHistory(wallet) }.transactions.singleOrNull { it.inbound?.hash == quote.messageRootHash }
            verified = runBlocking { repository.readQuantumRecoveryProbeVerification(wallet) }
            if (transaction != null && verified.verified) break
            android.os.SystemClock.sleep(500)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        val tx = checkNotNull(transaction)
        assertTrue(tx.successfulExecution && !tx.otherFeeCurrencies && tx.skippedActions == 0L && tx.messagesCreated == 1L)
        assertEquals(1, tx.outbound.size)
        val output = tx.outbound.single()
        assertEquals("internal", output.kind); assertEquals(quote.address, output.destination)
        assertEquals("0:" + requireNotNull(wallet.quantumIdentity).address.address.toByteArray()
            .joinToString("") { "%02x".format(it) }, output.source)
        assertEquals(quote.amount.toString(), output.amountNano); assertEquals(quote.probeBodyHash, output.bodyHash)
        assertFalse(output.bounced || output.otherCurrencies); assertEquals(false, output.bounce)
        val probe = checkNotNull(verified); assertTrue(probe.verified); assertEquals(quote.address, probe.address)
        val fundingOutcome = runBlocking { repository.readQuantumProbeFundingOutcome(wallet, saved.operation) }
        assertEquals(network.tos.wallet.data.account.pq.QuantumProbeFundingOutcomeReader.Status.Verified, fundingOutcome.status)
        assertEquals(tx.hash, fundingOutcome.transactionHash)
        assertEquals(true, fundingOutcome.currentStateMatchesExpected)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.readQuantumProbeFundingOutcome(wallet, java.util.UUID.randomUUID()) }
        }
        val after = runBlocking { repository.readQuantumAccount(wallet) }
        val state = (after.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        val expected = network.tos.blockchain.ton.contract.QuantumSelfPayState(prior.authority, prior.walletId,
            prior.seqno + 1, prior.retired, prior.epoch, prior.primaryNonce, prior.rescueNonce + 1u)
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        assertEquals(expected.cell.hash(), state.cell.hash())
        assertTrue(before.balance - after.balance >= quote.amount + BigInteger(tx.feesNano))
        assertEquals(submitted, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
        File(context.cacheDir, "quantum-funding-submission-public.json").writeText(org.json.JSONObject()
            .put("operation", saved.operation.toString()).put("phase", submitted.phase).put("signature_digest", saved.signatureDigest)
            .put("message_root_hash", quote.messageRootHash).put("transaction_hash", tx.hash).put("probe", probe.address)
            .put("probe_verified", true).put("confirmation_cancelled", true).put("duplicate_refused", true)
            .put("state_hash", hex(state.cell.hash().toByteArray())).put("balance", after.balance.toString()).toString())
    }

    @Test fun submittedProbeFundingSurvivesRestartWithoutAnotherDispatch() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val expected = org.json.JSONObject(File(context.cacheDir, "quantum-funding-submission-public.json").readText())
        val saved = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals(expected.getString("operation"), saved.operation.toString())
        assertEquals("UNKNOWN", saved.phase); assertEquals(expected.getString("signature_digest"), saved.signatureDigest)
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.resumeQuantumProbeFunding(wallet, saved.operation) } }
        val actual = runBlocking { repository.readQuantumAccount(wallet) }
        val state = (actual.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        assertEquals(expected.getString("state_hash"), state.cell.hash().toByteArray().joinToString("") { "%02x".format(it) })
        assertEquals(expected.getString("balance"), actual.balance.toString())
        assertTrue(runBlocking { repository.readQuantumRecoveryProbeVerification(wallet) }.verified)
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
    }

    @Test fun fundingCompletionRejectsChangedRecordsAndExpiredProof() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val saved = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals("UNKNOWN", saved.phase)
        val result = runBlocking { repository.readQuantumProbeFundingOutcome(wallet, saved.operation) }
        assertEquals(network.tos.wallet.data.account.pq.QuantumProbeFundingOutcomeReader.Status.Verified, result.status)
        assertEquals(true, result.currentStateMatchesExpected)
        val identity = requireNotNull(wallet.quantumIdentity)
        val key = identity.cell.hash().toByteArray().joinToString("") { "%02x".format(it) }
        // Fault injection modifies only this disposable App's public journal bytes, with no concurrent operation.
        // Each alternative must decode successfully, so rejection exercises result binding, not a malformed file.
        fun changedRecord(path: String, offset: (Long) -> Long, replacement: (Int) -> Int,
                          extraChange: ((java.io.RandomAccessFile) -> Unit)? = null, readable: () -> Unit) {
            val file = File(context.noBackupFilesDir, path)
            val originalBytes = file.readBytes()
            try {
                java.io.RandomAccessFile(file, "rw").use { stream ->
                    val position = offset(stream.length()); stream.seek(position); val original = stream.readUnsignedByte()
                    stream.seek(position); stream.writeByte(replacement(original)); extraChange?.invoke(stream); stream.fd.sync()
                    readable()
                    val failure = assertThrows(IllegalStateException::class.java) {
                        runBlocking { repository.completeQuantumProbeFunding(wallet, result) }
                    }
                    assertEquals("Recovery funding records changed since verification", failure.message)
                }
            } finally {
                // Restore the canonical file even if a broken protection unexpectedly replaced its inode.
                java.io.RandomAccessFile(file, "rw").use { stream ->
                    stream.setLength(originalBytes.size.toLong()); stream.seek(0); stream.write(originalBytes); stream.fd.sync()
                }
                originalBytes.fill(0)
            }
            assertEquals(saved, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
            assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(identity))
        }
        changedRecord("quantum-probe-funding/$key.qpf", { 20L }, { 3 }) {
            assertEquals("SUBMITTING", checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) }).phase)
        }
        changedRecord("quantum-probe-funding/$key.qpf", { 4L }, { it xor 1 }, { stream ->
            // Keep the approval's operation ID consistent, so the alternative record still decodes.
            val position = stream.length() - 164 + 4
            stream.seek(position); val original = stream.readUnsignedByte()
            stream.seek(position); stream.writeByte(original xor 1)
        }) {
            assertNotEquals(saved.operation, checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) }).operation)
        }
        changedRecord("quantum-recovery-controls/$key.qrc", { it - 88 }, { it xor 1 }) {
            assertEquals("COMPLETED", checkNotNull(runBlocking { repository.pendingQuantumRecoveryControl(wallet) }).phase)
        }
        changedRecord("quantum-recovery-probes/$key.qpp", { 5L }, { it xor 1 }) {
            assertNotNull(runBlocking { repository.pendingQuantumRecoveryProbe(wallet) })
        }
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        // Use the real clock, without changing device time, proof policy or the saved authorization deadline.
        android.os.SystemClock.sleep(310000)
        assertTrue(System.currentTimeMillis() / 1000 - result.checkpointTime > 300)
        val expired = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.completeQuantumProbeFunding(wallet, result) }
        }
        assertEquals("Proof freshness refused", expired.message)
        assertEquals(saved, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals(before.balance, runBlocking { repository.readQuantumAccount(wallet) }.balance)
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(identity))
        File(context.cacheDir, "quantum-funding-completion-rejections-public.json").writeText(org.json.JSONObject()
            .put("operation", saved.operation.toString()).put("phase", saved.phase)
            .put("funding_changed_refused", true).put("prior_changed_refused", true)
            .put("operation_changed_refused", true).put("probe_changed_refused", true)
            .put("expired_proof_refused", true).put("isolation_retained", true).toString())
    }

    @Test fun confirmedFundingCompletionRetainsIsolationAndRejectsRepeatedWrite() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val saved = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals("UNKNOWN", saved.phase)
        val result = runBlocking { repository.readQuantumProbeFundingOutcome(wallet, saved.operation) }
        assertEquals(network.tos.wallet.data.account.pq.QuantumProbeFundingOutcomeReader.Status.Verified, result.status)
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
        resource("send").click(); pressRecovery("quantum.payment.recovery")
        recoveryStatus("Saved recovery operation:")
        pressRecovery("quantum.recovery.funding.verify"); recoveryStatus("Funding message: COMPLETED")
        val completed = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals(saved.operation, completed.operation); assertEquals(saved.signatureDigest, completed.signatureDigest)
        assertEquals("COMPLETED", completed.phase)
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.completeQuantumProbeFunding(wallet, result) } }
        pressRecovery("quantum.recovery.funding.verify"); recoveryStatus("Funding message: COMPLETED")
        assertEquals(completed, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals(before.balance, runBlocking { repository.readQuantumAccount(wallet) }.balance)
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
    }

    @Test fun completedFundingSurvivesRestartWithoutUnlockOrDispatch() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val expected = org.json.JSONObject(File(context.cacheDir, "quantum-funding-submission-public.json").readText())
        val saved = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals("COMPLETED", saved.phase)
        assertEquals(expected.getString("operation"), saved.operation.toString())
        assertEquals(expected.getString("signature_digest"), saved.signatureDigest)
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.resumeQuantumProbeFunding(wallet, saved.operation) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.estimateQuantumProbeFunding(wallet, saved.operation, BigInteger("100000000")) } }
        val actual = runBlocking { repository.readQuantumAccount(wallet) }
        assertEquals(expected.getString("balance"), actual.balance.toString())
        val state = (actual.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
        assertEquals(expected.getString("state_hash"), state.cell.hash().toByteArray().joinToString("") { "%02x".format(it) })
        assertTrue(runBlocking { repository.readQuantumRecoveryProbeVerification(wallet) }.verified)
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
    }

    private fun checkFundedSuccessorThroughProduct(cancelFirst: Boolean) {
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val saved = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertEquals("COMPLETED", saved.phase)
        val expected = org.json.JSONObject(File(context.cacheDir, "quantum-recovery-control-public.json").readText()).getJSONObject("successor")
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        val oldPath = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.stageQuantumSuccessorMaterial(wallet, true) }
        }
        assertEquals("Check failed.", oldPath.message)
        assertEquals("observeCompletedRecoveryLock", oldPath.stackTrace.first().methodName)
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
        resource("send").click(); pressRecovery("quantum.payment.recovery")
        recoveryStatus("Saved recovery operation:")
        if (cancelFirst) {
            pressRecovery("quantum.recovery.successor.funded")
            assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000))
            device.pressBack(); device.waitForIdle()
            assertEquals(saved, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        }
        pressRecovery("quantum.recovery.successor.funded")
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000)); pin()
        recoveryStatus("Saved replacement keys match verified funding.")
        val text = checkNotNull(device.findObject(By.desc("quantum.recovery.status"))).text
        assertTrue(text.contains(expected.getString("authority_hash")) && text.contains(expected.getString("material_digest")))
        val staged = runBlocking { repository.inspectFundedQuantumSuccessorMaterial(wallet) }
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        assertEquals(expected.getString("authority_hash"), hex(staged.inspection.snapshot.hash))
        assertEquals(expected.getString("material_digest"), hex(staged.inspection.encryptedDigest))
        assertEquals(requireNotNull(wallet.quantumIdentity), staged.inspection.birth)
        assertEquals(saved, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        val after = runBlocking { repository.readQuantumAccount(wallet) }
        assertEquals(before.balance, after.balance)
        assertEquals((before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state.cell.hash(),
            (after.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state.cell.hash())
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
        val name = if (cancelFirst) "quantum-funded-material-public.json" else "quantum-funded-material-restart-public.json"
        File(context.cacheDir, name).writeText(org.json.JSONObject().put("operation", saved.operation.toString())
            .put("authority_hash", hex(staged.inspection.snapshot.hash)).put("material_digest", hex(staged.inspection.encryptedDigest))
            .put("pin_confirmed", true).put("pin_cancelled", cancelFirst).put("restart", !cancelFirst)
            .put("isolation_retained", true).put("state_and_balance_unchanged", true).toString())
    }
    @Test fun fundedSuccessorMaterialChecksProductPinAndRetainsIsolation() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        checkFundedSuccessorThroughProduct(true)
    }
    @Test fun fundedSuccessorMaterialSurvivesRestartWithoutReplacingKeys() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        checkFundedSuccessorThroughProduct(false)
    }

    @Test fun fundedSuccessorBackupUsesProductSaveAndOriginalRoots() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val stage = runBlocking { repository.inspectFundedQuantumSuccessorMaterial(wallet) }
        val funding = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        val backups = GlobalContext.get().get<network.tos.wallet.data.backup.BackupRepository>()
        val backupCount = runBlocking { backups.stream.first().count { it.walletId == wallet.id } }
        fun unconfirmed() {
            val error = assertThrows(IllegalStateException::class.java) {
                runBlocking { repository.verifiedFundedQuantumSuccessorBackup(wallet) }
            }
            assertEquals("Successor backup is not confirmed", error.message)
            val migrationError = assertThrows(IllegalStateException::class.java) {
                runBlocking { repository.prepareFundedQuantumSuccessorMigration(wallet) }
            }
            assertEquals("Successor backup is not confirmed", migrationError.message)
        }
        unconfirmed()
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
        resource("send").click(); pressRecovery("quantum.payment.recovery")
        recoveryStatus("Saved recovery operation:")
        pressRecovery("quantum.recovery.successor.backup")
        assertTrue(device.wait(Until.hasObject(By.desc("quantum.backup.export.password")), 15000))
        val random = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val password = android.util.Base64.encodeToString(random, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE).toCharArray()
        random.fill(0)
        val created = java.util.concurrent.atomic.AtomicReference<String>()
        val observer = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) { created.set(intent?.getStringExtra("documentId")) }
        }
        androidx.core.content.ContextCompat.registerReceiver(context, observer,
            android.content.IntentFilter("network.tos.wallet.test.EXPORT_DOCUMENT_CREATED"), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        fun fill() {
            instrumentation.runOnMainSync {
                val activity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).single { it.packageName == context.packageName }
                for (identifier in listOf("quantum.backup.export.password", "quantum.backup.export.confirmation")) {
                    val found = arrayListOf<android.view.View>()
                    activity.window.decorView.findViewsWithText(found, identifier, android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    found.filterIsInstance<android.widget.EditText>().single { it.contentDescription == identifier }.setText(password, 0, password.size)
                }
            }
            checkNotNull(device.wait(Until.findObject(By.desc("quantum.backup.export.create").enabled(true)), 10000)).click()
            assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000))
        }
        try {
            fill(); device.pressBack(); device.waitForIdle()
            unconfirmed()
            fill(); pin()
            assertTrue(device.wait(Until.hasObject(By.pkg("com.android.documentsui")), 90000))
            repeat(3) {
                if (device.hasObject(By.pkg("com.android.documentsui"))) {
                    device.pressBack(); device.wait(Until.hasObject(By.desc("quantum.backup.export.create")), 2000)
                }
            }
            assertTrue(device.wait(Until.hasObject(By.desc("quantum.backup.export.create")), 15000))
            unconfirmed()
            fill(); pin()
            assertTrue(device.wait(Until.hasObject(By.pkg("com.android.documentsui")), 90000))
            if (device.wait(Until.findObject(By.res("android", "title").text("Public TOS backup fixtures")), 1500) == null)
                checkNotNull(device.wait(Until.findObject(By.desc("Show roots")), 10000)).click()
            var selected = false
            repeat(3) {
                if (!selected) try {
                    device.waitForIdle(3000)
                    checkNotNull(device.wait(Until.findObject(By.res("android", "title").text("Public TOS backup fixtures")), 10000)).click()
                    selected = true
                } catch (_: androidx.test.uiautomator.StaleObjectException) { /* Re-query the visible system row. */ }
            }
            assertTrue(selected)
            checkNotNull(device.wait(Until.findObject(By.text(java.util.regex.Pattern.compile("(?i)save")).enabled(true)), 10000)).click()
            assertTrue(device.wait(Until.hasObject(By.desc("quantum.backup.export.status")
                .textStartsWith("Replacement-key backup saved, read back and recorded")), 90000))
            val document = created.get().orEmpty()
            assertTrue(document.matches(Regex("saved-[0-9a-f-]{36}")))
            val uri = android.provider.DocumentsContract.buildDocumentUri("${instrumentation.context.packageName}.public.backups", document)
            val cipher = checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer); if (count < 0) break
                    check(count > 0 && output.size() + count <= 262201); output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            try {
                val profile = checkNotNull(QuantumNetworkProfile.selected(context))
                fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val inspected = QuantumBackupInspection.inspect(cipher, password.copyOf(), profile.globalId,
                    hex(profile.rootHash), hex(profile.fileHash), stage.inspection.snapshot.namespace)
                assertEquals(stage.inspection.birth, inspected.birth)
                assertArrayEquals(stage.inspection.snapshot.hash, inspected.snapshot.hash)
                assertEquals(setOf(QuantumRole.PRIMARY, QuantumRole.RESCUE), inspected.roles.map { it.role }.toSet())
                assertTrue(inspected.roles.all { it.sourceProfile == 3 })
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(cipher).joinToString("") { "%02x".format(it) }
                assertEquals(digest, runBlocking { repository.verifiedFundedQuantumSuccessorBackup(wallet) })
                repeat(3) {
                    if (device.hasObject(By.desc("quantum.backup.export.status"))) {
                        device.pressBack(); device.waitForIdle()
                    }
                }
                pressRecovery("quantum.recovery.migration.review")
                assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000)); pin()
                recoveryStatus("Unsigned key replacement prepared.")
                val review = checkNotNull(device.findObject(By.desc("quantum.recovery.status"))).text
                assertTrue(review.contains(digest) && review.contains(inspected.snapshot.hash.joinToString("") { "%02x".format(it) }))
                val migration = runBlocking { repository.prepareFundedQuantumSuccessorMigration(wallet) }
                assertEquals(funding.operation, migration.fundingOperation)
                assertArrayEquals(stage.inspection.encryptedDigest, migration.materialDigest)
                assertEquals(digest, migration.confirmedBackupDigest.joinToString("") { "%02x".format(it) })
                assertArrayEquals(inspected.snapshot.hash, migration.successor.hash)
                val current = (before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
                val decoded = network.tos.blockchain.ton.contract.QuantumStoredSelfPayRequest.parse(org.ton.boc.BagOfCells(migration.request.request).toByteArray())
                decoded.requireIdentity(requireNotNull(wallet.quantumIdentity))
                assertEquals(4, decoded.kind)
                assertEquals(network.tos.blockchain.ton.contract.QuantumAuthRole.RESCUE, decoded.role)
                assertEquals(current.epoch, decoded.epoch); assertEquals(current.rescueNonce, decoded.nonce)
                assertEquals(0L, migration.expectedState.seqno)
                assertEquals(current.epoch + 1u, migration.expectedState.epoch)
                assertEquals(0uL, migration.expectedState.primaryNonce); assertEquals(0uL, migration.expectedState.rescueNonce)
                assertEquals(current.retired, migration.expectedState.retired)
                val after = runBlocking { repository.readQuantumAccount(wallet) }
                assertEquals(before.balance, after.balance)
                assertEquals((before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state.cell.hash(),
                    (after.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state.cell.hash())
                assertEquals(funding, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
                assertEquals(backupCount, runBlocking { backups.stream.first().count { it.walletId == wallet.id } })
                assertTrue(File(context.noBackupFilesDir, "quantum-backup-export").listFiles()!!.isEmpty())
                assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
                File(context.cacheDir, "quantum-successor-backup-public.json").writeText(org.json.JSONObject()
                    .put("operation", funding.operation.toString()).put("cipher_sha256", digest)
                    .put("authority_hash", inspected.snapshot.hash.joinToString("") { "%02x".format(it) })
                    .put("material_digest", stage.inspection.encryptedDigest.joinToString("") { "%02x".format(it) })
                    .put("pin_cancelled", true).put("picker_cancelled", true).put("saved_and_read_back", true)
                    .put("original_roots_verified", true).put("isolation_retained", true).put("state_and_balance_unchanged", true)
                    .put("current_backup_flag_unchanged", true).put("migration_preparation_verified", true).toString())
            } finally { cipher.fill(0) }
        } finally { password.fill('\u0000'); context.unregisterReceiver(observer) }
    }

    @Test fun fundedSuccessorBackupConfirmationSurvivesRestart() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSubmitProbeFunding") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val expected = org.json.JSONObject(File(context.cacheDir, "quantum-successor-backup-public.json").readText())
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
        resource("send").click(); pressRecovery("quantum.payment.recovery")
        recoveryStatus("Saved recovery operation:")
        pressRecovery("quantum.recovery.successor.backup.verify")
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000)); pin()
        recoveryStatus("Saved replacement-key backup record verified.")
        assertTrue(checkNotNull(device.findObject(By.desc("quantum.recovery.status"))).text.contains(expected.getString("cipher_sha256")))
        assertEquals(expected.getString("cipher_sha256"), runBlocking { repository.verifiedFundedQuantumSuccessorBackup(wallet) })
        val stage = runBlocking { repository.inspectFundedQuantumSuccessorMaterial(wallet) }
        assertEquals(expected.getString("authority_hash"), stage.inspection.snapshot.hash.joinToString("") { "%02x".format(it) })
        assertEquals(expected.getString("material_digest"), stage.inspection.encryptedDigest.joinToString("") { "%02x".format(it) })
        assertEquals(expected.getString("operation"), checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) }).operation.toString())
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
        File(context.cacheDir, "quantum-successor-backup-restart-public.json").writeText(org.json.JSONObject()
            .put("operation", expected.getString("operation")).put("cipher_sha256", expected.getString("cipher_sha256"))
            .put("pin_confirmed", true).put("original_roots_verified", true).put("isolation_retained", true).put("restart", true).toString())
    }

    @Test fun successorMigrationSigningUsesProductPinAndNeverDispatches() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSignSuccessorMigration") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val before = runBlocking { repository.readQuantumAccount(wallet) }
        val funding = checkNotNull(runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertNull(runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        fun open() {
            context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
            if (!device.hasObject(By.res(context.packageName, "pq_content"))) {
                resource("send").click(); pressRecovery("quantum.payment.recovery")
            }
        }
        fun review() {
            pressRecovery("quantum.recovery.migration.review")
            assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000)); pin()
            recoveryStatus("Unsigned key replacement prepared.")
        }
        open(); review()
        pressRecovery("quantum.recovery.migration.sign")
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000))
        device.pressBack(); device.waitForIdle()
        assertNull(runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        // A real background transition clears the reviewed capability before key use.
        device.pressHome(); open()
        pressRecovery("quantum.recovery.migration.sign"); device.waitForIdle()
        assertFalse(device.hasObject(By.res(context.packageName, "num_pad")))
        assertNull(runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        review()
        val text = checkNotNull(device.findObject(By.desc("quantum.recovery.status"))).text
        val reviewedHash = checkNotNull(Regex("Request: ([0-9a-f]{64})").find(text)).groupValues[1]
        val duplicatePlan = runBlocking { repository.prepareFundedQuantumSuccessorMigration(wallet) }
        pressRecovery("quantum.recovery.migration.sign")
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 10000)); pin()
        recoveryStatus("Saved key replacement signature verified.")
        val saved = checkNotNull(runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        assertEquals("SIGNED", saved.phase); assertEquals(reviewedHash, saved.requestHash)
        assertTrue(checkNotNull(saved.signatureDigest).matches(Regex("[0-9a-f]{64}")))
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.signFundedQuantumSuccessorMigration(wallet, duplicatePlan) }
        }
        assertEquals("Migration signing already started or uncertain", error.message)
        assertEquals(saved, runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        val feeError = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.estimateFundedQuantumSuccessorMigration(wallet, BigInteger.ONE) }
        }
        assertEquals("Migration estimate exceeds approved limit", feeError.message)
        val estimate = runBlocking { repository.estimateFundedQuantumSuccessorMigration(wallet, BigInteger("100000000")) }
        assertEquals(saved.operation, estimate.operation); assertEquals(saved.requestHash, estimate.requestHash)
        assertTrue(estimate.estimatedFee.signum() > 0)
        assertEquals(estimate.observedBalance - estimate.estimatedBalance, estimate.estimatedFee)
        pressRecovery("quantum.recovery.migration.estimate")
        recoveryStatus("Key replacement estimate ready.")
        assertTrue(checkNotNull(device.findObject(By.desc("quantum.recovery.status"))).text.contains(saved.requestHash))
        assertEquals(saved, runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        val after = runBlocking { repository.readQuantumAccount(wallet) }
        assertEquals(before.balance, after.balance)
        assertEquals((before.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state.cell.hash(),
            (after.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state.cell.hash())
        assertEquals(funding, runBlocking { repository.pendingQuantumProbeFunding(wallet) })
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
        File(context.cacheDir, "quantum-migration-signing-public.json").writeText(org.json.JSONObject()
            .put("operation", saved.operation.toString()).put("request_hash", saved.requestHash)
            .put("signature_digest", saved.signatureDigest).put("deadline", saved.deadline)
            .put("pin_cancelled_without_reservation", true).put("background_cleared_review", true)
            .put("signature_verified", true).put("duplicate_rejected", true).put("isolation_retained", true)
            .put("estimate_verified", true).put("estimate_ui_verified", true)
            .put("state_and_balance_unchanged", true).toString())
    }

    @Test fun successorMigrationSignatureSurvivesRestartWithoutResigning() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("quantumSignSuccessorMigration") == "true")
        privateBackupExport = true
        val wallet = runBlocking { repository.getWallets() }.single()
        val expected = org.json.JSONObject(File(context.cacheDir, "quantum-migration-signing-public.json").readText())
        val saved = checkNotNull(runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        assertEquals("SIGNED", saved.phase)
        assertEquals(expected.getString("operation"), saved.operation.toString())
        assertEquals(expected.getString("request_hash"), saved.requestHash)
        assertEquals(expected.getString("signature_digest"), saved.signatureDigest)
        assertEquals(expected.getLong("deadline"), saved.deadline)
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 3000)) pin()
        resource("send").click(); pressRecovery("quantum.payment.recovery")
        pressRecovery("quantum.recovery.migration.reload")
        recoveryStatus("Saved key replacement signature verified.")
        assertTrue(checkNotNull(device.findObject(By.desc("quantum.recovery.status"))).text.contains(saved.requestHash))
        assertEquals(saved, runBlocking { repository.pendingFundedQuantumSuccessorMigration(wallet) })
        assertTrue(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
        File(context.cacheDir, "quantum-migration-signing-restart-public.json").writeText(org.json.JSONObject()
            .put("operation", saved.operation.toString()).put("request_hash", saved.requestHash)
            .put("signature_digest", saved.signatureDigest).put("deadline", saved.deadline)
            .put("signature_verified", true).put("restart", true).put("isolation_retained", true).toString())
    }

    @Test fun existingQuantumWalletSurvivesRejectedAndCancelledRecovery() {
        localNetworkCreatesWithMandatoryBackupAndProtectedKeys()
        val original = runBlocking { repository.getWallets() }.single()
        val file = File(context.noBackupFilesDir, "quantum-creation/${original.id}.json")
        val bytes = file.readBytes()
        val record = QuantumCreationRecord.decode(bytes)
        val authority = record.identity.wallet.initialAuthority
        val binding = QuantumSeedVault.Context(authority.namespace, authority.globalId, 0, 0)
        val vault = QuantumSeedVault(Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true))
        val key = QuantumDeviceKey.get(false)
        fun unchanged() {
            val wallets = runBlocking { repository.getWallets() }
            assertEquals(listOf(original.id), wallets.map { it.id })
            assertEquals(original.id, runBlocking { repository.getSelectedWallet() }?.id)
            assertEquals(original.quantumIdentity, wallets.single().quantumIdentity)
            assertArrayEquals(bytes, file.readBytes())
            assertArrayEquals(authority.primaryKey, vault.publicKey(original.id, QuantumRole.PRIMARY, binding, key))
            assertArrayEquals(authority.rescueKey, vault.publicKey(original.id, QuantumRole.RESCUE, binding, key))
        }
        fun openImport() {
            click(original.label.name); click("Add wallet"); click("Import wallet")
            assertTrue(device.wait(Until.hasObject(By.text("Enter recovery phrase")), 15000))
        }
        fun recoveryFormVisible() = device.hasObject(By.res(java.util.regex.Pattern.compile("network.tos.wallet:id/word_[0-9]+")))
        fun returnHome() {
            fun importVisible() = recoveryFormVisible() || device.hasObject(By.text("Enter recovery phrase")) ||
                device.hasObject(By.text("Add wallet")) || device.hasObject(By.text("Import wallet"))
            repeat(6) {
                if (importVisible() || !device.hasObject(By.text("Receive"))) {
                    device.pressBack(); device.waitForIdle(3000)
                }
            }
            assertFalse("Import modal must be closed, not merely reveal the underlying wallet", importVisible())
            assertTrue(device.wait(Until.hasObject(By.text("Receive")), 10000))
            unchanged()
        }
        // Public invalid fixtures only; the real wallet's random backup is never copied here.
        for (phrase in listOf(List(23) { "abandon" }.joinToString(" "),
            (listOf("notaword") + List(23) { "abandon" }).joinToString(" "),
            List(24) { "abandon" }.joinToString(" "))) {
            openImport(); resource("word_1").text = phrase
            val next = device.wait(Until.findObject(By.text("Continue")), 5000)
            if (next != null && next.isEnabled) next.click()
            device.waitForIdle(3000)
            assertTrue("Rejected input must remain in the recovery form", recoveryFormVisible())
            assertFalse(device.hasObject(By.text("Confirm recovery network")))
            assertFalse(device.hasObject(By.text("Customize your Wallet")))
            unchanged(); returnHome()
        }
        openImport()
        resource("word_1").text = "coffee glad rail dry pink piano allow announce system shrug term return vague crater silly state quick glow wrestle wink tail derive device recall"
        click("Continue"); chooseQuantumRecovery()
        assertTrue(device.wait(Until.hasObject(By.text("Confirm recovery network")), 15000))
        assertTrue(device.hasObject(By.textContains(record.profile.rootHash)))
        assertTrue(device.hasObject(By.textContains(record.profile.fileHash)))
        val cancel = checkNotNull(device.findObject(By.res("android", "button2")))
        assertTrue(cancel.text.equals("Cancel", ignoreCase = true))
        cancel.click(); unchanged(); returnHome()
        for ((fieldName, wrongValue) in listOf(
            "Global network ID" to (record.profile.globalId + 1).toString(),
            "Zerostate root hash" to "77".repeat(32),
            "Zerostate file hash" to "88".repeat(32))) {
            try {
                openImport()
                resource("word_1").text = "coffee glad rail dry pink piano allow announce system shrug term return vague crater silly state quick glow wrestle wink tail derive device recall"
                click("Continue"); chooseQuantumRecovery()
                assertTrue(device.wait(Until.hasObject(By.text("Confirm recovery network")), 15000))
                val change = checkNotNull(device.findObject(By.res("android", "button3")))
                assertTrue(change.text.equals("Change trusted network", ignoreCase = true)); change.click()
                val field = checkNotNull(device.wait(Until.findObject(By.desc(fieldName)), 10000))
                field.text = wrongValue
                val save = checkNotNull(device.findObject(By.res("android", "button1")))
                assertTrue(save.text.equals("Save", ignoreCase = true)); save.click()
                click("Continue"); chooseQuantumRecovery()
                assertTrue(device.wait(Until.hasObject(By.text("Confirm recovery network")), 15000))
                assertTrue(device.hasObject(By.textContains(wrongValue)))
                val useNetwork = checkNotNull(device.findObject(By.res("android", "button1")))
                assertTrue(useNetwork.text.equals("Use this network", ignoreCase = true)); useNetwork.click()
                assertTrue("Mismatched $fieldName must fail authenticated preflight",
                    device.wait(Until.hasObject(By.text("Node unavailable")), 30000))
                assertFalse(device.hasObject(By.text("Customize your Wallet")))
                unchanged()
                val dismissFailure = checkNotNull(device.findObject(By.res("android", "button2")))
                assertTrue(dismissFailure.text.equals("Cancel", ignoreCase = true)); dismissFailure.click()
                assertTrue(device.wait(Until.hasObject(By.res(java.util.regex.Pattern.compile(
                    "network.tos.wallet:id/word_[0-9]+"))), 10000))
                returnHome()
            } finally {
                // Restore test configuration; the existing wallet keeps its immutable profile throughout.
                record.profile.save(context)
            }
        }
        click("Receive")
        assertTrue(device.wait(Until.hasObject(By.text("Before funding this Quantum wallet")), 10000))
        click("I understand")
        assertTrue(device.wait(Until.hasObject(By.text(original.address)), 10000))
        unchanged()
    }

    private fun coldControl(action: String, body: org.json.JSONObject = org.json.JSONObject()): org.json.JSONObject {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = requireNotNull(args.getString("quantumColdControl")).toHttpUrl()
        require(endpoint.scheme == "http" && endpoint.host == "10.0.2.2" && endpoint.encodedPath == "/")
        val request = okhttp3.Request.Builder().url(endpoint.newBuilder().addPathSegment(action).build())
            .header("Authorization", "Bearer " + requireNotNull(args.getString("quantumColdToken")))
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return okhttp3.OkHttpClient.Builder().readTimeout(90, java.util.concurrent.TimeUnit.SECONDS).build().newCall(request).execute().use {
            check(it.isSuccessful) { "Cold recovery controller refused stage" }
            org.json.JSONObject(checkNotNull(it.body).string())
        }
    }

    private fun publicRecoveryIdentity(record: QuantumCreationRecord): org.json.JSONObject =
        publicRecoveryIdentity(record.identity, record.profile)

    private fun publicRecoveryIdentity(identity: network.tos.blockchain.ton.contract.TosQuantumSelfPayIdentity,
                                       profile: QuantumNetworkProfile): org.json.JSONObject {
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        val authority = identity.wallet.initialAuthority
        return org.json.JSONObject().put("address", "0:" + hex(identity.address.address.toByteArray()))
            .put("identity_cell_hash", hex(identity.cell.hash().toByteArray()))
            .put("primary", hex(authority.primaryKey)).put("rescue", hex(authority.rescueKey))
            .put("global_id", profile.globalId).put("root_hash", profile.rootHash)
            .put("file_hash", profile.fileHash)
    }

    @Test fun coldRecoveryCreatesAndStagesDisplayedBackup() {
        coldRecovery = true
        try { localNetworkCreatesWithMandatoryBackupAndProtectedKeys() }
        finally { displayedBackup = null }
    }

    @Test fun coldRecoveryRestoresAfterUninstallWithSameAddressAndKeys() {
        val payload = coldControl("restore")
        val words = payload.getJSONArray("words")
        assertEquals(24, words.length())
        val record = restoreFromPhrase((0 until words.length()).map { words.getString(it) }, "ML-DSA-44")
        assertTrue(coldControl("verify", publicRecoveryIdentity(record)).getBoolean("matched"))
    }

    @Test fun publicPhraseRestoresTheSelectedContractAtItsTosctlAddress() {
        // Public cross-platform fixture, global ID 42, namespace 0x42 repeated 32 times.
        val args = InstrumentationRegistry.getArguments()
        val version = requireNotNull(args.getString("quantumWalletVersion")).toInt()
        val algorithm = when (version) {
            1 -> "ML-DSA-44"
            2 -> "ML-DSA-87"
            3 -> "ML-DSA-65"
            else -> error("Unsupported fixture contract")
        }
        val id = args.getString("quantumSubwalletId", "0").toLong()
        val vectors = InstrumentationRegistry.getInstrumentation().context.assets
            .open("december/subwallet-addresses.json").bufferedReader().use { org.json.JSONObject(it.readText()) }
        val address = vectors.getJSONObject(id.toString()).getString(version.toString())
        val words = "coffee glad rail dry pink piano allow announce system shrug term return vague crater silly state quick glow wrestle wink tail derive device recall".split(" ")
        val record = restoreFromPhrase(words, algorithm, id, address)
        assertEquals(org.ton.block.AddrStd.parse(address), record.identity.address)
    }

    private fun restoreFromPhrase(
        words: List<String>, algorithm: String, id: Long = 0, expectedAddress: String? = null
    ): QuantumCreationRecord {
        coldRecovery = true
        assertTrue(runBlocking { repository.getWallets() }.isEmpty())
        assertFalse(runBlocking { GlobalContext.get().get<PasscodeManager>().hasPinCode() })
        val args = InstrumentationRegistry.getArguments()
        val profile = QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash")))
        profile.save(context)
        api.setCustomTosRpcEndpoint(requireNotNull(args.getString("quantumRpc")))
        launch(); click("Import existing wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Choose from the options below.")), 15000))
        device.findObjects(By.text("Import wallet")).last().click()
        assertTrue(device.wait(Until.hasObject(By.text("Enter recovery phrase")), 15000))
        resource("word_1").text = words.joinToString(" ")
        click("Continue")
        assertTrue(device.wait(Until.hasObject(By.text("Choose wallet format")), 15000))
        chooseQuantumRecovery(algorithm)
        assertTrue(device.wait(Until.hasObject(By.text("Confirm recovery network")), 15000))
        assertTrue(device.hasObject(By.textContains(profile.rootHash)))
        assertTrue(device.hasObject(By.textContains(profile.fileHash)))
        val confirmNetwork = checkNotNull(device.findObject(By.res("android", "button1")))
        assertTrue(confirmNetwork.text.equals("Use this network", ignoreCase = true))
        val idField = resource("quantum_restore_wallet_id")
        assertEquals("0", idField.text)
        idField.text = "4294967296"
        assertFalse(confirmNetwork.isEnabled)
        idField.text = id.toString()
        expectedAddress?.let { resource("quantum_restore_expected_address").text = it }
        assertTrue(confirmNetwork.isEnabled)
        confirmNetwork.click()
        assertTrue(device.wait(Until.hasObject(By.text("Create passcode")), 30000)); pin()
        assertTrue(device.wait(Until.hasObject(By.text("Re-enter passcode")), 15000)); pin()
        assertTrue(device.wait(Until.hasObject(By.text("Customize your Wallet")), 30000))
        resource("input_field").text = "Quantum cold restored"
        resource("label_button").click()
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 5000)) pin()
        assertTrue(device.wait(Until.hasObject(By.text("TOS")), 90000))
        val wallet = runBlocking { repository.getWallets() }.single()
        assertTrue(wallet.isQuantum)
        val record = QuantumCreationRecord.decode(File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").readBytes())
        assertEquals(wallet.quantumIdentity, record.identity)
        val authority = record.identity.wallet.initialAuthority
        val binding = QuantumSeedVault.Context(authority.namespace, authority.globalId, record.identity.wallet.walletId, 0, authority.contract)
        val vault = QuantumSeedVault(Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true))
        val key = QuantumDeviceKey.get(false)
        assertArrayEquals(authority.primaryKey, vault.publicKey(wallet.id, QuantumRole.PRIMARY, binding, key))
        assertArrayEquals(authority.rescueKey, vault.publicKey(wallet.id, QuantumRole.RESCUE, binding, key))
        return record
    }

    @Test fun trustedConfigurationIsValidatedBeforeCreationAndSurvivesReload() {
        api.setCustomTosRpcEndpoint("http://10.0.2.2:1")
        launch()
        click("Create new wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Trusted Quantum network")), 10000))
        fun field(name: String) = checkNotNull(device.wait(Until.findObject(By.desc(name)), 10000))
        field("Global network ID").text = "2147483648"
        field("Zerostate root hash").text = "0".repeat(64)
        field("Zerostate file hash").text = "cd".repeat(32)
        device.findObject(By.res("android", "button1")).click()
        assertNull(QuantumNetworkProfile.selected(context))
        assertFalse(device.hasObject(By.text("Create passcode")))
        field("Global network ID").text = "-1"
        field("Zerostate root hash").text = "AB".repeat(32)
        device.findObject(By.res("android", "button1")).click()
        val saved = QuantumNetworkProfile.selected(context)!!
        assertEquals(-1, saved.globalId)
        assertEquals("ab".repeat(32), saved.rootHash)
        assertEquals("cd".repeat(32), saved.fileHash)
        click("Create new wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Create passcode")), 15000))
        device.pressBack(); device.pressBack(); device.pressBack()
        assertTrue(runBlocking { repository.getWallets().isEmpty() })
        assertFalse(runBlocking { GlobalContext.get().get<PasscodeManager>().hasPinCode() })
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 26)
    @androidx.annotation.RequiresApi(26)
    @Test fun freshNetworkProductHistoryVerifiesIncomingAndRecoversFromRawCorruption() {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = requireNotNull(args.getString("quantumRpc")) { "Fresh Quantum test node required" }
        val profile = QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash")))
        api.setCustomTosRpcEndpoint(endpoint)
        profile.save(context)
        launch()
        click("Create new wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Create passcode")), 15000))
        pin()
        assertTrue(device.wait(Until.hasObject(By.text("Re-enter passcode")), 15000))
        pin()
        confirmDisplayedQuantumBackup()
        resource("input_field").text = "Quantum history live"
        resource("label_button").click()
        // Creation confirms the saved PIN before touching custody.
        pin()
        val deadline = android.os.SystemClock.elapsedRealtime() + 90000
        var wallets = runBlocking { repository.getWallets() }
        while (wallets.isEmpty() && android.os.SystemClock.elapsedRealtime() < deadline) {
            assertFalse("Creation displayed an error", device.hasObject(By.text("Wallet creation did not finish")))
            android.os.SystemClock.sleep(500)
            wallets = runBlocking { repository.getWallets() }
        }
        val wallet = wallets.single()
        assertTrue("Created wallet did not reach the main screen", device.wait(Until.hasObject(By.text("TOS")), 30000))
        assertEquals(wallet.id, runBlocking { repository.getSelectedWallet() }?.id)
        assertTrue(wallet.isQuantum)
        assertNull(wallet.classicalPublicKey)
        assertNull(runBlocking { repository.getPrivateKey(wallet.id) })
        assertEquals(24, runBlocking { repository.getMnemonic(wallet.id) }!!.size)
        val record = QuantumCreationRecord.decode(File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").readBytes())
        assertEquals(wallet.quantumIdentity, record.identity)
        assertEquals(profile.rootHash, record.profile.rootHash)
        fun control(action: String, body: org.json.JSONObject = org.json.JSONObject()): org.json.JSONObject {
            val request = okhttp3.Request.Builder().url((endpoint + "/__quantum_balance/" + action).toHttpUrl())
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            return okhttp3.OkHttpClient().newCall(request).execute().use { response ->
                check(response.isSuccessful)
                org.json.JSONObject(checkNotNull(response.body).string())
            }
        }
        val rawAddress = "0:" + requireNotNull(wallet.quantumIdentity).address.address.toByteArray()
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(rawAddress, control("fund", org.json.JSONObject().put("address", rawAddress)).getString("address"))
        verifyQuantumBalanceAndFailureRecovery(wallet, endpoint, java.math.BigInteger("10000000000"))
        click("History")
        fun refresh() = checkNotNull(device.wait(Until.findObject(By.res("quantum.history.newest")), 15000)).click()
        val recordSelector = By.res(java.util.regex.Pattern.compile("""quantum\.history\.record\..*"""))
        var row = device.wait(Until.findObject(recordSelector), 10000)
        repeat(4) {
            if (row == null) { refresh(); row = device.wait(Until.findObject(recordSelector), 10000) }
        }
        val recordID = checkNotNull(row) { "Authenticated incoming transaction missing" }.resourceName
        assertTrue(device.hasObject(By.textContains("Incoming transfer")))
        assertTrue(device.hasObject(By.textContains("10 TOS")))
        assertTrue(device.hasObject(By.textContains("Included")))
        row!!.click()
        assertTrue(device.wait(Until.hasObject(By.res("quantum.history.detail")), 10000))
        assertTrue(device.hasObject(By.text("Transaction hash")))
        assertTrue(device.hasObject(By.text("Logical time")))
        assertFalse(device.hasObject(By.textContains("999999999")))
        checkNotNull(device.findObject(By.res("quantum.history.detail.done"))).click()
        control("history-corrupt")
        try {
            refresh()
            assertTrue(device.wait(Until.hasObject(By.desc("Unable to verify history. Refresh to try again.")), 30000))
            assertFalse(device.hasObject(recordSelector))
        } finally { control("history-normal") }
        refresh()
        row = checkNotNull(device.wait(Until.findObject(recordSelector), 30000))
        assertEquals(recordID, row!!.resourceName)
        click("Wallet"); click("History")
        assertTrue(device.wait(Until.hasObject(recordSelector), 30000))
        click("Wallet"); click("TOS")
        assertTrue(device.wait(Until.hasObject(By.res("quantum.history.records")), 15000))
        assertTrue(device.wait(Until.hasObject(recordSelector), 30000))
        assertTrue(device.hasObject(By.text("10 TOS")))
        assertEquals("0", control("status").getString("legacy_history"))
        capturePublicHistoryPage()
        runBlocking { repository.delete(wallet) }
    }

    /** Host must force-stop the App after the live payment case; never clear its data. */
    @Test fun localNetworkRestoresSubmittedPaymentAfterProcessRestart() {
        val args = InstrumentationRegistry.getArguments()
        val expected = requireNotNull(args.getString("quantumExpectedOperation"))
        val digest = requireNotNull(args.getString("quantumExpectedBOC"))
        val wallet = runBlocking { repository.getWallets() }.single()
        val before = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(expected, before.id.toString())
        fun hash(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(digest, hash(checkNotNull(before.signedBOC)))
        assertNotNull(before.feeApproval)
        context.startActivity(Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(context.packageName, "network.tos.wallet.app.ui.screen.root.RootActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 5000)) pin()
        assertTrue(device.wait(Until.hasObject(By.text("TOS")), 30000))
        resource("send").click()
        fun scrollTo(description: String) {
            androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
                .setMaxSearchSwipes(8).scrollIntoView(androidx.test.uiautomator.UiSelector().description(description))
        }
        // loadJournal authenticates the retained payment automatically after restart.
        // Wait for that result before scrolling: its proof details resize the page.
        androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true)).scrollToBeginning(8)
        assertTrue("Restart must authenticate the original sender result",
            device.wait(Until.hasObject(By.textContains("The wallet sent the exact transfer.")), 30000))
        val after = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(expected, after.id.toString())
        assertEquals(digest, hash(checkNotNull(after.signedBOC)))
        assertEquals(before.phase, after.phase)
        assertEquals(before.feeApproval.toString(), after.feeApproval.toString())
        scrollTo("quantum.payment.submit")
        assertFalse(device.findObject(By.desc("quantum.payment.submit")).isEnabled)
        File(context.cacheDir, "quantum-restart-public-receipt.json").writeText(
            org.json.JSONObject().put("operation", expected).put("message_sha256", digest)
                .put("sender_result", "verified_after_process_restart").toString())
    }

    @Test fun freshNetworkPaysFromActualAppWithProtectedCustody() = actualAppPayment(false)
    @Test fun freshNetworkEndsOriginalAuthorizationAndExplicitlyPaysAgain() = actualAppPayment(true)
    @Test fun freshNetworkEndsExpiredAuthorizationWithUnverifiedOutcome() = actualAppPayment(false, true)
    @Test fun journeyPaysFromRestoredWallet() = actualAppPayment(false, restored = true)
    @Test fun journeyPaysFromActiveRestoredWallet() = actualAppPayment(false, restored = true, activeRestore = true)
    private fun actualAppPayment(retireAndPayAgain: Boolean, endUnverified: Boolean = false,
                                 restored: Boolean = false, activeRestore: Boolean = false) {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = requireNotNull(args.getString("quantumRpc"))
        val target = requireNotNull(args.getString("quantumRecipient"))
        val profile = QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash")))
        api.setCustomTosRpcEndpoint(endpoint); profile.save(context)
        if (restored) {
            assertEquals(1, runBlocking { repository.getWallets() }.size)
            context.startActivity(Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(context.packageName, "network.tos.wallet.app.ui.screen.root.RootActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            })
            if (device.wait(Until.hasObject(By.res(context.packageName, "num_pad")), 5000)) pin()
        } else {
            launch(); click("Create new wallet")
            assertTrue(device.wait(Until.hasObject(By.text("Create passcode")), 15000)); pin()
            assertTrue(device.wait(Until.hasObject(By.text("Re-enter passcode")), 15000)); pin()
            confirmDisplayedQuantumBackup()
            resource("input_field").text = "Quantum App payment"
            resource("label_button").click(); pin()
        }
        val creationDeadline = android.os.SystemClock.elapsedRealtime() + 90000
        var wallets = runBlocking { repository.getWallets() }
        while (wallets.isEmpty() && android.os.SystemClock.elapsedRealtime() < creationDeadline) {
            assertFalse(device.hasObject(By.text("Wallet creation did not finish")))
            android.os.SystemClock.sleep(500); wallets = runBlocking { repository.getWallets() }
        }
        val wallet = wallets.single()
        if (restored) {
            val record = QuantumCreationRecord.decode(File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").readBytes())
            val identity = publicRecoveryIdentity(record)
            assertEquals(requireNotNull(args.getString("quantumExpectedAddress")), identity.getString("address"))
            assertEquals(requireNotNull(args.getString("quantumExpectedIdentity")), identity.getString("identity_cell_hash"))
        }
        assertTrue(wallet.isQuantum)
        assertTrue("Quantum dedicated payment flow must be available", wallet.isQuantumSelfPayAvailable)
        assertFalse("Quantum must not use the classic signing route", wallet.isSendSupported)
        assertNull(runBlocking { repository.getPrivateKey(wallet.id) })
        assertTrue(device.wait(Until.hasObject(By.text("TOS")), 30000))
        val authority = requireNotNull(wallet.quantumIdentity).wallet.initialAuthority
        val binding = QuantumSeedVault.Context(authority.namespace, authority.globalId, 0, 0)
        val prefs = Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true)
        val vault = QuantumSeedVault(prefs)
        assertArrayEquals(authority.primaryKey, vault.publicKey(wallet.id, QuantumRole.PRIMARY, binding, QuantumDeviceKey.get(false)))
        val rawAddress = "0:" + requireNotNull(wallet.quantumIdentity).address.address.toByteArray().joinToString("") { "%02x".format(it.toInt() and 255) }
        val beforePayment = runBlocking { repository.readQuantumAccount(wallet) }
        val restoredState = if (activeRestore) {
            assertTrue(beforePayment.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active)
            val state = (beforePayment.status as network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active).state
            assertTrue("Restore must cover an already used wallet", state.seqno > 0 && state.primaryNonce > 0uL)
            assertTrue(beforePayment.balance > java.math.BigInteger("1000000000"))
            assertFalse(network.tos.wallet.data.account.pq.QuantumPaymentOutbox(context).requiresRecovery(requireNotNull(wallet.quantumIdentity)))
            state
        } else null
        if (!activeRestore) {
            assertTrue(beforePayment.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Absent)
            resource("receive").click()
            assertTrue(device.wait(Until.hasObject(By.text("Before funding this Quantum wallet")), 10000))
            assertTrue(device.hasObject(By.textContains("Public QSI1 account information is not a secret backup")))
            click("I understand"); device.pressBack()
            val funding = okhttp3.Request.Builder().url((endpoint + "/__quantum_balance/fund").toHttpUrl())
                .post(org.json.JSONObject().put("address", rawAddress).toString().toRequestBody("application/json".toMediaType())).build()
            okhttp3.OkHttpClient().newCall(funding).execute().use { check(it.isSuccessful) }
            val fundingDeadline = android.os.SystemClock.elapsedRealtime() + 45000
            var balance = runBlocking { repository.readQuantumAccount(wallet) }
            while (balance.balance < java.math.BigInteger("10000000000") && android.os.SystemClock.elapsedRealtime() < fundingDeadline) {
                android.os.SystemClock.sleep(500); balance = runBlocking { repository.readQuantumAccount(wallet) }
            }
            assertEquals(java.math.BigInteger("10000000000"), balance.balance)
            assertTrue(balance.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Uninitialized)
            if (restored) {
                verifyQuantumBalanceAndFailureRecovery(wallet, endpoint, java.math.BigInteger("10000000000"))
                click("History")
                val rowSelector = By.res(java.util.regex.Pattern.compile("""quantum\.history\.record\..*"""))
                var row = device.wait(Until.findObject(rowSelector), 10000)
                repeat(4) {
                    if (row == null) {
                        checkNotNull(device.wait(Until.findObject(By.res("quantum.history.newest")), 10000)).click()
                        row = device.wait(Until.findObject(rowSelector), 10000)
                    }
                }
                assertNotNull("Recovered wallet must authenticate its actual incoming funding", row)
                assertTrue(device.hasObject(By.textContains("Incoming transfer")))
                assertTrue(device.hasObject(By.textContains("10 TOS")))
                assertTrue(device.hasObject(By.textContains("Included")))
                click("Wallet")
            }
        }
        resource("send").click()
        fun field(description: String) = checkNotNull(device.wait(Until.findObject(By.desc(description)), 15000))
        var pressSequence = 0
        fun press(description: String) {
            val sequence = ++pressSequence
            check(sequence <= 64) { "Bounded payment driver action budget exhausted" }
            val trace = File(context.cacheDir, "quantum-press-driver.jsonl")
            fun log(stage: String, value: org.json.JSONObject = org.json.JSONObject()) {
                value.put("sequence", sequence).put("stage", stage).put("description", description)
                    .put("elapsed_ms", android.os.SystemClock.elapsedRealtime())
                check(trace.length() <= 131072) { "Bounded payment driver log exhausted" }
                trace.appendText(value.toString() + "\n")
            }
            fun hierarchy(stage: String) {
                val file = File(context.cacheDir, "quantum-press-$stage.xml")
                runCatching {
                    device.dumpWindowHierarchy(file)
                    check(file.length() <= 2097152) { "Bounded driver hierarchy exceeded" }
                }.onFailure { log("$stage-hierarchy-error", org.json.JSONObject().put("error", it.javaClass.name)) }
            }
            device.waitForIdle(3000)
            val visible = device.findObject(By.desc(description))
            if (visible == null || visible.visibleBounds.isEmpty) {
                check(device.hasObject(By.scrollable(true))) { "Missing visible product button: $description" }
                androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
                    .setMaxSearchSwipes(8).scrollIntoView(androidx.test.uiautomator.UiSelector().description(description))
            }
            // The first tap can otherwise stop a still-moving ScrollView instead of reaching onClick.
            device.waitForIdle(3000)
            val target = checkNotNull(device.wait(Until.findObject(By.desc(description).enabled(true)), 15000))
            check(!target.visibleBounds.isEmpty) { "Product button is not visible after idle: $description" }
            val bounds = target.visibleBounds
            val center = target.visibleCenter
            log("before-click", org.json.JSONObject().put("enabled", target.isEnabled).put("clickable", target.isClickable)
                .put("visible_bounds", bounds.flattenToString()).put("center_x", center.x).put("center_y", center.y))
            hierarchy("pre")
            try {
                if (description == "quantum.payment.verify") {
                    val event = instrumentation.uiAutomation.executeAndWaitForEvent(
                        { target.click() },
                        { candidate ->
                            val source = candidate.source
                            try {
                                candidate.eventType == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED &&
                                    source?.contentDescription?.toString() == description &&
                                    source?.packageName?.toString() == context.packageName
                            } finally { source?.recycle() }
                        }, 5000)
                    try { log("exact-view-clicked", org.json.JSONObject().put("event_type", event.eventType)) }
                    finally { event.recycle() }
                } else target.click()
                log("single-click-returned")
            } catch (error: Exception) {
                log("single-click-error", org.json.JSONObject().put("error", error.javaClass.name))
                throw error
            } finally { hierarchy("post") }
            device.waitForIdle(3000)
        }
        var endPress = 0
        fun confirmEndAuthorization() {
            val title = device.wait(Until.findObject(By.res(context.packageName, "alertTitle")
                .text("Verify expiry and end this authorization?")), 15000)
            device.dumpWindowHierarchy(File(context.cacheDir, "quantum-end-post-press-${endPress++}.xml"))
            assertNotNull("Actual product end confirmation did not appear", title)
            val positive = checkNotNull(device.wait(Until.findObject(By.res("android", "button1").enabled(true)), 10000))
            assertEquals("VERIFY AND END", positive.text)
            assertFalse(positive.visibleBounds.isEmpty)
            positive.click()
            assertTrue("End confirmation did not dismiss", device.wait(Until.gone(By.res("android", "button1")), 10000))
            assertNotNull("Actual payment view did not return after confirmation",
                device.wait(Until.findObject(By.desc("quantum.payment.end")), 10000))
            device.waitForIdle(3000)
        }
        fun top() {
            if (device.hasObject(By.scrollable(true))) androidx.test.uiautomator.UiScrollable(
                androidx.test.uiautomator.UiSelector().scrollable(true)).scrollToBeginning(8)
        }
        field("quantum.payment.recipient").text = target
        field("quantum.payment.amount").text = "1"
        field("quantum.payment.comment").text = "Android App protected custody"
        press("quantum.payment.review")
        top()
        if (activeRestore) {
            assertTrue(device.wait(Until.hasObject(By.textContains("Review the exact recipient")), 30000))
            assertFalse(field("quantum.payment.details").text.contains("first payment also deploys"))
        } else assertTrue(device.wait(Until.hasObject(By.textContains("The first payment also deploys this wallet")), 30000))
        assertNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        press("quantum.payment.sign")
        pin()
        assertTrue(device.wait(Until.gone(By.res(context.packageName, "num_pad")), 10000))
        top()
        assertTrue(device.wait(Until.hasObject(By.textContains("Estimated total debit:")), 45000))
        val signed = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(network.tos.wallet.data.account.pq.QuantumPaymentOutbox.Phase.SIGNED, signed.phase)
        assertEquals(!activeRestore, signed.deploy); assertNull(signed.feeApproval)
        restoredState?.let { state ->
            val request = network.tos.blockchain.ton.contract.QuantumStoredSelfPayRequest.parse(signed.requestBOC)
            assertEquals(state.epoch, request.epoch)
            assertEquals(state.primaryNonce, request.nonce)
        }
        val originalBOC = checkNotNull(signed.signedBOC)
        press("quantum.payment.submit")
        top()
        assertTrue(device.wait(Until.hasObject(By.textContains("Payment outcome remains unverified")), 30000))
        val submitted = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(signed.id, submitted.id)
        assertArrayEquals(originalBOC, submitted.signedBOC)
        assertEquals(network.tos.wallet.data.account.pq.QuantumPaymentOutbox.Phase.UNKNOWN, submitted.phase)
        assertNotNull(submitted.feeApproval)
        androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
            .scrollIntoView(androidx.test.uiautomator.UiSelector().description("quantum.payment.recoverQuote"))
        assertFalse("Unknown must not restore a broadcast capability", field("quantum.payment.recoverQuote").isEnabled)
        var sent = false
        if (!endUnverified) {
            repeat(6) {
                if (!sent) {
                    press("quantum.payment.verify")
                    top()
                    sent = device.wait(Until.hasObject(By.textContains("The wallet sent the exact transfer.")), 15000)
                }
            }
            assertTrue("Actual App did not prove the exact sender transfer", sent)
            assertTrue(device.hasObject(By.textContains("Recipient credit is a separate observation.")))
        } else {
            assertFalse("Unverified-expiry acceptance must not request or claim a receipt", sent)
        }
        val retainedAfterReceipt = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(signed.id, retainedAfterReceipt.id); assertArrayEquals(originalBOC, retainedAfterReceipt.signedBOC)
        assertEquals(network.tos.wallet.data.account.pq.QuantumPaymentOutbox.Phase.UNKNOWN, retainedAfterReceipt.phase)
        assertTrue(runBlocking { repository.readQuantumAccount(wallet) }.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Active)
        if (!endUnverified) {
            File(context.cacheDir, "quantum-app-payment-public-receipt.json").writeText(org.json.JSONObject()
                .put("scope", "actual App protected-custody sender transfer; current dedicated Quantum flow")
                .put("wallet", rawAddress).put("local_wallet_id", wallet.id)
                .put("birth_identity_hash", requireNotNull(wallet.quantumIdentity).cell.hash().toByteArray().joinToString("") { "%02x".format(it.toInt() and 255) })
                .put("recipient", target).put("operation", signed.id.toString())
                .put("message_sha256", java.security.MessageDigest.getInstance("SHA-256").digest(originalBOC).joinToString("") { "%02x".format(it.toInt() and 255) })
                .put("signature_deadline", signed.deadline).put("phase", submitted.phase.name).put("fee_approval", submitted.feeApproval).toString(2))
        }
        val birthHash = requireNotNull(wallet.quantumIdentity).cell.hash().toByteArray().joinToString("") { "%02x".format(it.toInt() and 255) }
        val journal = File(context.noBackupFilesDir, "quantum-payment-outbox/$birthHash.json")
        File(context.cacheDir, "quantum-app-first-public-outbox.json").writeBytes(journal.readBytes())
        if (!retireAndPayAgain && !endUnverified) return // The original single-payment acceptance retains its UNKNOWN slot.

        assertTrue(field("quantum.payment.details").text.contains("Original authorization deadline:"))
        // Wait for quote expiry solely to schedule a negative UI attempt. The product still obtains
        // a fresh native proof; the local clock cannot authorize retirement.
        val quoteDeadline = checkNotNull(submitted.feeApproval).getLong("expires_at")
        val quoteWait = quoteDeadline + 1 - System.currentTimeMillis() / 1000
        check(quoteWait <= 60)
        if (quoteWait > 0) android.os.SystemClock.sleep(quoteWait * 1000)
        check(System.currentTimeMillis() / 1000 < signed.deadline - 10) { "Before-original-deadline UI precondition elapsed" }
        press("quantum.payment.end"); confirmEndAuthorization(); top()
        assertTrue(device.wait(Until.hasObject(By.textContains("The original authorization has not been proven expired.")), 30000))
        val stillPending = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(signed.id, stillPending.id); assertArrayEquals(originalBOC, stillPending.signedBOC)
        assertTrue(runBlocking { repository.quantumLocalPaymentHistory(wallet) }.isEmpty())
        press("quantum.payment.reload"); top()
        val expiryWait = signed.deadline + 2 - System.currentTimeMillis() / 1000
        check(expiryWait <= 150)
        if (expiryWait > 0) android.os.SystemClock.sleep(expiryWait * 1000)
        var ended = false
        val endingDeadline = android.os.SystemClock.elapsedRealtime() + 90000
        while (!ended && android.os.SystemClock.elapsedRealtime() < endingDeadline) {
            if (!endUnverified) {
                // Refresh the actual sender receipt too; no saved JSON becomes a receipt capability.
                press("quantum.payment.verify"); top()
                assertTrue(device.wait(Until.hasObject(By.textContains("The wallet sent the exact transfer.")), 30000))
            }
            press("quantum.payment.end"); confirmEndAuthorization(); top()
            ended = device.wait(Until.hasObject(By.textContains(if (endUnverified)
                "Expired; payment outcome unverified." else "The old authorization has ended.")), 15000)
            if (!ended) {
                assertTrue(device.hasObject(By.textContains("The original authorization has not been proven expired.")))
                press("quantum.payment.reload"); top(); android.os.SystemClock.sleep(2000)
            }
        }
        assertTrue("Actual App did not durably end the expired original authorization", ended)
        assertNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        val archived = runBlocking { repository.quantumLocalPaymentHistory(wallet) }.single()
        assertEquals(signed.id, archived.operationId)
        assertEquals(network.tos.wallet.data.account.pq.QuantumAuthorizationRetirement.State.RELEASE_COMPLETED, archived.state)
        assertEquals(if (endUnverified) network.tos.wallet.data.account.pq.QuantumAuthorizationRetirement.Result.EXPIRED_UNVERIFIED
            else network.tos.wallet.data.account.pq.QuantumAuthorizationRetirement.Result.SENT, archived.result)
        File(context.cacheDir, "quantum-app-first-local-summary.json").writeBytes(
            File(context.noBackupFilesDir, "quantum-payment-outbox/.retirement-history/${signed.id}.json").readBytes())
        if (endUnverified) {
            assertNull("Unverified expiry must not fabricate a sender transaction", archived.transactionHash)
            assertNull(archived.logicalTime)
            assertFalse("Ending an unverified authorization must not open a new payment", field("quantum.payment.recipient").isEnabled)
            assertNull(runBlocking { repository.pendingQuantumPayment(wallet) })
            return
        }
        assertFalse("Ended payment silently resumed editing", field("quantum.payment.recipient").isEnabled)
        press("quantum.payment.reload"); top()
        assertTrue(device.wait(Until.hasObject(By.textContains("The old authorization ended.")), 15000))
        assertFalse("Reload bypassed explicit new-payment consent", field("quantum.payment.recipient").isEnabled)
        onView(withContentDescription("quantum.payment.recipient")).check(matches(withText("")))
        onView(withContentDescription("quantum.payment.amount")).check(matches(withText("")))
        onView(withContentDescription("quantum.payment.comment")).check(matches(withText("")))
        // Close and reopen via the actual main Send route: this is a fresh Fragment with no
        // transient `ended` flag. Its durable local history must restore the UI consent gate.
        press("quantum.payment.close")
        resource("send").click(); top()
        assertTrue(device.wait(Until.hasObject(By.textContains("The old authorization ended.")), 15000))
        assertFalse("Recreated page bypassed explicit new-payment consent", field("quantum.payment.recipient").isEnabled)
        onView(withContentDescription("quantum.payment.recipient")).check(matches(withText("")))
        onView(withContentDescription("quantum.payment.amount")).check(matches(withText("")))
        onView(withContentDescription("quantum.payment.comment")).check(matches(withText("")))
        press("quantum.payment.localHistory")
        assertTrue(device.wait(Until.hasObject(By.textContains("Retirement completed locally.")), 15000))
        assertTrue(field("quantum.payment.localHistory.details").text.contains(signed.id.toString()))
        assertNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        press("quantum.payment.new"); top()
        onView(withContentDescription("quantum.payment.recipient")).check(matches(withText("")))
        onView(withContentDescription("quantum.payment.amount")).check(matches(withText("")))
        onView(withContentDescription("quantum.payment.comment")).check(matches(withText("")))
        field("quantum.payment.recipient").text = target
        field("quantum.payment.amount").text = "0.5"
        field("quantum.payment.comment").text = "Android App explicit second payment"
        press("quantum.payment.review"); top()
        assertTrue(device.wait(Until.hasObject(By.textContains("Review the exact recipient")), 30000))
        assertFalse(field("quantum.payment.details").text.contains("first payment also deploys"))
        assertNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        press("quantum.payment.sign"); pin()
        assertTrue(device.wait(Until.gone(By.res(context.packageName, "num_pad")), 10000)); top()
        assertTrue(device.wait(Until.hasObject(By.textContains("Estimated total debit:")), 45000))
        assertTrue(field("quantum.payment.details").text.contains("Fee quote expires:"))
        assertTrue(field("quantum.payment.details").text.contains("Original authorization deadline:"))
        val secondSigned = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertNotEquals(signed.id, secondSigned.id); assertFalse(secondSigned.deploy)
        assertEquals(java.math.BigInteger("500000000"), secondSigned.intent.amount)
        assertFalse(originalBOC.contentEquals(checkNotNull(secondSigned.signedBOC)))
        val firstRequest = network.tos.blockchain.ton.contract.QuantumStoredSelfPayRequest.parse(signed.requestBOC)
        val secondRequest = network.tos.blockchain.ton.contract.QuantumStoredSelfPayRequest.parse(secondSigned.requestBOC)
        assertEquals(firstRequest.nonce + 1uL, secondRequest.nonce)
        assertTrue(secondSigned.deadline > signed.deadline)
        val secondBOC = checkNotNull(secondSigned.signedBOC)
        press("quantum.payment.submit"); top()
        assertTrue(device.wait(Until.hasObject(By.textContains("Payment outcome remains unverified")), 30000))
        var secondSent = false
        repeat(6) {
            if (!secondSent) { press("quantum.payment.verify"); top(); secondSent = device.wait(Until.hasObject(By.textContains("The wallet sent the exact transfer.")), 15000) }
        }
        assertTrue("Explicit second App payment has no authenticated sender receipt", secondSent)
        val second = checkNotNull(runBlocking { repository.pendingQuantumPayment(wallet) })
        assertEquals(secondSigned.id, second.id); assertArrayEquals(secondBOC, second.signedBOC)
        assertEquals(network.tos.wallet.data.account.pq.QuantumPaymentOutbox.Phase.UNKNOWN, second.phase)
        assertEquals(1, runBlocking { repository.quantumLocalPaymentHistory(wallet) }.size)
        File(context.cacheDir, "quantum-app-second-payment-public-receipt.json").writeText(org.json.JSONObject()
            .put("scope", "actual App explicit second payment after proven original expiry and durable retirement; availability-only candidate")
            .put("wallet", rawAddress).put("local_wallet_id", wallet.id).put("birth_identity_hash", birthHash)
            .put("recipient", target).put("operation", second.id.toString()).put("amount_nano", "500000000")
            .put("message_sha256", java.security.MessageDigest.getInstance("SHA-256").digest(secondBOC).joinToString("") { "%02x".format(it.toInt() and 255) })
            .put("signature_deadline", second.deadline).put("phase", second.phase.name).put("fee_approval", second.feeApproval).toString(2))
        File(context.cacheDir, "quantum-app-second-public-outbox.json").writeBytes(journal.readBytes())
    }

    @Test fun freshNetworkCreatesQuantumFromActualOnboardingWithProtectedCustody() {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = requireNotNull(args.getString("quantumRpc")) { "Fresh Quantum test node required" }
        val profile = QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash")))
        api.setCustomTosRpcEndpoint(endpoint)
        profile.save(context)
        launch()
        click("Create new wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Create passcode")), 15000))
        pin()
        assertTrue(device.wait(Until.hasObject(By.text("Re-enter passcode")), 15000))
        pin()
        assertTrue(device.wait(Until.hasObject(By.text("Customize your Wallet")), 15000))
        resource("input_field").text = "Quantum live creation"
        resource("label_button").click()
        // Creation confirms the saved PIN before touching custody.
        pin()
        val deadline = android.os.SystemClock.elapsedRealtime() + 90000
        var wallets = runBlocking { repository.getWallets() }
        while (wallets.isEmpty() && android.os.SystemClock.elapsedRealtime() < deadline) {
            assertFalse("Creation displayed an error", device.hasObject(By.text("Wallet creation did not finish")))
            android.os.SystemClock.sleep(500)
            wallets = runBlocking { repository.getWallets() }
        }
        val wallet = wallets.single()
        assertTrue("Created wallet did not reach the main screen", device.wait(Until.hasObject(By.text("TOS")), 30000))
        assertEquals(wallet.id, runBlocking { repository.getSelectedWallet() }?.id)
        assertTrue(wallet.isQuantum)
        assertNull(wallet.classicalPublicKey)
        assertNull(runBlocking { repository.getPrivateKey(wallet.id) })
        assertEquals(24, runBlocking { repository.getMnemonic(wallet.id) }!!.size)
        val record = QuantumCreationRecord.decode(File(context.noBackupFilesDir, "quantum-creation/${wallet.id}.json").readBytes())
        assertEquals(wallet.quantumIdentity, record.identity)
        assertEquals(profile.rootHash, record.profile.rootHash)
        verifyQuantumBalanceAndFailureRecovery(wallet, endpoint)
        verifyFundedQuantumTotals(profile, endpoint)
        File(context.cacheDir, "quantum-live-creation-receipt.json").writeBytes(record.encode())
        val authority = record.identity.wallet.initialAuthority
        val binding = QuantumSeedVault.Context(authority.namespace, authority.globalId, 0, 0)
        val prefs = Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true)
        val vault = QuantumSeedVault(prefs)
        val key = QuantumDeviceKey.get(false)
        assertArrayEquals(authority.primaryKey, vault.publicKey(wallet.id, QuantumRole.PRIMARY, binding, key))
        assertArrayEquals(authority.rescueKey, vault.publicKey(wallet.id, QuantumRole.RESCUE, binding, key))
        assertEquals(wallet, runBlocking { repository.getWalletById(wallet.id) })
        // The main registry and both roles can be removed; unrelated services survive.
        prefs.edit().putString("unrelated-test-marker", "keep").commit()
        runBlocking { repository.delete(wallet) }
        assertFalse(prefs.contains("quantum.mnemonic.v1.${wallet.id}"))
        for (role in QuantumRole.entries) assertFalse(prefs.contains("quantum.seed.v1.${role.id}.${wallet.id}"))
        assertEquals("keep", prefs.getString("unrelated-test-marker", null))
        prefs.edit().remove("unrelated-test-marker").commit()
    }

    private fun verifyQuantumBalanceAndFailureRecovery(wallet: network.tos.wallet.data.account.entities.WalletEntity, endpoint: String,
        expected: java.math.BigInteger = java.math.BigInteger.ZERO) {
        val assets = GlobalContext.get().get<network.tos.wallet.app.manager.assets.AssetsManager>()
        val currency = network.tos.wallet.data.core.currency.WalletCurrency.TON
        val balance = runBlocking { repository.readQuantumAccount(wallet) }
        assertTrue(balance.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Absent ||
            balance.status is network.tos.wallet.data.account.pq.QuantumSelfPayAccount.Status.Uninitialized)
        assertEquals(expected, balance.balance)
        assertEquals(expected, runBlocking { assets.getTokens(wallet, currency, true) }.single().balance.toBigInteger())
        assets.setCachedTotalBalance(wallet, currency, true, network.tos.icu.Coins.ofNano("999999999000000000"))
        assertNull(assets.getCachedTotalBalance(wallet, currency, true))
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "wallet_balance")), 30000))
        fun refresh() {
            val bounds = resource("refresh").visibleBounds
            val start = maxOf(bounds.top + 120, resource("header").visibleBounds.bottom + 120)
            assertTrue(device.swipe(bounds.centerX(), start, bounds.centerX(), minOf(start + 650, bounds.bottom - 100), 50))
        }
        QuantumBalancePoisonServer().use { poison ->
            try {
                api.setCustomTosRpcEndpoint(poison.endpoint)
                // Positive control: the ordinary endpoint really offers a usable
                // false balance. It must not become the Quantum fallback.
                val unproven = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    api.getTosBalance(wallet.accountId, wallet.testnet, "TON")
                }
                assertEquals(java.math.BigInteger("999999999000000000"), unproven!!.value.toBigInteger())
                poison.methods.clear()
                refresh()
                val unavailable = device.wait(Until.hasObject(By.text("Balance unavailable")), 30000)
                assertTrue("Missing proof failure UI; methods=${poison.methods}; package=${device.currentPackageName}", unavailable)
                assertFalse(device.hasObject(By.res(context.packageName, "wallet_balance")))
                assertTrue(poison.methods.contains("getProofQuery"))
                assertFalse(poison.methods.contains("getAddressInformation"))
                assertNull(runBlocking { assets.requestTotalBalance(wallet, network.tos.wallet.data.core.currency.WalletCurrency.USD, true) })
                assertNull(runBlocking { assets.getToken(wallet, "TON") })
                assertTrue(runBlocking { assets.getTokens(wallet, listOf("TON")) }.isEmpty())
                click(wallet.label.name)
                assertTrue(device.wait(Until.hasObject(By.text("Add wallet")), 15000))
                assertTrue(device.wait(Until.hasObject(By.text("Balance unavailable")), 15000))
                assertEquals("network.tos.wallet", device.currentPackageName)
                device.pressBack()
            } finally { api.setCustomTosRpcEndpoint(endpoint) }
        }
        // The current selection must not replace the saved wallet's anchor.
        QuantumNetworkProfile(2, "ab".repeat(32), "cd".repeat(32)).save(context)
        refresh()
        assertTrue(device.wait(Until.hasObject(By.res(context.packageName, "wallet_balance")), 30000))
        assertFalse(device.hasObject(By.text("Balance unavailable")))
        assertEquals(expected, runBlocking { repository.readQuantumAccount(wallet) }.balance)
    }

    private fun verifyFundedQuantumTotals(profile: QuantumNetworkProfile, endpoint: String) {
        val args = InstrumentationRegistry.getArguments()
        val identity = network.tos.blockchain.ton.contract.TosQuantumSelfPayIdentity.fromBoc(
            android.util.Base64.decode(requireNotNull(args.getString("quantumFundedIdentity")), android.util.Base64.NO_WRAP))
        val expected = java.math.BigInteger(requireNotNull(args.getString("quantumFundedNanos")))
        assertTrue(expected > java.math.BigInteger.ZERO)
        val id = java.util.UUID.randomUUID()
        try {
            QuantumCreationRecord(id, profile, identity).save(context)
            val transport = network.tos.wallet.data.account.pq.QuantumProofHttpTransport(
                (endpoint + "/jsonRPC").toHttpUrl(), okhttp3.OkHttpClient())
            val request = org.json.JSONObject().put("mode", "live").put("max_age_seconds", 300)
                .put("config_params", org.json.JSONArray(listOf(19))).toString().toByteArray()
            QuantumProofSession(context, id, profile.anchor()).enrollBound(request, System.currentTimeMillis() / 1000, transport)
            val wallet = network.tos.wallet.data.account.entities.WalletEntity(id.toString(),
                network.tos.wallet.data.account.entities.WalletIdentity.Quantum(identity),
                network.tos.wallet.data.account.Wallet.Type.Default,
                network.tos.wallet.data.account.Wallet.Label("Public funded fixture"), initialized = true)
            val assets = GlobalContext.get().get<network.tos.wallet.app.manager.assets.AssetsManager>()
            val total = runBlocking { assets.requestTotalBalance(wallet, network.tos.wallet.data.core.currency.WalletCurrency.USD, true) }
            assertEquals(expected, requireNotNull(total).toBigInteger())
            val item = network.tos.wallet.app.ui.screen.wallet.picker.list.Adapter.map(context, listOf(wallet), wallet,
                network.tos.wallet.data.core.currency.WalletCurrency.USD,
                listOf(network.tos.wallet.app.manager.assets.WalletBalanceEntity(wallet.accountId, false, total)))
                .first() as network.tos.wallet.app.ui.screen.wallet.picker.list.Item.Wallet
            assertTrue(item.balance.toString().contains("TOS"))
            assertFalse(item.balance.toString().contains("$"))
        } finally {
            File(context.noBackupFilesDir, "quantum-proof-checkpoints/$id").deleteRecursively()
            File(context.noBackupFilesDir, "quantum-creation/$id.json").delete()
        }
    }

    /** First half of a process-death test. The runner must retain this installation for the next method. */
    @Test fun mirrorFailureLeavesAnEnrolledWalletForColdResume() {
        val args = InstrumentationRegistry.getArguments()
        api.setCustomTosRpcEndpoint(requireNotNull(args.getString("quantumRpc")))
        QuantumNetworkProfile(requireNotNull(args.getString("quantumGlobalId")).toInt(),
            requireNotNull(args.getString("quantumRootHash")), requireNotNull(args.getString("quantumFileHash"))).save(context)
        val mirror = GlobalContext.get().get<network.tos.wallet.data.rn.RNLegacy>()
        runBlocking { mirror.getWallets() }
        fun database() = android.database.sqlite.SQLiteDatabase.openDatabase(context.getDatabasePath("RKStorage").path, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
        database().use { it.execSQL("CREATE TRIGGER interrupt_creation BEFORE INSERT ON catalystLocalStorage WHEN NEW.key='walletsStore' BEGIN SELECT RAISE(ABORT, 'creation interruption'); END") }
        try {
            launch(); click("Create new wallet")
            assertTrue(device.wait(Until.hasObject(By.text("Create passcode")), 15000)); pin()
            assertTrue(device.wait(Until.hasObject(By.text("Re-enter passcode")), 15000)); pin()
            assertTrue(device.wait(Until.hasObject(By.text("Customize your Wallet")), 15000))
            resource("input_field").text = "Interrupted Quantum wallet"
            resource("label_button").click(); pin()
            assertTrue(device.wait(Until.hasObject(By.text("Wallet creation did not finish")), 60000))
            val wallet = runBlocking { repository.getWallets() }.single()
            val record = runBlocking { repository.pendingQuantumCreations() }.single()
            assertEquals(wallet.id, record.id.toString())
            assertTrue(runBlocking { mirror.getWallets().wallets.isEmpty() })
            val prefs = Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true)
            fun digest(role: QuantumRole) = java.security.MessageDigest.getInstance("SHA-256")
                .digest(requireNotNull(prefs.getString("quantum.seed.v1.${role.id}.${wallet.id}", null)).toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val receipt = org.json.JSONObject().put("id", wallet.id).put("address", record.identity.address.toString()).put("creation_process", android.os.Process.myPid())
                .put("record", org.json.JSONObject(record.encode().toString(Charsets.UTF_8)))
                .put("primary_ciphertext_sha256", digest(QuantumRole.PRIMARY)).put("rescue_ciphertext_sha256", digest(QuantumRole.RESCUE))
            File(context.cacheDir, "quantum-cold-resume-receipt.json").writeText(receipt.toString())
            // A changed creation profile must never redirect this already-enrolled wallet.
            QuantumNetworkProfile(2, "ab".repeat(32), "cd".repeat(32)).save(context)
        } finally { database().use { it.execSQL("DROP TRIGGER interrupt_creation") } }
    }

    /** Second half: start a new application process with the exact persisted state above. */
    @Test fun coldResumeUsesOriginalAnchorAndDoesNotDuplicateWalletOrReplaceKeys() {
        val receipt = org.json.JSONObject(File(context.cacheDir, "quantum-cold-resume-receipt.json").readText())
        val id = receipt.getString("id")
        assertNotEquals(receipt.getInt("creation_process"), android.os.Process.myPid())
        assertEquals(2, QuantumNetworkProfile.selected(context)!!.globalId)
        assertEquals(id, runBlocking { repository.pendingQuantumCreations() }.single().id.toString())
        launch(pending = true)
        click("Create new wallet")
        assertTrue(device.wait(Until.hasObject(By.text("Resume unfinished wallet")), 15000))
        click(receipt.getString("address"))
        assertTrue(device.wait(Until.hasObject(By.text("Customize your Wallet")), 15000))
        resource("label_button").click(); pin()
        assertTrue("Resumed wallet did not reach the main screen", device.wait(Until.hasObject(By.text("TOS")), 60000))
        val wallet = runBlocking { repository.getWallets() }.single()
        assertEquals(id, wallet.id)
        assertEquals(id, runBlocking { repository.getSelectedWallet() }!!.id)
        assertEquals(1, wallet.networkGlobalId)
        val mirror = GlobalContext.get().get<network.tos.wallet.data.rn.RNLegacy>()
        assertEquals(listOf(id), runBlocking { mirror.getWallets().wallets.map { it.identifier } })
        assertTrue(runBlocking { repository.pendingQuantumCreations().isEmpty() })
        val prefs = Security.pref(context, "_network_tos_quantum_creation_key_", "quantum_creation_custody", requireUnlockedDevice = true)
        fun digest(role: QuantumRole) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(requireNotNull(prefs.getString("quantum.seed.v1.${role.id}.$id", null)).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(receipt.getString("primary_ciphertext_sha256"), digest(QuantumRole.PRIMARY))
        assertEquals(receipt.getString("rescue_ciphertext_sha256"), digest(QuantumRole.RESCUE))
        val record = QuantumCreationRecord.load(context, java.util.UUID.fromString(id))
        assertEquals(receipt.getJSONObject("record").getString("identity"), org.json.JSONObject(record.encode().toString(Charsets.UTF_8)).getString("identity"))
        val again = runBlocking { repository.resumeQuantumCreation(record.id,
            network.tos.wallet.data.account.Wallet.NewLabel(listOf("Retry"), "⭐", 0),
            backupConfirmed = true) }
        assertEquals(wallet, again)
        assertEquals(listOf(id), runBlocking { mirror.getWallets().wallets.map { it.identifier } })
        assertEquals(receipt.getString("primary_ciphertext_sha256"), digest(QuantumRole.PRIMARY))
        assertEquals(receipt.getString("rescue_ciphertext_sha256"), digest(QuantumRole.RESCUE))
        File(context.cacheDir, "quantum-cold-resume-success.json").writeText(receipt.put("resumed", true).put("resume_process", android.os.Process.myPid()).toString())
    }

    @Test fun partialPinRecordRequiresAuthenticationInsteadOfNewPin() = runBlocking {
        val store = PasscodeStore(context)
        store.setPinCode("1234")
        val prefs = Security.pref(context, "_network_tos_passcode_master_key_", "passcode", requireUnlockedDevice = true)
        assertTrue(prefs.edit().remove("code_salt").commit())
        assertTrue(store.hasPinCode)
        assertTrue(GlobalContext.get().get<PasscodeManager>().hasPinCode())
        assertFalse(store.compare("1234"))
    }
}
