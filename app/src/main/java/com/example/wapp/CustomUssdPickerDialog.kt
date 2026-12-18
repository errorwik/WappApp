package com.example.wapp

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton

/**
 * Modern Material 3 bottom-sheet picker for running saved Custom USSD workflows from the home screen.
 */
object CustomUssdPickerDialog {

    fun show(
        context: Context,
        workflows: List<CustomUssd>,
        canManageCustomUssd: Boolean,
        onSelect: (CustomUssd) -> Unit,
        onManage: () -> Unit
    ): BottomSheetDialog {
        val dialog = BottomSheetDialog(context)
        val rootView = LayoutInflater.from(context).inflate(R.layout.dialog_custom_ussd_picker, null)
        dialog.setContentView(rootView)

        val subtitleView = rootView.findViewById<TextView>(R.id.custom_ussd_picker_subtitle)
        val manageBtn = rootView.findViewById<MaterialButton>(R.id.custom_ussd_picker_manage_btn)
        val searchBox = rootView.findViewById<View>(R.id.custom_ussd_picker_search_box)
        val searchEdit = rootView.findViewById<EditText>(R.id.custom_ussd_picker_search_edit)
        val searchClear = rootView.findViewById<ImageButton>(R.id.custom_ussd_picker_search_clear)
        val recycler = rootView.findViewById<RecyclerView>(R.id.custom_ussd_picker_recycler)
        val emptyView = rootView.findViewById<TextView>(R.id.custom_ussd_picker_empty)

        val baseBottomPadding = rootView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, baseBottomPadding + navBars.bottom)
            insets
        }

        subtitleView.text = if (workflows.size == 1) {
            context.getString(R.string.custom_ussd_picker_subtitle_one)
        } else {
            context.getString(R.string.custom_ussd_picker_subtitle_many, workflows.size)
        }

        manageBtn.visibility = if (canManageCustomUssd) View.VISIBLE else View.GONE
        manageBtn.setOnClickListener {
            dialog.dismiss()
            onManage()
        }

        val adapter = PickerAdapter(context) { selected ->
            dialog.dismiss()
            onSelect(selected)
        }
        recycler.layoutManager = LinearLayoutManager(context)
        recycler.adapter = adapter
        adapter.submitList(workflows)

        // Show search bar when there are 3 or more workflows, and allow tapping anywhere in the search pill
        if (workflows.size >= 3) {
            searchBox.visibility = View.VISIBLE
            searchBox.setOnClickListener {
                searchEdit.requestFocus()
                searchEdit.setSelection(searchEdit.text?.length ?: 0)
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(searchEdit, InputMethodManager.SHOW_IMPLICIT)
            }
            searchClear.setOnClickListener {
                searchEdit.text?.clear()
            }
            searchEdit.doAfterTextChanged { text ->
                val rawQuery = text?.toString().orEmpty()
                searchClear.visibility = if (rawQuery.isNotEmpty()) View.VISIBLE else View.GONE
                val needle = rawQuery.trim().lowercase()
                val filtered = if (needle.isEmpty()) {
                    workflows
                } else {
                    workflows.filter { item ->
                        item.name.lowercase().contains(needle) ||
                            item.effectiveUssdCode().lowercase().contains(needle) ||
                            item.effectiveStepsString().lowercase().contains(needle)
                    }
                }
                adapter.submitList(filtered)
                val hasItems = filtered.isNotEmpty()
                recycler.visibility = if (hasItems) View.VISIBLE else View.GONE
                emptyView.visibility = if (hasItems) View.GONE else View.VISIBLE
            }
        }

        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (bottomSheet != null) {
                bottomSheet.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                val behavior = BottomSheetBehavior.from(bottomSheet)
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
            }
        }

        dialog.show()
        return dialog
    }

    private class PickerAdapter(
        private val context: Context,
        private val onClick: (CustomUssd) -> Unit
    ) : RecyclerView.Adapter<PickerAdapter.PickerViewHolder>() {

        private var items: List<CustomUssd> = emptyList()

        fun submitList(newItems: List<CustomUssd>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_custom_ussd_picker, parent, false)
            return PickerViewHolder(view)
        }

        override fun onBindViewHolder(holder: PickerViewHolder, position: Int) {
            val item = items[position]
            val steps = item.effectiveStepsString()
            holder.name.text = item.name
            holder.steps.text = if (steps.isNotBlank()) {
                steps
            } else {
                context.getString(R.string.custom_ussd_direct_steps)
            }
            holder.codeBadge.text = item.effectiveUssdCode()
            holder.simBadge.text = "SIM ${item.sim + 1}"
            holder.modeBadge.text = context.getString(
                if (item.isStepByStep) R.string.custom_ussd_mode_step else R.string.custom_ussd_mode_direct
            )
            holder.itemView.setOnClickListener { onClick(item) }
        }

        class PickerViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.picker_ussd_name)
            val steps: TextView = view.findViewById(R.id.picker_ussd_steps)
            val codeBadge: TextView = view.findViewById(R.id.picker_ussd_code_badge)
            val simBadge: TextView = view.findViewById(R.id.picker_ussd_sim_badge)
            val modeBadge: TextView = view.findViewById(R.id.picker_ussd_mode_badge)
        }
    }
}
