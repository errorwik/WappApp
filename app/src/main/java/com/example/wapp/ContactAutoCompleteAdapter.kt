package com.example.wapp

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.TextView
import com.example.wapp.data.local.entity.ContactEntity

/**
 * Autocomplete adapter matching contacts by name, phone number, or description,
 * displaying "Name · Phone" in the dropdown while inserting the normalized phone number.
 */
class ContactAutoCompleteAdapter(
    context: Context
) : ArrayAdapter<ContactEntity>(context, android.R.layout.simple_dropdown_item_1line, mutableListOf()) {

    private var allContacts: List<ContactEntity> = emptyList()
    private var filtered: List<ContactEntity> = emptyList()

    fun updateContacts(contacts: List<ContactEntity>) {
        allContacts = contacts
        filtered = contacts
        notifyDataSetChanged()
    }

    override fun getCount(): Int = filtered.size

    override fun getItem(position: Int): ContactEntity = filtered[position]

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(android.R.layout.simple_dropdown_item_1line, parent, false)
        val textView = view.findViewById<TextView>(android.R.id.text1)
        val item = getItem(position)
        val label = buildString {
            append(item.name)
            append(" · ")
            append(item.phone)
            if (item.description.isNotBlank()) {
                append(" (")
                append(item.description)
                append(")")
            }
        }
        textView.text = label
        return view
    }

    override fun getFilter(): Filter = object : Filter() {
        override fun performFiltering(constraint: CharSequence?): FilterResults {
            val q = constraint?.toString()?.trim()?.lowercase().orEmpty()
            val matches = if (q.isEmpty()) {
                allContacts
            } else {
                allContacts.filter { c ->
                    c.name.lowercase().contains(q) ||
                        c.phone.lowercase().contains(q) ||
                        c.description.lowercase().contains(q)
                }
            }
            return FilterResults().apply {
                values = matches
                count = matches.size
            }
        }

        @Suppress("UNCHECKED_CAST")
        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            filtered = (results?.values as? List<ContactEntity>) ?: emptyList()
            if (filtered.isNotEmpty()) {
                notifyDataSetChanged()
            } else {
                notifyDataSetInvalidated()
            }
        }

        override fun convertResultToString(resultValue: Any?): CharSequence {
            return (resultValue as? ContactEntity)?.phone ?: ""
        }
    }
}
