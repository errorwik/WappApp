package com.example.wapp

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.appcompat.widget.SearchView

/**
 * Configures an AppCompat SearchView so tapping anywhere inside the search pill
 * expands/focuses the text field and raises the keyboard, not just tapping the search icon.
 */
object SearchViewHelper {

    fun enableFullBoxClick(searchView: SearchView) {
        searchView.setIconifiedByDefault(false)
        if (searchView.isIconified) {
            searchView.isIconified = false
        }
        searchView.isClickable = true
        searchView.isFocusable = true
        searchView.clearFocus()

        val focusAndShowKeyboard = View.OnClickListener {
            activateSearchInput(searchView)
        }

        searchView.setOnClickListener(focusAndShowKeyboard)

        val containerIds = intArrayOf(
            androidx.appcompat.R.id.search_bar,
            androidx.appcompat.R.id.search_edit_frame,
            androidx.appcompat.R.id.search_plate,
            androidx.appcompat.R.id.search_mag_icon
        )
        for (id in containerIds) {
            searchView.findViewById<View>(id)?.setOnClickListener(focusAndShowKeyboard)
        }

        searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)?.let { edit ->
            edit.isFocusable = true
            edit.isFocusableInTouchMode = true
            edit.isClickable = true
            edit.setOnClickListener {
                activateSearchInput(searchView)
            }
        }
    }

    fun activateSearchInput(searchView: SearchView) {
        if (searchView.isIconified) {
            searchView.isIconified = false
        }
        val srcText = searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)
        if (srcText != null) {
            srcText.requestFocus()
            srcText.setSelection(srcText.text?.length ?: 0)
            val imm = searchView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(srcText, InputMethodManager.SHOW_IMPLICIT)
        } else {
            searchView.requestFocus()
        }
    }
}
