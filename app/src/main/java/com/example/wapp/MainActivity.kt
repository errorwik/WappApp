package com.example.wapp

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.repository.LimitRepository
import com.example.wapp.data.repository.TransactionRepository
import com.example.wapp.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: WappApplication
    private val ussdViewModel: UssdViewModel by viewModels()
    private lateinit var contactAdapter: ContactAutoCompleteAdapter
    private var phoneTextWatcher: TextWatcher? = null
    private var isUpdatingPhoneText = false
    private var userManuallyChangedSim = false
    private var lastTransactionTapMs = 0L
    private var activeTransactionDialog: AlertDialog? = null
    private var startupPromptsChecked = false
    private var isNotesFabRevealed = false
    private val notesAutoTuckHandler = Handler(Looper.getMainLooper())
    private val notesAutoTuckRunnable = Runnable { tuckNotesFab(animated = true) }

    private val ussdResponseListener: (String) -> Unit = { response ->
        runOnUiThread {
            binding.ussdResponseText.text = response
            binding.ussdResponseText.visibility = View.VISIBLE
            binding.ussdResponseContainer.visibility = View.VISIBLE
            hideNotesOverlayForSheet()
            binding.ussdCancelButton.visibility = View.GONE
            binding.ussdOkButton.visibility = View.VISIBLE
            ussdViewModel.postResponse(response)
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.containsKey(Manifest.permission.CALL_PHONE)) {
            val granted = results[Manifest.permission.CALL_PHONE] == true
            Toast.makeText(
                this,
                getString(if (granted) R.string.call_permission_granted else R.string.call_permission_denied),
                Toast.LENGTH_SHORT
            ).show()
        }
        refreshSimSlotLabels()
    }

    private val contactPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val selectedPhone = result.data?.getStringExtra(ContactsActivity.EXTRA_SELECTED_PHONE)
                ?.trim().orEmpty()
            if (selectedPhone.isNotEmpty()) {
                setPhoneFieldText(selectedPhone)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication
        lifecycleScope.launch {
            app.ensureInitialized()
            if (runCatching { app.container.authRepository.currentUser() }.getOrNull() != null) {
                launch(Dispatchers.IO) {
                    runCatching { app.container.businessRepository.loadActiveSession() }
                }
            }
        }

        val baseHeaderTop = binding.homeHeaderContainer.paddingTop
        val baseScrollBottom = binding.mainScroll.paddingBottom
        val baseFabBottom = (binding.notesFab.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val baseHandleBottom = (binding.notesEdgeHandle.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val baseSheetBottom = (binding.ussdResponseContainer.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, 0, bars.right, 0)
            binding.homeHeaderContainer.setPadding(
                binding.homeHeaderContainer.paddingLeft,
                baseHeaderTop + bars.top,
                binding.homeHeaderContainer.paddingRight,
                binding.homeHeaderContainer.paddingBottom
            )
            binding.mainScroll.setPadding(
                binding.mainScroll.paddingLeft,
                binding.mainScroll.paddingTop,
                binding.mainScroll.paddingRight,
                baseScrollBottom + maxOf(bars.bottom, ime.bottom)
            )
            (binding.notesFab.layoutParams as ViewGroup.MarginLayoutParams).apply {
                bottomMargin = baseFabBottom + bars.bottom
                binding.notesFab.layoutParams = this
            }
            (binding.notesEdgeHandle.layoutParams as ViewGroup.MarginLayoutParams).apply {
                bottomMargin = baseHandleBottom + bars.bottom
                binding.notesEdgeHandle.layoutParams = this
            }
            (binding.ussdResponseContainer.layoutParams as ViewGroup.MarginLayoutParams).apply {
                bottomMargin = baseSheetBottom + bars.bottom
                binding.ussdResponseContainer.layoutParams = this
            }
            insets
        }

        setupSimSelection()
        setupPhoneAutoComplete()
        setupUssdResponseListener()
        setupInputWatchers()
        setupButtonActions()
        setupTopAppBarMenu()
        observeUssdEngineState()
        observeMessagesBadge()
        if (!app.container.appLockManager.isLocked.value) {
            startupPromptsChecked = true
            promptAccessibilityIfNeeded()
            requestStartupPermissionsIfNeeded()
        }
        handleIncomingContactSelection(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingContactSelection(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshWorkspaceHeader()
        refreshSimSlotLabels()
        applyDefaultSimIfUnchanged()
        if (binding.ussdResponseContainer.visibility != View.VISIBLE) {
            tuckNotesFab(animated = false)
        }
        if (!startupPromptsChecked && !app.container.appLockManager.isLocked.value) {
            startupPromptsChecked = true
            promptAccessibilityIfNeeded()
            requestStartupPermissionsIfNeeded()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        if (ev?.action == MotionEvent.ACTION_DOWN && isNotesFabRevealed) {
            val fabRect = Rect()
            binding.notesFab.getGlobalVisibleRect(fabRect)
            if (!fabRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                tuckNotesFab(animated = true)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        notesAutoTuckHandler.removeCallbacks(notesAutoTuckRunnable)
        UssdEventBus.unsubscribe(ussdResponseListener)
        super.onDestroy()
    }

    private fun handleIncomingContactSelection(incomingIntent: Intent?) {
        val selectedPhone = incomingIntent?.getStringExtra(ContactsActivity.EXTRA_SELECTED_PHONE)
            ?.trim().orEmpty()
        if (selectedPhone.isNotEmpty()) {
            setPhoneFieldText(selectedPhone)
            incomingIntent?.removeExtra(ContactsActivity.EXTRA_SELECTED_PHONE)
        }
    }

    private fun setPhoneFieldText(value: String) {
        isUpdatingPhoneText = true
        binding.phoneEdit.setText(value, false)
        binding.phoneEdit.setSelection(value.length)
        binding.phoneEdit.dismissDropDown()
        binding.phoneInputLayout.error = null
        isUpdatingPhoneText = false
    }

    private fun activeBusinessId(): String {
        return app.container.sessionPrefs.getCachedSession()?.businessId ?: "local"
    }

    private fun refreshWorkspaceHeader() {
        val session = app.container.sessionPrefs.getCachedSession()
        if (session != null) {
            binding.headerWorkspaceName.text = session.businessName
            binding.headerRoleBadge.text = session.role.name
            binding.headerRoleBadge.visibility = View.VISIBLE
            binding.topAppBar.subtitle = getString(R.string.home_brand_tagline)
        } else {
            binding.headerWorkspaceName.text = getString(R.string.home_workspace_local)
            binding.headerRoleBadge.visibility = View.GONE
            binding.topAppBar.subtitle = getString(R.string.home_brand_tagline)
        }
    }

    private fun canPerformAction(check: (com.example.wapp.data.remote.BusinessSession) -> Boolean): Boolean {
        val session = app.container.sessionPrefs.getCachedSession() ?: return true
        if (!session.active) {
            Toast.makeText(this, getString(R.string.member_deactivated_notice), Toast.LENGTH_LONG).show()
            return false
        }
        if (!check(session)) {
            Toast.makeText(this, getString(R.string.permission_denied_action), Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun hasCallPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestStartupPermissionsIfNeeded() {
        val missing = mutableListOf<String>()
        if (!hasCallPermission()) {
            missing.add(Manifest.permission.CALL_PHONE)
        }
        if (!SimSlotHelper.hasReadPhoneStatePermission(this)) {
            missing.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !WappNotificationHelper.hasNotificationPermission(this)
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            app.container.appLockManager.suppressNextBackgroundLock()
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    private fun setupSimSelection() {
        binding.sim0Radio.setOnClickListener { userManuallyChangedSim = true }
        binding.sim1Radio.setOnClickListener { userManuallyChangedSim = true }
        refreshSimSlotLabels()
        applyDefaultSimIfUnchanged()
    }

    private fun refreshSimSlotLabels() {
        val sims = SimSlotHelper.getAvailableSims(this)
        sims.getOrNull(0)?.let { binding.sim0Radio.text = it.radioLabel }
        sims.getOrNull(1)?.let { binding.sim1Radio.text = it.radioLabel }
    }

    private fun applyDefaultSimIfUnchanged() {
        if (userManuallyChangedSim) return
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val fallbackSim = prefs.getInt("default_sim_slot", 0)
        setSelectedSimRadio(fallbackSim)

        lifecycleScope.launch {
            app.ensureInitialized()
            val roomSettings = app.container.database.appSettingsDao().getLocalSettings()
            if (!userManuallyChangedSim && roomSettings != null) {
                setSelectedSimRadio(roomSettings.defaultSimSlot)
            }
        }
    }

    private fun setSelectedSimRadio(slot: Int) {
        if (slot == 1) {
            binding.sim1Radio.isChecked = true
        } else {
            binding.sim0Radio.isChecked = true
        }
    }

    private fun setupPhoneAutoComplete() {
        contactAdapter = ContactAutoCompleteAdapter(this)
        binding.phoneEdit.setAdapter(contactAdapter)
        binding.phoneEdit.threshold = ContactAutoCompleteAdapter.MIN_QUERY_LENGTH

        binding.phoneEdit.setOnItemClickListener { parent, _, position, _ ->
            val selectedItem = parent.getItemAtPosition(position)
            val selectedNumber = when (selectedItem) {
                is PhoneSuggestionItem -> selectedItem.phone
                is ContactEntity -> selectedItem.phone
                else -> selectedItem?.toString()?.trim().orEmpty()
            }
            if (selectedNumber.isNotEmpty()) {
                setPhoneFieldText(selectedNumber)
            }
        }

        // Save valid entered numbers when leaving the field without showing any recent-number dropdown on empty focus/click.
        binding.phoneEdit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val raw = binding.phoneEdit.text?.toString()?.trim().orEmpty()
                if (isCompleteNumberToSaveOnBlur(raw)) {
                    recordInputtedNumberIfValid(raw, "Entered")
                }
            }
        }

        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val bizId = activeBusinessId()
                combine(
                    app.container.contactRepository.observeContacts(bizId),
                    app.container.recentNumbersStore.observeRecentNumbers(bizId)
                ) { contacts, recent ->
                    ContactAutoCompleteAdapter.buildMergedSuggestions(contacts, recent)
                }
                    .flowOn(Dispatchers.Default)
                    .collect { merged ->
                        contactAdapter.setMergedSuggestions(merged)
                    }
            }
        }
    }

    private fun isCompleteNumberToSaveOnBlur(raw: String): Boolean {
        if (raw.isBlank()) return false
        if (InputValidator.validateGhanaPhone(raw).isValid) return true
        // Avoid saving an incomplete 0244... Ghana prefix as a 4-digit merchant ID on blur
        return !raw.startsWith("0") && InputValidator.validateMerchantNumber(raw).isValid
    }

    private fun recordInputtedNumberIfValid(rawNumber: String, label: String = "") {
        if (rawNumber.isBlank()) return
        app.container.recentNumbersStore.recordNumber(
            businessId = activeBusinessId(),
            rawNumber = rawNumber,
            label = label
        )
    }

    private fun setupUssdResponseListener() {
        UssdEventBus.subscribe(ussdResponseListener)
        binding.ussdOkButton.setOnClickListener {
            binding.ussdResponseContainer.visibility = View.GONE
            showNotesEdgeRestingState()
        }
        binding.ussdCancelButton.setOnClickListener {
            UssdAccessibilityService.cancelSession()
        }
    }

    private fun observeMessagesBadge() {
        lifecycleScope.launch {
            app.ensureInitialized()
            app.container.messageRepository.ensureSelfConversationExists()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.messageRepository.startInboxListeners()
                combine(
                    app.container.messageRepository.observeTotalUnreadCount(),
                    app.container.messageRepository.observePendingIncomingRequestCount()
                ) { unread, pending -> unread + pending }
                    .collect { total ->
                        val item = binding.topAppBar.menu.findItem(R.id.action_messages)
                        item?.title = if (total > 0) {
                            "${getString(R.string.menu_messages)} ($total)"
                        } else {
                            getString(R.string.menu_messages)
                        }
                        if (total > 0) {
                            binding.headerMessagesBadge.text = getString(R.string.home_messages_badge_count, total)
                            binding.headerMessagesBadge.visibility = View.VISIBLE
                            binding.headerPinSafeBadge.visibility = View.GONE
                        } else {
                            binding.headerMessagesBadge.visibility = View.GONE
                            binding.headerPinSafeBadge.visibility = View.VISIBLE
                        }
                    }
            }
        }
    }

    private fun observeUssdEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                UssdEventBus.sessionState.collect { snapshot ->
                    when (snapshot.state) {
                        UssdEngineState.IDLE -> {
                            binding.ussdStatusText.visibility = View.GONE
                            binding.ussdCancelButton.visibility = View.GONE
                            if (binding.ussdResponseContainer.visibility != View.VISIBLE) {
                                showNotesEdgeRestingState()
                            }
                        }
                        UssdEngineState.FINISHED -> {
                            binding.ussdStatusText.visibility = View.VISIBLE
                            binding.ussdStatusText.text = snapshot.message
                            binding.ussdCancelButton.visibility = View.GONE
                            binding.ussdOkButton.visibility = View.VISIBLE
                            hideNotesOverlayForSheet()
                        }
                        else -> {
                            binding.ussdResponseContainer.visibility = View.VISIBLE
                            hideNotesOverlayForSheet()
                            binding.ussdStatusText.visibility = View.VISIBLE
                            binding.ussdStatusText.text = snapshot.message
                            binding.ussdResponseText.visibility = View.GONE
                            binding.ussdCancelButton.visibility = View.VISIBLE
                            binding.ussdOkButton.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun setupInputWatchers() {
        phoneTextWatcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (isUpdatingPhoneText || s == null) return
                binding.phoneInputLayout.error = null
                val raw = s.toString().trim()
                val ghanaCheck = InputValidator.validateGhanaPhone(raw)
                if (ghanaCheck.isValid) {
                    recordInputtedNumberIfValid(ghanaCheck.normalizedForUssd, "Entered")
                }
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        }
        binding.phoneEdit.addTextChangedListener(phoneTextWatcher)

        binding.amountEdit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                binding.amountInputLayout.error = null
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        binding.clearButton.setOnClickListener {
            binding.amountEdit.text?.clear()
            binding.phoneEdit.text?.clear()
            binding.amountInputLayout.error = null
            binding.phoneInputLayout.error = null
            binding.portedCheck.isChecked = false
        }
    }

    private fun setupButtonActions() {
        binding.pickContactButton.setOnClickListener {
            val intent = Intent(this, ContactsActivity::class.java).apply {
                putExtra(ContactsActivity.EXTRA_PICKER_MODE, true)
            }
            contactPickerLauncher.launch(intent)
        }
        binding.saveContactButton.setOnClickListener {
            val currentPhone = binding.phoneEdit.text?.toString()?.trim().orEmpty()
            recordInputtedNumberIfValid(currentPhone, "Saved")
            val intent = Intent(this, ContactsActivity::class.java).apply {
                putExtra(ContactsActivity.EXTRA_PICKER_MODE, true)
                if (currentPhone.isNotEmpty()) {
                    putExtra(ContactsActivity.EXTRA_PREFILL_PHONE, currentPhone)
                }
            }
            contactPickerLauncher.launch(intent)
        }

        binding.cashInButton.setOnClickListener {
            if (!isRapidDuplicateTap() && canPerformAction { it.permissions.canRunTransactions }) handleCashIn()
        }
        binding.cashOutButton.setOnClickListener {
            if (!isRapidDuplicateTap() && canPerformAction { it.permissions.canRunTransactions }) handleCashOut()
        }
        binding.airtimeButton.setOnClickListener {
            if (!isRapidDuplicateTap() && canPerformAction { it.permissions.canRunTransactions }) handleAirtime()
        }
        binding.payMerchantButton.setOnClickListener {
            if (!isRapidDuplicateTap() && canPerformAction { it.permissions.canRunTransactions }) handlePayMerchant()
        }
        binding.customUssdButton.setOnClickListener {
            if (!isRapidDuplicateTap() && canPerformAction { it.permissions.canRunTransactions }) handleCustomUssd()
        }
        binding.createCustomButton.setOnClickListener {
            if (canPerformAction { it.permissions.canEditCustomUssd }) {
                startActivity(Intent(this, CustomUssdActivity::class.java))
            }
        }
        tuckNotesFab(animated = false)
        binding.notesEdgeHandle.setOnClickListener {
            revealNotesFab()
        }
        binding.notesFab.setOnClickListener {
            notesAutoTuckHandler.removeCallbacks(notesAutoTuckRunnable)
            startActivity(
                Intent(this, ChatActivity::class.java).apply {
                    putExtra(
                        ChatActivity.EXTRA_CONVERSATION_ID,
                        app.container.messageRepository.activeSelfConversationId()
                    )
                }
            )
        }
    }

    private fun notesTuckedOffsetPx(): Float {
        val density = resources.displayMetrics.density
        val minClearance = (140f * density).toInt()
        val width = maxOf(binding.notesFab.width, minClearance)
        return width + 24f * density
    }

    private fun hideNotesOverlayForSheet() {
        notesAutoTuckHandler.removeCallbacks(notesAutoTuckRunnable)
        isNotesFabRevealed = false
        binding.notesFab.animate().cancel()
        binding.notesEdgeHandle.animate().cancel()
        binding.notesFab.visibility = View.GONE
        binding.notesEdgeHandle.visibility = View.GONE
    }

    private fun showNotesEdgeRestingState() {
        binding.notesFab.visibility = View.VISIBLE
        if (!isNotesFabRevealed) {
            tuckNotesFab(animated = false)
        }
    }

    private fun revealNotesFab() {
        if (binding.ussdResponseContainer.visibility == View.VISIBLE) return
        isNotesFabRevealed = true
        notesAutoTuckHandler.removeCallbacks(notesAutoTuckRunnable)
        binding.notesEdgeHandle.animate().cancel()
        binding.notesEdgeHandle.animate()
            .alpha(0f)
            .translationX(28f * resources.displayMetrics.density)
            .setDuration(140L)
            .withEndAction {
                if (isNotesFabRevealed) {
                    binding.notesEdgeHandle.visibility = View.GONE
                }
            }
            .start()

        binding.notesFab.visibility = View.VISIBLE
        binding.notesFab.extend()
        binding.notesFab.translationX = notesTuckedOffsetPx()
        binding.notesFab.alpha = 0f
        binding.notesFab.animate().cancel()
        binding.notesFab.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(230L)
            .setInterpolator(OvershootInterpolator(0.9f))
            .start()

        notesAutoTuckHandler.postDelayed(notesAutoTuckRunnable, 4500L)
    }

    private fun tuckNotesFab(animated: Boolean) {
        notesAutoTuckHandler.removeCallbacks(notesAutoTuckRunnable)
        isNotesFabRevealed = false
        val offset = notesTuckedOffsetPx()
        binding.notesFab.animate().cancel()
        binding.notesEdgeHandle.animate().cancel()

        if (animated && binding.notesFab.isLaidOut) {
            binding.notesFab.animate()
                .translationX(offset)
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            binding.notesEdgeHandle.visibility = View.VISIBLE
            binding.notesEdgeHandle.alpha = 0f
            binding.notesEdgeHandle.translationX = 28f * resources.displayMetrics.density
            binding.notesEdgeHandle.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            binding.notesFab.translationX = offset
            binding.notesFab.alpha = 0f
            binding.notesFab.visibility = View.VISIBLE
            if (binding.ussdResponseContainer.visibility != View.VISIBLE) {
                binding.notesEdgeHandle.visibility = View.VISIBLE
                binding.notesEdgeHandle.alpha = 1f
                binding.notesEdgeHandle.translationX = 0f
            } else {
                binding.notesEdgeHandle.visibility = View.GONE
            }
        }
    }

    private fun isRapidDuplicateTap(): Boolean {
        if (activeTransactionDialog?.isShowing == true) return true
        val now = System.currentTimeMillis()
        if (now - lastTransactionTapMs < 700L) return true
        lastTransactionTapMs = now
        return false
    }

    private fun openReceiptForTransaction(transactionId: String) {
        val intent = Intent(this, TransactionDetailActivity::class.java).apply {
            putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID, transactionId)
        }
        startActivity(intent)
    }

    private fun formatShortTime(timestampMillis: Long): String {
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMillis))
    }

    private fun setupTopAppBarMenu() {
        com.example.wapp.ui.ToolbarMenuHelper.styleToolbarMenu(this, binding.topAppBar)
        binding.headerWorkspacePill.setOnClickListener {
            startActivity(Intent(this, ProfileActivity::class.java))
        }
        binding.headerMessagesBadge.setOnClickListener {
            startActivity(Intent(this, MessagesActivity::class.java))
        }
        binding.topAppBar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_messages -> {
                    startActivity(Intent(this, MessagesActivity::class.java))
                    true
                }
                R.id.action_history -> {
                    if (canPerformAction { it.permissions.canViewHistory }) {
                        startActivity(Intent(this, TransactionHistoryActivity::class.java))
                    }
                    true
                }
                R.id.action_reports -> {
                    if (canPerformAction { it.permissions.canViewHistory }) {
                        startActivity(Intent(this, ReportsActivity::class.java))
                    }
                    true
                }
                R.id.action_sync_backup -> {
                    startActivity(Intent(this, SyncBackupActivity::class.java))
                    true
                }
                R.id.action_contacts -> {
                    val intent = Intent(this, ContactsActivity::class.java).apply {
                        putExtra(ContactsActivity.EXTRA_PICKER_MODE, true)
                    }
                    contactPickerLauncher.launch(intent)
                    true
                }
                R.id.action_account -> {
                    startActivity(Intent(this, ProfileActivity::class.java))
                    true
                }
                R.id.action_lock_app -> {
                    if (app.container.appLockManager.isEnabled()) {
                        app.container.appLockManager.lockNow(this)
                    } else {
                        startActivity(Intent(this, LockSettingsActivity::class.java))
                    }
                    true
                }
                R.id.action_settings -> {
                    if (canPerformAction { it.permissions.canManageSettings }) {
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                    true
                }
                R.id.action_help_guide -> {
                    startActivity(Intent(this, HelpGuideActivity::class.java))
                    true
                }
                else -> false
            }
        }
    }

    private fun promptAccessibilityIfNeeded() {
        if (!isAccessibilityServiceEnabled()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.accessibility_prompt_title)
                .setMessage(R.string.accessibility_prompt_message)
                .setPositiveButton(R.string.open_accessibility_settings) { _, _ ->
                    app.container.appLockManager.suppressNextBackgroundLock()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton(R.string.later, null)
                .show()
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices =
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any { it.id.contains(packageName) }
    }

    private fun selectedSimSlot(): Int = if (binding.sim1Radio.isChecked) 1 else 0

    private fun selectedSimLabel(simSlot: Int): String {
        return SimSlotHelper.resolveSimLabel(this, simSlot)
    }

    private fun validateAmount(): Long? {
        val raw = binding.amountEdit.text?.toString().orEmpty()
        val pesewas = InputValidator.parsePesewas(raw)
        if (pesewas == null) {
            binding.amountInputLayout.error = getString(R.string.error_amount_required)
            return null
        }
        return pesewas
    }

    private fun validateStandardPhone(): String? {
        val raw = binding.phoneEdit.text?.toString().orEmpty()
        val result = InputValidator.validateGhanaPhone(raw)
        if (!result.isValid) {
            binding.phoneInputLayout.error = getString(R.string.error_phone_invalid)
            return null
        }
        return result.normalizedForUssd
    }

    private fun validateMerchant(): String? {
        val raw = binding.phoneEdit.text?.toString().orEmpty()
        val result = InputValidator.validateMerchantNumber(raw)
        if (!result.isValid) {
            binding.phoneInputLayout.error = getString(R.string.error_merchant_invalid)
            return null
        }
        return result.normalizedForUssd
    }

    private fun vibratePhone() {
        val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        vibrator.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun playWarningSound() {
        val toneGen = ToneGenerator(AudioManager.STREAM_ALARM, 100)
        toneGen.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 400)
    }

    private fun triggerLimitAlertFeedback() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        when (prefs.getString("alert_mode", "vibration")) {
            "vibration" -> runCatching { vibratePhone() }
            "sound" -> runCatching { playWarningSound() }
            "both" -> {
                runCatching { vibratePhone() }
                runCatching { playWarningSound() }
            }
        }
    }

    private fun checkLimitAndProceed(
        amountPesewas: Long,
        type: String,
        onProceed: () -> Unit
    ) {
        lifecycleScope.launch {
            app.ensureInitialized()
            val evaluation = app.container.limitRepository.evaluateTransactionLimit(
                businessId = activeBusinessId(),
                transactionType = type,
                amountPesewas = amountPesewas
            )
            when (evaluation) {
                is LimitRepository.LimitEvaluationResult.Allowed -> onProceed()
                is LimitRepository.LimitEvaluationResult.Warning -> {
                    val summary = LimitRepository.formatBreachSummary(evaluation.breaches)
                    triggerLimitAlertFeedback()
                    WappNotificationHelper.notifyLimitBreach(
                        context = this@MainActivity,
                        type = type,
                        isBlocked = false,
                        summary = summary
                    )
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.limit_exceeded_title)
                        .setMessage(
                            getString(
                                R.string.limit_warn_message,
                                type,
                                InputValidator.formatPesewas(amountPesewas),
                                summary
                            )
                        )
                        .setPositiveButton(R.string.yes) { _, _ -> onProceed() }
                        .setNegativeButton(R.string.no, null)
                        .show()
                }
                is LimitRepository.LimitEvaluationResult.Blocked -> {
                    val summary = LimitRepository.formatBreachSummary(evaluation.breaches)
                    triggerLimitAlertFeedback()
                    WappNotificationHelper.notifyLimitBreach(
                        context = this@MainActivity,
                        type = type,
                        isBlocked = true,
                        summary = summary
                    )
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.limit_blocked_title)
                        .setMessage(
                            getString(
                                R.string.limit_blocked_message,
                                type,
                                InputValidator.formatPesewas(amountPesewas),
                                summary
                            )
                        )
                        .setPositiveButton(R.string.action_ok, null)
                        .show()
                }
            }
        }
    }

    private fun checkDuplicateAndConfirm(
        type: String,
        number: String,
        amountPesewas: Long,
        simSlot: Int,
        dialCode: String,
        steps: List<Step>
    ) {
        if (UssdAccessibilityService.isSessionActive()) {
            Toast.makeText(this, getString(R.string.session_active_error), Toast.LENGTH_LONG).show()
            return
        }

        val showConfirm = {
            val formattedAmount = InputValidator.formatPesewas(amountPesewas)
            activeTransactionDialog = AlertDialog.Builder(this)
                .setTitle(R.string.confirm_transaction_title)
                .setMessage(
                    getString(
                        R.string.confirm_transaction_message,
                        type,
                        number.ifBlank { "-" },
                        formattedAmount,
                        selectedSimLabel(simSlot),
                        dialCode
                    )
                )
                .setPositiveButton(R.string.confirm_dial) { _, _ ->
                    executeTransaction(
                        type = type,
                        number = number,
                        amountPesewas = amountPesewas,
                        simSlot = simSlot,
                        dialCode = dialCode,
                        steps = steps
                    )
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        lifecycleScope.launch {
            app.ensureInitialized()
            when (val risk = app.container.transactionRepository.assessDoubleTransferRisk(
                type = type,
                number = number,
                amountPesewas = amountPesewas,
                businessId = activeBusinessId()
            )) {
                is TransactionRepository.DoubleTransferAssessment.BlockedUnresolved -> {
                    val existing = risk.existing
                    activeTransactionDialog = AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.double_transfer_blocked_title)
                        .setMessage(
                            getString(
                                R.string.double_transfer_blocked_message,
                                existing.type,
                                InputValidator.formatPesewas(existing.amountPesewas),
                                existing.phone.ifBlank { "-" },
                                formatShortTime(existing.timestampMillis),
                                existing.status.name
                            )
                        )
                        .setPositiveButton(R.string.btn_open_receipt_verify) { _, _ ->
                            openReceiptForTransaction(existing.id)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }

                is TransactionRepository.DoubleTransferAssessment.WarnAlreadySucceeded -> {
                    val existing = risk.existing
                    val ref = ReceiptGenerator.extractNetworkReference(existing.responseText, existing.reference)
                    val refSuffix = if (ref.isNotBlank()) " (Ref: $ref)" else ""
                    activeTransactionDialog = AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.double_transfer_success_title)
                        .setMessage(
                            getString(
                                R.string.double_transfer_success_message,
                                existing.type,
                                InputValidator.formatPesewas(existing.amountPesewas),
                                existing.phone.ifBlank { "-" },
                                formatShortTime(existing.timestampMillis),
                                refSuffix
                            )
                        )
                        .setPositiveButton(R.string.btn_send_again_anyway) { _, _ -> showConfirm() }
                        .setNeutralButton(R.string.btn_open_receipt_verify) { _, _ ->
                            openReceiptForTransaction(existing.id)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }

                TransactionRepository.DoubleTransferAssessment.Clear -> {
                    showConfirm()
                }
            }
        }
    }

    private fun executeTransaction(
        type: String,
        number: String,
        amountPesewas: Long,
        simSlot: Int,
        dialCode: String,
        steps: List<Step>
    ) {
        if (!hasCallPermission()) {
            Toast.makeText(this, getString(R.string.call_permission_required), Toast.LENGTH_SHORT).show()
            app.container.appLockManager.suppressNextBackgroundLock()
            permissionsLauncher.launch(arrayOf(Manifest.permission.CALL_PHONE))
            return
        }
        if (UssdAccessibilityService.isSessionActive()) {
            Toast.makeText(this, getString(R.string.session_active_error), Toast.LENGTH_LONG).show()
            return
        }

        val formattedAmount = InputValidator.formatPesewas(amountPesewas)
        val description = when (type) {
            "Cash In" -> "Cash In to $number @ GHS $formattedAmount"
            "Cash Out" -> "Cash Out from $number @ GHS $formattedAmount"
            "Airtime" -> "Airtime top-up for $number @ GHS $formattedAmount"
            "Pay Merchant" -> "Paid Merchant $number @ GHS $formattedAmount"
            else -> "$type with $number @ GHS $formattedAmount"
        }

        val session = app.container.sessionPrefs.getCachedSession()
        val networkLabel = SimSlotHelper.resolveNetworkLabel(this, simSlot)

        lifecycleScope.launch {
            app.ensureInitialized()
            val txRepo = app.container.transactionRepository

            // Product Rule 4: Save locally as PENDING in Room BEFORE dialling
            val pendingRecord = txRepo.savePendingTransaction(
                type = type,
                number = number,
                amountPesewas = amountPesewas,
                simSlot = simSlot,
                description = description,
                businessId = session?.businessId ?: "local",
                operatorUid = session?.uid ?: "local",
                network = networkLabel
            )

            val started = UssdAccessibilityService.startSequence(
                newSequence = steps,
                transactionId = pendingRecord.id,
                dialCode = dialCode,
                transactionType = type,
                recipientNumber = number,
                amountPesewas = amountPesewas,
                onStepAudit = null,
                onFinished = { txId, finalStatus, finalResponse ->
                    if (txId != null) {
                        lifecycleScope.launch {
                            txRepo.updateTransactionStatus(txId, finalStatus, finalResponse)
                            WappNotificationHelper.notifyTransactionOutcome(
                                context = applicationContext,
                                transactionId = txId,
                                type = type,
                                amountPesewas = amountPesewas,
                                number = number,
                                status = finalStatus
                            )
                        }
                    }
                    runOnUiThread {
                        app.container.appLockManager.onUssdSessionFinished()
                    }
                }
            )
            if (!started) {
                Toast.makeText(this@MainActivity, getString(R.string.session_active_error), Toast.LENGTH_SHORT).show()
                return@launch
            }

            txRepo.updateTransactionStatus(pendingRecord.id, TransactionStatus.PROCESSING)

            val dialIntent = SimSlotHelper.buildCallIntent(this@MainActivity, dialCode, simSlot)
            try {
                startActivity(dialIntent)
            } catch (e: SecurityException) {
                UssdAccessibilityService.cancelSession("Call permission denied")
                txRepo.updateTransactionStatus(
                    pendingRecord.id,
                    TransactionStatus.FAILED,
                    "Call permission denied"
                )
                Toast.makeText(this@MainActivity, getString(R.string.call_permission_denied), Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                UssdAccessibilityService.cancelSession("Dial failed: ${e.message}")
                txRepo.updateTransactionStatus(
                    pendingRecord.id,
                    TransactionStatus.FAILED,
                    e.message ?: "Dial error"
                )
                Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun launchDefaultTransaction(
        type: String,
        amountPesewas: Long,
        number: String,
        fallbackSteps: List<Step>
    ) {
        val sim = selectedSimSlot()
        val ussdAmount = InputValidator.formatForUssdInput(amountPesewas)
        lifecycleScope.launch {
            app.ensureInitialized()
            val (dialCode, steps) = app.container.workflowRepository.resolveDefaultTransactionSteps(
                transactionType = type,
                amount = ussdAmount,
                number = number,
                fallbackSteps = fallbackSteps
            )
            checkLimitAndProceed(amountPesewas, type) {
                checkDuplicateAndConfirm(type, number, amountPesewas, sim, dialCode, steps)
            }
        }
    }

    private fun handleCashIn() {
        val amountPesewas = validateAmount() ?: return
        val phone = validateStandardPhone() ?: return
        recordInputtedNumberIfValid(phone, "Cash In")
        val ussdAmount = InputValidator.formatForUssdInput(amountPesewas)
        launchDefaultTransaction("Cash In", amountPesewas, phone, ussdViewModel.getCashInSteps(ussdAmount, phone))
    }

    private fun handleCashOut() {
        val amountPesewas = validateAmount() ?: return
        val phone = validateStandardPhone() ?: return
        recordInputtedNumberIfValid(phone, "Cash Out")
        val ussdAmount = InputValidator.formatForUssdInput(amountPesewas)
        launchDefaultTransaction("Cash Out", amountPesewas, phone, ussdViewModel.getCashOutSteps(ussdAmount, phone))
    }

    private fun handleAirtime() {
        val amountPesewas = validateAmount() ?: return
        val phone = validateStandardPhone() ?: return
        recordInputtedNumberIfValid(phone, "Airtime")
        val ussdAmount = InputValidator.formatForUssdInput(amountPesewas)
        launchDefaultTransaction("Airtime", amountPesewas, phone, ussdViewModel.getAirtimeSteps(ussdAmount, phone))
    }

    private fun handlePayMerchant() {
        val amountPesewas = validateAmount() ?: return
        val merchant = validateMerchant() ?: return
        recordInputtedNumberIfValid(merchant, "Pay Merchant")
        val ussdAmount = InputValidator.formatForUssdInput(amountPesewas)
        launchDefaultTransaction("Pay Merchant", amountPesewas, merchant, ussdViewModel.getPayMerchantSteps(ussdAmount, merchant))
    }

    private fun handleCustomUssd() {
        lifecycleScope.launch {
            app.ensureInitialized()
            val customs = app.container.workflowRepository.getCustomWorkflowsOnce()
            if (customs.isEmpty()) {
                val session = app.container.sessionPrefs.getCachedSession()
                if (session == null || session.permissions.canEditCustomUssd) {
                    Toast.makeText(this@MainActivity, getString(R.string.no_custom_ussd_saved), Toast.LENGTH_SHORT).show()
                    startActivity(Intent(this@MainActivity, CustomUssdActivity::class.java))
                } else {
                    Toast.makeText(this@MainActivity, getString(R.string.custom_ussd_no_edit_permission), Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            val session = app.container.sessionPrefs.getCachedSession()
            val canManage = session == null || session.permissions.canEditCustomUssd

            CustomUssdPickerDialog.show(
                context = this@MainActivity,
                workflows = customs,
                canManageCustomUssd = canManage,
                onSelect = { selected -> runSelectedCustomUssd(selected) },
                onManage = {
                    if (canPerformAction { it.permissions.canEditCustomUssd }) {
                        startActivity(Intent(this@MainActivity, CustomUssdActivity::class.java))
                    }
                }
            )
        }
    }

    private fun runSelectedCustomUssd(selected: CustomUssd) {
        val rawSteps = selected.effectiveStepsString()
        val needsPhone = rawSteps.contains("<phoneNumber>", ignoreCase = true) ||
            rawSteps.contains("<phone number>", ignoreCase = true)
        val needsAmount = rawSteps.contains("<amount>", ignoreCase = true)

        val amountPesewas = if (needsAmount) {
            validateAmount() ?: run {
                binding.amountEdit.requestFocus()
                return
            }
        } else {
            InputValidator.parsePesewas(binding.amountEdit.text?.toString().orEmpty()) ?: 0L
        }

        val phone = if (needsPhone) {
            validateStandardPhone() ?: run {
                binding.phoneEdit.requestFocus()
                return
            }
        } else {
            binding.phoneEdit.text?.toString()?.trim().orEmpty()
        }

        val ussdAmount = if (amountPesewas > 0) {
            InputValidator.formatForUssdInput(amountPesewas)
        } else {
            ""
        }

        when (val parsed = UssdStepsParser.resolveForExecution(
            selected.effectiveUssdCode(),
            rawSteps,
            phone,
            ussdAmount
        )) {
            is UssdStepsParser.ParseResult.Error -> {
                Toast.makeText(this@MainActivity, parsed.message, Toast.LENGTH_LONG).show()
            }
            is UssdStepsParser.ParseResult.Success -> {
                recordInputtedNumberIfValid(phone, selected.name)
                val sim = selected.sim
                checkLimitAndProceed(amountPesewas, "Custom") {
                    checkDuplicateAndConfirm(
                        type = selected.name,
                        number = phone,
                        amountPesewas = amountPesewas,
                        simSlot = sim,
                        dialCode = parsed.ussdCode,
                        steps = parsed.steps
                    )
                }
            }
        }
    }
}
