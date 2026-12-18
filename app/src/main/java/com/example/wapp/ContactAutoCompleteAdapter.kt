package com.example.wapp

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.wapp.data.local.RecentNumberEntry
import com.example.wapp.data.local.entity.ContactEntity

data class PhoneSuggestionItem(
    val phone: String,
    val title: String,
    val subtitle: String,
    val isContact: Boolean,
    val lastUsedMillis: Long
)

/**
 * Autocomplete adapter combining saved Contacts and recently inputted phone/merchant numbers.
 * Displays up to 5 best matches (prioritizing prefix matches & recent usage) using a Google Pay-style row.
 */
class ContactAutoCompleteAdapter(
    context: Context
) : ArrayAdapter<PhoneSuggestionItem>(context, R.layout.item_phone_suggestion, mutableListOf()) {

    private var contacts: List<ContactEntity> = emptyList()
    private var recentNumbers: List<RecentNumberEntry> = emptyList()
    private var mergedSuggestions: List<PhoneSuggestionItem> = emptyList()
    private var filtered: List<PhoneSuggestionItem> = emptyList()

    fun updateContacts(newContacts: List<ContactEntity>) {
        contacts = newContacts
        rebuildSuggestions()
    }

    fun updateRecentNumbers(newRecent: List<RecentNumberEntry>) {
        recentNumbers = newRecent
        rebuildSuggestions()
    }

    private fun rebuildSuggestions() {
        val recentByPhone = recentNumbers.associateBy { normalizeKey(it.phone) }
        val byPhone = linkedMapOf<String, PhoneSuggestionItem>()

        // Add recent numbers first (most recent order)
        for (entry in recentNumbers.sortedByDescending { it.lastUsedMillis }) {
            val key = normalizeKey(entry.phone)
            if (!byPhone.containsKey(key)) {
                val subtitle = entry.label.ifBlank { "Recently entered" }
                byPhone[key] = PhoneSuggestionItem(
                    phone = entry.phone,
                    title = entry.phone,
                    subtitle = subtitle,
                    isContact = false,
                    lastUsedMillis = entry.lastUsedMillis
                )
            }
        }

        // Merge saved contacts (preserving contact name & note while keeping any recent timestamp)
        for (contact in contacts) {
            val key = normalizeKey(contact.phone)
            val recent = recentByPhone[key]
            val subtitle = buildString {
                append(contact.name)
                if (contact.description.isNotBlank()) {
                    append(" · ")
                    append(contact.description)
                }
            }
            byPhone[key] = PhoneSuggestionItem(
                phone = contact.phone,
                title = contact.phone,
                subtitle = subtitle,
                isContact = true,
                lastUsedMillis = recent?.lastUsedMillis ?: contact.updatedAt
            )
        }

        mergedSuggestions = byPhone.values
            .sortedByDescending { it.lastUsedMillis }
        filtered = mergedSuggestions.take(MAX_SUGGESTIONS)
        notifyDataSetChanged()
    }

    override fun getCount(): Int = filtered.size

    override fun getItem(position: Int): PhoneSuggestionItem = filtered[position]

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_phone_suggestion, parent, false)
        val iconContainer = view.findViewById<FrameLayout>(R.id.suggestion_icon_container)
        val iconView = view.findViewById<ImageView>(R.id.suggestion_icon)
        val phoneText = view.findViewById<TextView>(R.id.suggestion_phone)
        val labelText = view.findViewById<TextView>(R.id.suggestion_label)
        val badgeText = view.findViewById<TextView>(R.id.suggestion_type_badge)

        val item = getItem(position)
        phoneText.text = item.title
        labelText.text = item.subtitle

        if (item.isContact) {
            iconContainer.setBackgroundResource(R.drawable.circle_soft_blue_bg)
            iconView.setImageResource(R.drawable.ic_contacts)
            iconView.setColorFilter(ContextCompat.getColor(context, R.color.wapp_blue_accent))
            badgeText.text = context.getString(R.string.badge_saved_contact)
        } else {
            iconContainer.setBackgroundResource(R.drawable.circle_soft_amber_bg)
            iconView.setImageResource(R.drawable.ic_history)
            iconView.setColorFilter(ContextCompat.getColor(context, R.color.wapp_amber_dark))
            badgeText.text = context.getString(R.string.badge_recent_number)
        }
        return view
    }

    override fun getFilter(): Filter = object : Filter() {
        override fun performFiltering(constraint: CharSequence?): FilterResults {
            val rawQuery = constraint?.toString()?.trim()?.lowercase().orEmpty()
            val normalizedQuery = normalizeQuery(rawQuery)

            val matches = if (rawQuery.isEmpty()) {
                mergedSuggestions.take(MAX_SUGGESTIONS)
            } else {
                mergedSuggestions
                    .filter { item ->
                        val phoneLower = item.phone.lowercase()
                        val normalizedPhone = normalizeKey(item.phone)
                        phoneLower.contains(rawQuery) ||
                            (normalizedQuery.isNotEmpty() && normalizedPhone.contains(normalizedQuery)) ||
                            item.subtitle.lowercase().contains(rawQuery)
                    }
                    .sortedWith(
                        compareByDescending<PhoneSuggestionItem> {
                            it.phone.lowercase().startsWith(rawQuery) ||
                                (normalizedQuery.isNotEmpty() && normalizeKey(it.phone).startsWith(normalizedQuery))
                        }.thenByDescending { it.lastUsedMillis }
                    )
                    .take(MAX_SUGGESTIONS)
            }

            return FilterResults().apply {
                values = matches
                count = matches.size
            }
        }

        @Suppress("UNCHECKED_CAST")
        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            filtered = (results?.values as? List<PhoneSuggestionItem>) ?: emptyList()
            if (filtered.isNotEmpty()) {
                notifyDataSetChanged()
            } else {
                notifyDataSetInvalidated()
            }
        }

        override fun convertResultToString(resultValue: Any?): CharSequence {
            return when (resultValue) {
                is PhoneSuggestionItem -> resultValue.phone
                is ContactEntity -> resultValue.phone
                else -> resultValue?.toString().orEmpty()
            }
        }
    }

    companion object {
        const val MAX_SUGGESTIONS = 5

        fun normalizeKey(phone: String): String {
            val cleaned = phone.replace("\\s".toRegex(), "")
            return if (cleaned.startsWith("+233") && cleaned.length == 13) {
                "0" + cleaned.substring(4)
            } else if (cleaned.startsWith("233") && cleaned.length == 12) {
                "0" + cleaned.substring(3)
            } else {
                cleaned
            }
        }

        fun normalizeQuery(query: String): String {
            val cleaned = query.replace("\\s".toRegex(), "")
            return when {
                cleaned.startsWith("+233") -> "0" + cleaned.substring(4)
                cleaned.startsWith("233") -> "0" + cleaned.substring(3)
                else -> cleaned
            }
        }
    }
}
