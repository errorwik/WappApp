package com.example.wapp

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.wapp.data.local.entity.WorkflowEntity
import com.example.wapp.databinding.ActivityCustomUssdBinding
import com.example.wapp.security.DisplaySecurityHelper
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class CustomUssdActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCustomUssdBinding
    private lateinit var app: WappApplication
    private var editingId: String? = null
    private var editingSystemDefault: Boolean = false
    private var isSyncingSteps = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityCustomUssdBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }
        binding.saveButton.setOnClickListener { saveCustomUssd() }
        binding.dryRunButton.setOnClickListener { runDryRunTest() }
        binding.cancelEditButton.setOnClickListener { clearForm() }
        binding.resetDefaultFlowBtn.setOnClickListener { confirmResetDefaultFlow() }

        binding.phoneNumberBtn.setOnClickListener { insertPlaceholder("<phoneNumber>") }
        binding.amountBtn.setOnClickListener { insertPlaceholder("<amount>") }
        binding.referenceBtn.setOnClickListener { insertPlaceholder("<reference>") }
        binding.pinBtn.setOnClickListener { insertPlaceholder("<pin>") }

        binding.addAutoStepBtn.setOnClickListener { showStepDialog(editIndex = null, defaultValue = "") }
        binding.addManualStepBtn.setOnClickListener { appendToken("<manual>") }

        binding.stepsEdit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (!isSyncingSteps) {
                    renderVisualStepsFromText(s?.toString().orEmpty())
                }
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        observeSavedWorkflows()
        observeDefaultWorkflows()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    internal fun insertPlaceholder(text: String) {
        val edit = binding.stepsEdit
        val rawStart = edit.selectionStart.coerceAtLeast(0)
        val rawEnd = edit.selectionEnd.coerceAtLeast(0)
        val start = minOf(rawStart, rawEnd)
        val end = maxOf(rawStart, rawEnd)
        edit.text?.replace(start, end, text)
    }

    private fun currentTokens(): MutableList<String> {
        return binding.stepsEdit.text?.toString()
            .orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
    }

    private fun writeTokensToStepsEdit(tokens: List<String>) {
        val joined = tokens.joinToString(", ")
        isSyncingSteps = true
        binding.stepsEdit.setText(joined)
        binding.stepsEdit.setSelection(joined.length)
        isSyncingSteps = false
        renderVisualStepsFromText(joined)
    }

    private fun appendToken(token: String) {
        val tokens = currentTokens()
        tokens.add(token.trim())
        writeTokensToStepsEdit(tokens)
    }

    private fun renderVisualStepsFromText(rawSteps: String) {
        binding.visualStepsContainer.removeAllViews()
        val tokens = rawSteps.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        tokens.forEachIndexed { index, token ->
            val row = layoutInflater.inflate(
                R.layout.item_visual_step,
                binding.visualStepsContainer,
                false
            )
            val badge = row.findViewById<TextView>(R.id.visual_step_badge)
            val valueView = row.findViewById<TextView>(R.id.visual_step_value)
            val upBtn = row.findViewById<MaterialButton>(R.id.visual_step_up_btn)
            val downBtn = row.findViewById<MaterialButton>(R.id.visual_step_down_btn)
            val deleteBtn = row.findViewById<MaterialButton>(R.id.visual_step_delete_btn)

            val stepKind = when {
                token.equals("<pin>", ignoreCase = true) -> StepType.PIN.name
                token.equals("<reference>", ignoreCase = true) -> StepType.REFERENCE.name
                token.equals("<manual>", ignoreCase = true) -> StepType.MANUAL.name
                else -> StepType.AUTO.name
            }

            badge.text = "Step ${index + 1} · $stepKind"
            valueView.text = token

            row.setOnClickListener { showStepDialog(editIndex = index, defaultValue = token) }

            upBtn.isEnabled = index > 0
            upBtn.setOnClickListener {
                val list = currentTokens()
                if (index in 1 until list.size) {
                    val tmp = list[index - 1]
                    list[index - 1] = list[index]
                    list[index] = tmp
                    writeTokensToStepsEdit(list)
                }
            }

            downBtn.isEnabled = index < tokens.size - 1
            downBtn.setOnClickListener {
                val list = currentTokens()
                if (index in 0 until list.size - 1) {
                    val tmp = list[index + 1]
                    list[index + 1] = list[index]
                    list[index] = tmp
                    writeTokensToStepsEdit(list)
                }
            }

            deleteBtn.setOnClickListener {
                val list = currentTokens()
                if (index in list.indices) {
                    list.removeAt(index)
                    writeTokensToStepsEdit(list)
                }
            }

            binding.visualStepsContainer.addView(row)
        }
    }

    private fun showStepDialog(editIndex: Int?, defaultValue: String) {
        val input = EditText(this).apply {
            setText(defaultValue)
            hint = getString(R.string.label_step_value)
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle(if (editIndex == null) R.string.add_step_dialog_title else R.string.edit_step_dialog_title)
            .setView(input)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val value = input.text?.toString()?.trim().orEmpty()
                if (value.isNotEmpty()) {
                    val list = currentTokens()
                    if (editIndex == null) {
                        list.add(value)
                    } else if (editIndex in list.indices) {
                        list[editIndex] = value
                    }
                    writeTokensToStepsEdit(list)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun observeSavedWorkflows() {
        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.workflowRepository.observeCustomWorkflows().collect { customs ->
                    renderSavedWorkflows(customs)
                }
            }
        }
    }

    private fun observeDefaultWorkflows() {
        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.workflowRepository.observeDefaultWorkflows().collect { defaults ->
                    renderDefaultWorkflows(defaults)
                }
            }
        }
    }

    private fun renderSavedWorkflows(customs: List<CustomUssd>) {
        binding.savedUssdList.removeAllViews()
        binding.emptyCustomText.visibility = if (customs.isEmpty()) View.VISIBLE else View.GONE

        for (item in customs) {
            val itemView = layoutInflater.inflate(
                R.layout.item_saved_ussd,
                binding.savedUssdList,
                false
            )

            val title = itemView.findViewById<TextView>(R.id.item_title)
            val steps = itemView.findViewById<TextView>(R.id.item_steps)
            val meta = itemView.findViewById<TextView>(R.id.item_meta)
            val deleteBtn = itemView.findViewById<MaterialButton>(R.id.delete_button)

            title.text = item.name
            steps.text = item.effectiveStepsString()
            meta.text = "Dial: ${item.effectiveUssdCode()} | SIM ${item.sim + 1} | ${
                if (item.isStepByStep) "Step-by-step" else "Single string"
            }"

            itemView.setOnClickListener {
                loadIntoEditor(
                    id = item.stableId(),
                    name = item.name,
                    ussdCode = item.effectiveUssdCode(),
                    stepsString = item.effectiveStepsString(),
                    simSlot = item.sim,
                    isStepByStep = item.isStepByStep,
                    isSystemDefault = false
                )
            }

            deleteBtn.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle(R.string.delete_ussd_title)
                    .setMessage(getString(R.string.delete_ussd_message, item.name))
                    .setPositiveButton(R.string.btn_delete) { _, _ ->
                        val targetId = item.stableId()
                        lifecycleScope.launch {
                            app.container.workflowRepository.deleteCustomWorkflow(targetId)
                            if (editingId == targetId) {
                                clearForm()
                            }
                            Toast.makeText(this@CustomUssdActivity, "Deleted", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }

            binding.savedUssdList.addView(itemView)
        }
    }

    private fun renderDefaultWorkflows(defaults: List<WorkflowEntity>) {
        binding.defaultFlowsList.removeAllViews()
        for (item in defaults) {
            val itemView = layoutInflater.inflate(
                R.layout.item_saved_ussd,
                binding.defaultFlowsList,
                false
            )
            val title = itemView.findViewById<TextView>(R.id.item_title)
            val steps = itemView.findViewById<TextView>(R.id.item_steps)
            val meta = itemView.findViewById<TextView>(R.id.item_meta)
            val actionBtn = itemView.findViewById<MaterialButton>(R.id.delete_button)

            title.text = "${item.name} (Default)"
            steps.text = item.stepsString
            meta.text = "Dial: ${item.ussdCode} | Version ${item.version}"

            actionBtn.setText(R.string.btn_edit)
            actionBtn.setOnClickListener {
                loadIntoEditor(
                    id = item.id,
                    name = item.name,
                    ussdCode = item.ussdCode,
                    stepsString = item.stepsString,
                    simSlot = item.simSlot,
                    isStepByStep = item.isStepByStep,
                    isSystemDefault = true
                )
            }
            itemView.setOnClickListener {
                loadIntoEditor(
                    id = item.id,
                    name = item.name,
                    ussdCode = item.ussdCode,
                    stepsString = item.stepsString,
                    simSlot = item.simSlot,
                    isStepByStep = item.isStepByStep,
                    isSystemDefault = true
                )
            }
            binding.defaultFlowsList.addView(itemView)
        }
    }

    private fun loadIntoEditor(
        id: String,
        name: String,
        ussdCode: String,
        stepsString: String,
        simSlot: Int,
        isStepByStep: Boolean,
        isSystemDefault: Boolean
    ) {
        binding.nameEdit.setText(name)
        binding.nameEdit.isEnabled = !isSystemDefault
        binding.ussdCodeEdit.setText(ussdCode)
        binding.stepsEdit.setText(stepsString)
        binding.simEdit.setText(simSlot.toString())
        binding.stepByStepCheck.isChecked = isStepByStep
        editingId = id
        editingSystemDefault = isSystemDefault
        binding.saveButton.setText(R.string.btn_update_ussd)
        binding.cancelEditButton.visibility = View.VISIBLE
        binding.resetDefaultFlowBtn.visibility = if (isSystemDefault) View.VISIBLE else View.GONE
        binding.nameInputLayout.error = null
        binding.ussdCodeInputLayout.error = null
        binding.stepsInputLayout.error = null
        Toast.makeText(this, "Loaded for editing", Toast.LENGTH_SHORT).show()
    }

    private fun confirmResetDefaultFlow() {
        val targetId = editingId ?: return
        if (!editingSystemDefault) return
        val name = binding.nameEdit.text?.toString().orEmpty()
        AlertDialog.Builder(this)
            .setTitle(R.string.reset_default_confirm_title)
            .setMessage(getString(R.string.reset_default_confirm_msg, name))
            .setPositiveButton(R.string.yes) { _, _ ->
                lifecycleScope.launch {
                    val restored = app.container.workflowRepository.resetSystemDefaultWorkflow(targetId)
                    if (restored != null) {
                        loadIntoEditor(
                            id = restored.id,
                            name = restored.name,
                            ussdCode = restored.ussdCode,
                            stepsString = restored.stepsString,
                            simSlot = restored.simSlot,
                            isStepByStep = restored.isStepByStep,
                            isSystemDefault = true
                        )
                        Toast.makeText(
                            this@CustomUssdActivity,
                            getString(R.string.default_flow_reset_done),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveCustomUssd() {
        binding.nameInputLayout.error = null
        binding.ussdCodeInputLayout.error = null
        binding.stepsInputLayout.error = null

        val name = binding.nameEdit.text?.toString()?.trim().orEmpty()
        val ussdCode = binding.ussdCodeEdit.text?.toString()?.trim().orEmpty().ifEmpty { "*171#" }
        val stepsString = binding.stepsEdit.text?.toString()?.trim().orEmpty()
        val sim = (binding.simEdit.text?.toString()?.toIntOrNull() ?: 0).coerceIn(0, 1)
        val isStepByStep = binding.stepByStepCheck.isChecked

        if (name.isEmpty()) {
            binding.nameInputLayout.error = "Enter a workflow name"
            return
        }

        when (val validation = UssdStepsParser.parse(ussdCode, stepsString)) {
            is UssdStepsParser.ParseResult.Error -> {
                if (validation.stepNumber == 0) {
                    binding.ussdCodeInputLayout.error = validation.message
                } else {
                    binding.stepsInputLayout.error = validation.message
                }
                return
            }
            is UssdStepsParser.ParseResult.Success -> {
                val wasEditing = editingId != null
                val targetId = editingId
                lifecycleScope.launch {
                    app.ensureInitialized()
                    app.container.workflowRepository.saveCustomWorkflow(
                        id = targetId,
                        name = name,
                        ussdCode = validation.ussdCode,
                        stepsString = stepsString,
                        sim = sim,
                        isStepByStep = isStepByStep
                    )
                    clearForm()
                    Toast.makeText(
                        this@CustomUssdActivity,
                        if (wasEditing) "USSD updated" else "Custom USSD saved",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun runDryRunTest() {
        binding.ussdCodeInputLayout.error = null
        binding.stepsInputLayout.error = null

        val ussdCode = binding.ussdCodeEdit.text?.toString()?.trim().orEmpty().ifEmpty { "*171#" }
        val stepsString = binding.stepsEdit.text?.toString()?.trim().orEmpty()
        val summary = UssdStepsParser.buildDryRunSummary(
            rawUssdCode = ussdCode,
            rawSteps = stepsString,
            samplePhone = getString(R.string.dry_run_sample_phone),
            sampleAmount = getString(R.string.dry_run_sample_amount)
        )

        AlertDialog.Builder(this)
            .setTitle(R.string.dry_run_title)
            .setMessage(summary)
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    private fun clearForm() {
        binding.nameEdit.isEnabled = true
        binding.nameEdit.text?.clear()
        binding.ussdCodeEdit.setText(R.string.hint_ussd_code)
        binding.stepsEdit.text?.clear()
        binding.simEdit.text?.clear()
        binding.stepByStepCheck.isChecked = false
        binding.nameInputLayout.error = null
        binding.ussdCodeInputLayout.error = null
        binding.stepsInputLayout.error = null
        editingId = null
        editingSystemDefault = false
        binding.saveButton.setText(R.string.btn_save_ussd)
        binding.cancelEditButton.visibility = View.GONE
        binding.resetDefaultFlowBtn.visibility = View.GONE
    }
}
