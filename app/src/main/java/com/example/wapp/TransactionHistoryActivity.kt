package com.example.wapp

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.wapp.data.remote.BusinessRole
import com.example.wapp.data.repository.TransactionRepository.DateRangeFilter
import com.example.wapp.data.repository.TransactionRepository.StatusFilter
import com.example.wapp.data.repository.TransactionRepository.Companion.computeSummary
import com.example.wapp.data.repository.TransactionRepository.Companion.filterTransactions
import com.example.wapp.databinding.ActivityTransactionHistoryBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TransactionHistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTransactionHistoryBinding
    private lateinit var app: WappApplication
    private val adapter = TransactionAdapter { record ->
        val intent = Intent(this, TransactionDetailActivity::class.java).apply {
            putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID, record.id)
        }
        startActivity(intent)
    }

    private var allTransactions: List<TransactionRecord> = emptyList()
    private var currentFilteredTransactions: List<TransactionRecord> = emptyList()
    private var currentStatusFilter = StatusFilter.ALL
    private var currentDateFilter = DateRangeFilter.ALL_TIME
    private var filterJob: Job? = null

    private val exportCsvLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val records = currentFilteredTransactions
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ReportExportGenerator.writeCsvToUri(this@TransactionHistoryActivity, uri, records)
            }
            result.onSuccess { count ->
                Toast.makeText(
                    this@TransactionHistoryActivity,
                    getString(R.string.export_csv_saved, count),
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@TransactionHistoryActivity,
                    getString(R.string.export_error, err.localizedMessage ?: "CSV write error"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        com.example.wapp.security.DisplaySecurityHelper.applySensitiveWindowFlagIfPhysicalDevice(window)
        super.onCreate(savedInstanceState)
        binding = ActivityTransactionHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        app = application as WappApplication

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.topAppBar.setNavigationOnClickListener { finish() }
        com.example.wapp.ui.ToolbarMenuHelper.styleToolbarMenu(this, binding.topAppBar)
        updateMenuVisibilityForRole()
        binding.topAppBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_export_csv -> {
                    app.container.appLockManager.suppressNextBackgroundLock()
                    exportCsvLauncher.launch("wapp_filtered_history_${System.currentTimeMillis()}.csv")
                    true
                }
                R.id.action_open_reports -> {
                    startActivity(Intent(this, ReportsActivity::class.java))
                    true
                }
                R.id.action_clear_history -> {
                    val session = app.container.sessionPrefs.getCachedSession()
                    if (session != null && session.role != BusinessRole.ADMIN) {
                        Toast.makeText(
                            this,
                            getString(R.string.clear_history_admin_only),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        confirmClearHistory()
                    }
                    true
                }
                else -> false
            }
        }

        binding.transactionRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.transactionRecyclerView.setHasFixedSize(true)
        binding.transactionRecyclerView.adapter = adapter

        setupFilters()
        observeTransactions()
    }

    override fun onResume() {
        super.onResume()
        updateMenuVisibilityForRole()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        app.container.appLockManager.recordUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    private fun updateMenuVisibilityForRole() {
        val session = app.container.sessionPrefs.getCachedSession()
        val isAdmin = session == null || session.role == BusinessRole.ADMIN
        binding.topAppBar.menu.findItem(R.id.action_clear_history)?.isVisible = isAdmin
    }

    private fun setupFilters() {
        SearchViewHelper.enableFullBoxClick(binding.searchView)
        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                applyFilters()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                applyFilters()
                return true
            }
        })

        binding.statusFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.chipStatusAll
            currentStatusFilter = when (checkedId) {
                R.id.chipStatusSuccess -> StatusFilter.SUCCESS
                R.id.chipStatusFailed -> StatusFilter.FAILED
                R.id.chipStatusPending -> StatusFilter.PENDING_OR_UNKNOWN
                else -> StatusFilter.ALL
            }
            applyFilters()
        }

        binding.dateFilterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.chipDateAll
            currentDateFilter = when (checkedId) {
                R.id.chipDateToday -> DateRangeFilter.TODAY
                R.id.chipDate7d -> DateRangeFilter.LAST_7_DAYS
                R.id.chipDate30d -> DateRangeFilter.LAST_30_DAYS
                else -> DateRangeFilter.ALL_TIME
            }
            applyFilters()
        }
    }

    private fun observeTransactions() {
        lifecycleScope.launch {
            app.ensureInitialized()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.container.transactionRepository.observeTransactions().collect { records ->
                    allTransactions = records
                    applyFilters()
                }
            }
        }
    }

    private fun applyFilters() {
        val snapshot = allTransactions
        val query = binding.searchView.query?.toString().orEmpty()
        val statusFilter = currentStatusFilter
        val dateFilter = currentDateFilter

        filterJob?.cancel()
        if (snapshot.size <= 150) {
            val filtered = filterTransactions(
                records = snapshot,
                query = query,
                statusFilter = statusFilter,
                dateFilter = dateFilter
            )
            val summary = computeSummary(filtered)
            renderFilteredState(filtered, summary, precomputedDiff = null, oldSnapshot = null)
            return
        }

        val previousDisplayed = adapter.currentItems()
        filterJob = lifecycleScope.launch {
            val triple = withContext(Dispatchers.Default) {
                val list = filterTransactions(
                    records = snapshot,
                    query = query,
                    statusFilter = statusFilter,
                    dateFilter = dateFilter
                )
                val diff = DiffUtil.calculateDiff(TransactionDiffCallback(previousDisplayed, list), false)
                Triple(list, computeSummary(list), diff)
            }
            renderFilteredState(
                filtered = triple.first,
                summary = triple.second,
                precomputedDiff = triple.third,
                oldSnapshot = previousDisplayed
            )
        }
    }

    private fun renderFilteredState(
        filtered: List<TransactionRecord>,
        summary: com.example.wapp.data.repository.TransactionRepository.TransactionSummary,
        precomputedDiff: DiffUtil.DiffResult?,
        oldSnapshot: List<TransactionRecord>?
    ) {
        currentFilteredTransactions = filtered
        binding.historySummaryText.text = getString(
            R.string.history_summary_format,
            summary.totalCount,
            InputValidator.formatPesewas(summary.totalSuccessPesewas)
        )

        adapter.submitItems(filtered, oldSnapshot, precomputedDiff)
        binding.emptyStateLayout.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.transactionRecyclerView.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_history_title)
            .setMessage(R.string.clear_history_message)
            .setPositiveButton(R.string.yes) { _, _ ->
                lifecycleScope.launch {
                    app.container.transactionRepository.clearAll()
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private class TransactionDiffCallback(
        private val oldList: List<TransactionRecord>,
        private val newList: List<TransactionRecord>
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

    private class TransactionAdapter(
        private val onItemClick: (TransactionRecord) -> Unit
    ) : RecyclerView.Adapter<TransactionAdapter.TxViewHolder>() {

        private var items: List<TransactionRecord> = emptyList()
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

        fun currentItems(): List<TransactionRecord> = items

        fun submitItems(
            newItems: List<TransactionRecord>,
            oldSnapshot: List<TransactionRecord>?,
            precomputedDiff: DiffUtil.DiffResult?
        ) {
            val diff = if (precomputedDiff != null && oldSnapshot === items) {
                precomputedDiff
            } else {
                DiffUtil.calculateDiff(TransactionDiffCallback(items, newItems), false)
            }
            items = newItems
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TxViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_transaction, parent, false)
            return TxViewHolder(view)
        }

        override fun onBindViewHolder(holder: TxViewHolder, position: Int) {
            val item = items[position]
            holder.description.text = InputValidator.cleanLegacyDescription(
                type = item.type,
                number = item.phone,
                amountPesewas = item.amountPesewas,
                rawDescription = item.description
            )
            holder.status.text = item.status.name
            holder.timestamp.text = "${dateFormat.format(Date(item.timestampMillis))} · SIM ${item.simSlot + 1}"

            val ctx = holder.itemView.context
            val (statusColor, statusBgColor) = when (item.status) {
                TransactionStatus.SUCCESS -> R.color.wapp_status_success to R.color.wapp_status_success_bg
                TransactionStatus.FAILED, TransactionStatus.CANCELLED -> R.color.wapp_status_failed to R.color.wapp_status_failed_bg
                TransactionStatus.PENDING, TransactionStatus.PROCESSING -> R.color.wapp_status_pending to R.color.wapp_status_pending_bg
                TransactionStatus.UNKNOWN -> R.color.wapp_status_unknown to R.color.wapp_status_unknown_bg
            }
            holder.status.setTextColor(ContextCompat.getColor(ctx, statusColor))
            holder.status.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(ctx, statusBgColor)
            )

            if (item.responseText.isNotBlank()) {
                holder.response.text = item.responseText
                holder.response.visibility = View.VISIBLE
            } else {
                holder.response.visibility = View.GONE
            }

            holder.itemView.setOnClickListener { onItemClick(item) }
        }

        class TxViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val description: TextView = view.findViewById(R.id.tx_description)
            val status: TextView = view.findViewById(R.id.tx_status)
            val timestamp: TextView = view.findViewById(R.id.tx_timestamp)
            val response: TextView = view.findViewById(R.id.tx_response)
        }
    }
}
