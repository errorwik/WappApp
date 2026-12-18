package com.example.wapp

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.wapp.data.local.entity.ContactEntity
import com.example.wapp.data.repository.ContactRepository
import com.example.wapp.databinding.ActivityContactsBinding
import com.example.wapp.databinding.DialogContactFormBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ContactsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PICKER_MODE = "extra_picker_mode"
        const val EXTRA_PREFILL_PHONE = "extra_prefill_phone"
        const val EXTRA_SELECTED_PHONE = "extra_selected_phone"
        const val EXTRA_SELECTED_NAME = "extra_selected_name"
    }

    private lateinit var binding: ActivityContactsBinding
    private lateinit var app: WappApplication
    private lateinit var adapter: ContactsAdapter
    private var allContacts: List<ContactEntity> = emptyList()
    private var pickerMode: Boolean = false
    private var filterJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityContactsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication
        pickerMode = intent.getBooleanExtra(EXTRA_PICKER_MODE, false)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }

        adapter = ContactsAdapter(
            onUse = { contact -> returnContactSelection(contact) },
            onEdit = { contact -> showContactDialog(existing = contact) },
            onDelete = { contact -> confirmDeleteContact(contact) }
        )

        binding.contactsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.contactsRecyclerView.setHasFixedSize(true)
        binding.contactsRecyclerView.adapter = adapter

        binding.addContactButton.setOnClickListener {
            showContactDialog(existing = null)
        }

        SearchViewHelper.enableFullBoxClick(binding.searchView)
        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                applyFilter(query.orEmpty())
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                applyFilter(newText.orEmpty())
                return true
            }
        })

        observeContacts()

        val prefillPhone = intent.getStringExtra(EXTRA_PREFILL_PHONE)?.trim().orEmpty()
        if (prefillPhone.isNotEmpty()) {
            showContactDialog(existing = null, prefillPhone = prefillPhone)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun activeBusinessId(): String {
        return app.container.sessionPrefs.getCachedSession()?.businessId ?: "local"
    }

    private fun observeContacts() {
        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.contactRepository.observeContacts(activeBusinessId()).collect { items ->
                    allContacts = items
                    applyFilter(binding.searchView.query?.toString().orEmpty())
                }
            }
        }
    }

    private fun applyFilter(query: String) {
        val snapshot = allContacts
        filterJob?.cancel()
        if (snapshot.size <= 150) {
            val filtered = app.container.contactRepository.filterContacts(snapshot, query)
            renderFilteredContacts(filtered, oldSnapshot = null, precomputedDiff = null)
            return
        }
        val previousDisplayed = adapter.currentItems()
        filterJob = lifecycleScope.launch {
            val (filtered, diff) = withContext(Dispatchers.Default) {
                val list = app.container.contactRepository.filterContacts(snapshot, query)
                list to DiffUtil.calculateDiff(ContactDiffCallback(previousDisplayed, list), false)
            }
            renderFilteredContacts(filtered, oldSnapshot = previousDisplayed, precomputedDiff = diff)
        }
    }

    private fun renderFilteredContacts(
        filtered: List<ContactEntity>,
        oldSnapshot: List<ContactEntity>?,
        precomputedDiff: DiffUtil.DiffResult?
    ) {
        adapter.submitItems(filtered, oldSnapshot, precomputedDiff)
        binding.emptyStateLayout.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.contactsRecyclerView.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun returnContactSelection(contact: ContactEntity) {
        if (pickerMode) {
            setResult(
                Activity.RESULT_OK,
                Intent().apply {
                    putExtra(EXTRA_SELECTED_PHONE, contact.phone)
                    putExtra(EXTRA_SELECTED_NAME, contact.name)
                }
            )
            finish()
        } else {
            val mainIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_SELECTED_PHONE, contact.phone)
                putExtra(EXTRA_SELECTED_NAME, contact.name)
            }
            startActivity(mainIntent)
            finish()
        }
    }

    private fun showContactDialog(existing: ContactEntity?, prefillPhone: String = "") {
        val dialogBinding = DialogContactFormBinding.inflate(layoutInflater)
        if (existing != null) {
            dialogBinding.contactNameEdit.setText(existing.name)
            dialogBinding.contactPhoneEdit.setText(existing.phone)
            dialogBinding.contactDescriptionEdit.setText(existing.description)
        } else if (prefillPhone.isNotBlank()) {
            dialogBinding.contactPhoneEdit.setText(prefillPhone)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) R.string.btn_add_contact else R.string.btn_edit_contact)
            .setView(dialogBinding.root)
            .setPositiveButton(if (existing == null) R.string.btn_save_contact else R.string.btn_update_contact, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialogBinding.contactNameLayout.error = null
                dialogBinding.contactPhoneLayout.error = null

                val name = dialogBinding.contactNameEdit.text?.toString().orEmpty()
                val phone = dialogBinding.contactPhoneEdit.text?.toString().orEmpty()
                val description = dialogBinding.contactDescriptionEdit.text?.toString().orEmpty()

                lifecycleScope.launch {
                    val result = app.container.contactRepository.saveContact(
                        businessId = activeBusinessId(),
                        name = name,
                        rawPhone = phone,
                        description = description,
                        existingId = existing?.id
                    )
                    when (result) {
                        is ContactRepository.SaveResult.Success -> {
                            Toast.makeText(
                                this@ContactsActivity,
                                getString(R.string.contact_saved),
                                Toast.LENGTH_SHORT
                            ).show()
                            dialog.dismiss()
                        }
                        is ContactRepository.SaveResult.ValidationError -> {
                            when (result.reason) {
                                ContactRepository.ValidationFailure.INVALID_NAME -> {
                                    dialogBinding.contactNameLayout.error = getString(R.string.error_contact_name)
                                }
                                ContactRepository.ValidationFailure.INVALID_PHONE -> {
                                    dialogBinding.contactPhoneLayout.error = getString(R.string.error_contact_phone)
                                }
                            }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDeleteContact(contact: ContactEntity) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_contact_title)
            .setMessage(getString(R.string.delete_contact_message, contact.name))
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                lifecycleScope.launch {
                    app.container.contactRepository.deleteContact(contact.id)
                    Toast.makeText(this@ContactsActivity, getString(R.string.contact_deleted), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private class ContactDiffCallback(
        private val oldList: List<ContactEntity>,
        private val newList: List<ContactEntity>
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldList.size
        override fun getNewListSize(): Int = newList.size
        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
            return oldList[oldItemPosition].id == newList[newItemPosition].id
        }
        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
            return oldList[oldItemPosition] == newList[newItemPosition]
        }
    }

    private class ContactsAdapter(
        private val onUse: (ContactEntity) -> Unit,
        private val onEdit: (ContactEntity) -> Unit,
        private val onDelete: (ContactEntity) -> Unit
    ) : RecyclerView.Adapter<ContactsAdapter.ContactViewHolder>() {

        private var items: List<ContactEntity> = emptyList()

        fun currentItems(): List<ContactEntity> = items

        fun submitItems(
            newItems: List<ContactEntity>,
            oldSnapshot: List<ContactEntity>?,
            precomputedDiff: DiffUtil.DiffResult?
        ) {
            val diff = if (precomputedDiff != null && oldSnapshot === items) {
                precomputedDiff
            } else {
                DiffUtil.calculateDiff(ContactDiffCallback(items, newItems), false)
            }
            items = newItems
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ContactViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_contact, parent, false)
            return ContactViewHolder(view)
        }

        override fun onBindViewHolder(holder: ContactViewHolder, position: Int) {
            val item = items[position]
            holder.name.text = item.name
            holder.phone.text = item.phone
            if (item.description.isNotBlank()) {
                holder.description.text = item.description
                holder.description.visibility = View.VISIBLE
            } else {
                holder.description.visibility = View.GONE
            }

            holder.itemView.setOnClickListener { onUse(item) }
            holder.useButton.setOnClickListener { onUse(item) }
            holder.editButton.setOnClickListener { onEdit(item) }
            holder.deleteButton.setOnClickListener { onDelete(item) }
        }

        class ContactViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.contact_name)
            val phone: TextView = view.findViewById(R.id.contact_phone)
            val description: TextView = view.findViewById(R.id.contact_description)
            val useButton: Button = view.findViewById(R.id.contact_use_button)
            val editButton: Button = view.findViewById(R.id.contact_edit_button)
            val deleteButton: Button = view.findViewById(R.id.contact_delete_button)
        }
    }
}
