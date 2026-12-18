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
    val lastUsedMillis: Long,
    internal val normalizedPhone: String = ContactAutoCompleteAdapter.normalizeKey(phone),
    internal val phoneLower: String = phone.lowercase(),
    internal val subtitleLower: String = subtitle.lowercase()
)

/**
 * High-speed autocomplete adapter combining saved Contacts and entered phone/merchant numbers.
 * Never shows recent numbers when the input is empty or below 5 characters; only performs lookup
 * starting at the 5th entered character so operators can tap to complete the field.
 */
class ContactAutoCompleteAdapter(
    context: Context
) : ArrayAdapter<PhoneSuggestionItem>(context, R.layout.item_phone_suggestion, mutableListOf()) {

    private var contacts: List<ContactEntity> = emptyList()
    private var recentNumbers: List<RecentNumberEntry> = emptyList()
    @Volatile
    private var mergedSuggestions: List<PhoneSuggestionItem> = emptyList()
    private var filtered: List<PhoneSuggestionItem> = emptyList()
    private var lastQuery: String = ""

    fun updateContacts(newContacts: List<ContactEntity>) {
        contacts = newContacts
        setMergedSuggestions(buildMergedSuggestions(contacts, recentNumbers))
    }

    fun updateRecentNumbers(newRecent: List<RecentNumberEntry>) {
        recentNumbers = newRecent
        setMergedSuggestions(buildMergedSuggestions(contacts, recentNumbers))
    }

    fun updateData(newContacts: List<ContactEntity>, newRecent: List<RecentNumberEntry>) {
        contacts = newContacts
        recentNumbers = newRecent
        setMergedSuggestions(buildMergedSuggestions(newContacts, newRecent))
    }

    fun setMergedSuggestions(precomputed: List<PhoneSuggestionItem>) {
        mergedSuggestions = precomputed
        filtered = if (lastQuery.length >= MIN_QUERY_LENGTH) {
            filterMatching(precomputed, lastQuery)
        } else {
            emptyList()
        }
        notifyDataSetChanged()
    }

    override fun getCount(): Int = filtered.size

    override fun getItem(position: Int): PhoneSuggestionItem = filtered[position]

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view: View
        val holder: ViewHolder
        if (convertView == null) {
            view = LayoutInflater.from(context).inflate(R.layout.item_phone_suggestion, parent, false)
            holder = ViewHolder(
                iconContainer = view.findViewById(R.id.suggestion_icon_container),
                iconView = view.findViewById(R.id.suggestion_icon),
                phoneText = view.findViewById(R.id.suggestion_phone),
                labelText = view.findViewById(R.id.suggestion_label),
                badgeText = view.findViewById(R.id.suggestion_type_badge)
            )
            view.tag = holder
        } else {
            view = convertView
            holder = view.tag as ViewHolder
        }

        val item = getItem(position)
        holder.phoneText.text = item.title
        holder.labelText.text = item.subtitle

        if (item.isContact) {
            holder.iconContainer.setBackgroundResource(R.drawable.circle_soft_blue_bg)
            holder.iconView.setImageResource(R.drawable.ic_contacts)
            holder.iconView.setColorFilter(ContextCompat.getColor(context, R.color.wapp_blue_accent))
            holder.badgeText.text = context.getString(R.string.badge_saved_contact)
        } else {
            holder.iconContainer.setBackgroundResource(R.drawable.circle_soft_amber_bg)
            holder.iconView.setImageResource(R.drawable.ic_history)
            holder.iconView.setColorFilter(ContextCompat.getColor(context, R.color.wapp_amber_dark))
            holder.badgeText.text = context.getString(R.string.badge_recent_number)
        }
        return view
    }

    override fun getFilter(): Filter = object : Filter() {
        override fun performFiltering(constraint: CharSequence?): FilterResults {
            val rawQuery = constraint?.toString()?.trim()?.lowercase().orEmpty()
            val matches = if (rawQuery.length < MIN_QUERY_LENGTH) {
                emptyList()
            } else {
                filterMatching(mergedSuggestions, rawQuery)
            }
            return FilterResults().apply {
                values = matches
                count = matches.size
            }
        }

        @Suppress("UNCHECKED_CAST")
        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            lastQuery = constraint?.toString()?.trim()?.lowercase().orEmpty()
            filtered = if (lastQuery.length < MIN_QUERY_LENGTH) {
                emptyList()
            } else {
                (results?.values as? List<PhoneSuggestionItem>) ?: emptyList()
            }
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

    private class ViewHolder(
        val iconContainer: FrameLayout,
        val iconView: ImageView,
        val phoneText: TextView,
        val labelText: TextView,
        val badgeText: TextView
    )

    companion object {
        const val MIN_QUERY_LENGTH = 5
        const val MAX_SUGGESTIONS = 6

        fun buildMergedSuggestions(
            contacts: List<ContactEntity>,
            recentNumbers: List<RecentNumberEntry>
        ): List<PhoneSuggestionItem> {
            val recentByKey = HashMap<String, RecentNumberEntry>(recentNumbers.size * 2 + 1)
            for (entry in recentNumbers) {
                recentByKey[normalizeKey(entry.phone)] = entry
            }

            val byPhone = LinkedHashMap<String, PhoneSuggestionItem>(contacts.size + recentNumbers.size + 4)

            for (entry in recentNumbers) {
                val key = normalizeKey(entry.phone)
                if (!byPhone.containsKey(key)) {
                    val subtitle = entry.label.ifBlank { "Saved number" }
                    byPhone[key] = PhoneSuggestionItem(
                        phone = entry.phone,
                        title = entry.phone,
                        subtitle = subtitle,
                        isContact = false,
                        lastUsedMillis = entry.lastUsedMillis,
                        normalizedPhone = key,
                        phoneLower = entry.phone.lowercase(),
                        subtitleLower = subtitle.lowercase()
                    )
                }
            }

            for (contact in contacts) {
                val key = normalizeKey(contact.phone)
                val recent = recentByKey[key]
                val subtitle = if (contact.description.isNotBlank()) {
                    "${contact.name} · ${contact.description}"
                } else {
                    contact.name
                }
                byPhone[key] = PhoneSuggestionItem(
                    phone = contact.phone,
                    title = contact.phone,
                    subtitle = subtitle,
                    isContact = true,
                    lastUsedMillis = recent?.lastUsedMillis ?: contact.updatedAt,
                    normalizedPhone = key,
                    phoneLower = contact.phone.lowercase(),
                    subtitleLower = subtitle.lowercase()
                )
            }

            return byPhone.values.sortedByDescending { it.lastUsedMillis }
        }

        private fun filterMatching(
            source: List<PhoneSuggestionItem>,
            rawQueryLower: String
        ): List<PhoneSuggestionItem> {
            if (rawQueryLower.length < MIN_QUERY_LENGTH || source.isEmpty()) return emptyList()
            val normalizedQuery = normalizeQuery(rawQueryLower)
            val prefixMatches = ArrayList<PhoneSuggestionItem>(MAX_SUGGESTIONS)
            val containsMatches = ArrayList<PhoneSuggestionItem>(MAX_SUGGESTIONS)

            for (item in source) {
                val isPrefix = item.phoneLower.startsWith(rawQueryLower) ||
                    (normalizedQuery.isNotEmpty() && item.normalizedPhone.startsWith(normalizedQuery))
                if (isPrefix) {
                    prefixMatches.add(item)
                } else if (
                    item.phoneLower.contains(rawQueryLower) ||
                    (normalizedQuery.isNotEmpty() && item.normalizedPhone.contains(normalizedQuery)) ||
                    item.subtitleLower.contains(rawQueryLower)
                ) {
                    containsMatches.add(item)
                }
            }

            if (prefixMatches.size >= MAX_SUGGESTIONS) {
                return prefixMatches.take(MAX_SUGGESTIONS)
            }
            val result = ArrayList<PhoneSuggestionItem>(MAX_SUGGESTIONS)
            result.addAll(prefixMatches)
            val remaining = MAX_SUGGESTIONS - result.size
            for (i in 0 until minOf(remaining, containsMatches.size)) {
                result.add(containsMatches[i])
            }
            return result
        }

        private fun stripWhitespace(raw: String): String {
            var hasSpace = false
            for (i in raw.indices) {
                if (raw[i].isWhitespace()) {
                    hasSpace = true
                    break
                }
            }
            if (!hasSpace) return raw
            val sb = StringBuilder(raw.length)
            for (i in raw.indices) {
                val c = raw[i]
                if (!c.isWhitespace()) sb.append(c)
            }
            return sb.toString()
        }

        fun normalizeKey(phone: String): String {
            val cleaned = stripWhitespace(phone)
            return if (cleaned.startsWith("+233") && cleaned.length == 13) {
                "0" + cleaned.substring(4)
            } else if (cleaned.startsWith("233") && cleaned.length == 12) {
                "0" + cleaned.substring(3)
            } else {
                cleaned
            }
        }

        fun normalizeQuery(query: String): String {
            val cleaned = stripWhitespace(query)
            return when {
                cleaned.startsWith("+233") -> "0" + cleaned.substring(4)
                cleaned.startsWith("233") -> "0" + cleaned.substring(3)
                else -> cleaned
            }
        }
    }
}
