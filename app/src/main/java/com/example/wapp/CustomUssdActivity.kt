package com.example.wapp

import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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
import com.example.wapp.databinding.ActivityCustomUssdBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class CustomUssdActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCustomUssdBinding
    private lateinit var app: WappApplication
    private var editingId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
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

        binding.phoneNumberBtn.setOnClickListener { insertPlaceholder("<phoneNumber>") }
        binding.amountBtn.setOnClickListener { insertPlaceholder("<amount>") }
        binding.referenceBtn.setOnClickListener { insertPlaceholder("<reference>") }
        binding.pinBtn.setOnClickListener { insertPlaceholder("<pin>") }

        observeSavedWorkflows()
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
                binding.nameEdit.setText(item.name)
                binding.ussdCodeEdit.setText(item.effectiveUssdCode())
                binding.stepsEdit.setText(item.effectiveStepsString())
                binding.simEdit.setText(item.sim.toString())
                binding.stepByStepCheck.isChecked = item.isStepByStep
                editingId = item.stableId()
                binding.saveButton.setText(R.string.btn_update_ussd)
                binding.cancelEditButton.visibility = View.VISIBLE
                binding.nameInputLayout.error = null
                binding.ussdCodeInputLayout.error = null
                binding.stepsInputLayout.error = null
                Toast.makeText(this, "Loaded for editing", Toast.LENGTH_SHORT).show()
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
        binding.nameEdit.text?.clear()
        binding.ussdCodeEdit.setText(R.string.hint_ussd_code)
        binding.stepsEdit.text?.clear()
        binding.simEdit.text?.clear()
        binding.stepByStepCheck.isChecked = false
        binding.nameInputLayout.error = null
        binding.ussdCodeInputLayout.error = null
        binding.stepsInputLayout.error = null
        editingId = null
        binding.saveButton.setText(R.string.btn_save_ussd)
        binding.cancelEditButton.visibility = View.GONE
    }
}
