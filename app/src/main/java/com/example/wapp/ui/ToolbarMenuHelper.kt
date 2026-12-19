package com.example.wapp.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Menu
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.MenuCompat
import com.example.wapp.R
import com.google.android.material.appbar.MaterialToolbar

/**
 * Enhances MaterialToolbar overflow/sub-menus with visible tinted icons,
 * clean group dividers, and danger styling for destructive actions.
 */
object ToolbarMenuHelper {

    private val DESTRUCTIVE_IDS = setOf(
        R.id.action_clear_history,
        R.id.action_clear_notes,
        R.id.action_block_agent
    )

    @SuppressLint("RestrictedApi")
    fun styleToolbarMenu(context: Context, toolbar: MaterialToolbar) {
        val menu = toolbar.menu ?: return
        runCatching {
            MenuCompat.setGroupDividerEnabled(menu, true)
        }
        enableOptionalIcons(menu)
        applyItemTints(context, menu)
    }

    private fun enableOptionalIcons(menu: Menu) {
        runCatching {
            val method = menu.javaClass.getDeclaredMethod("setOptionalIconsVisible", Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(menu, true)
        }
    }

    fun applyItemTints(context: Context, menu: Menu) {
        val defaultIconColor = ContextCompat.getColor(context, R.color.wapp_text_secondary)
        val toolbarIconColor = ContextCompat.getColor(context, R.color.wapp_text_primary)
        val dangerColor = ContextCompat.getColor(context, R.color.wapp_status_failed)

        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            val isDestructive = item.itemId in DESTRUCTIVE_IDS
            val isPinnedAction = item.itemId == R.id.action_messages || item.itemId == R.id.action_history

            item.icon?.let { raw ->
                val wrapped = DrawableCompat.wrap(raw.mutate())
                val tint = when {
                    isDestructive -> dangerColor
                    isPinnedAction -> toolbarIconColor
                    else -> defaultIconColor
                }
                DrawableCompat.setTint(wrapped, tint)
                item.icon = wrapped
            }

            if (isDestructive) {
                val baseTitle = item.title?.toString().orEmpty()
                if (baseTitle.isNotEmpty()) {
                    val span = SpannableString(baseTitle)
                    span.setSpan(ForegroundColorSpan(dangerColor), 0, span.length, 0)
                    item.title = span
                }
            }
        }
    }

    fun tintDrawable(context: Context, @ColorRes colorRes: Int): Int {
        return runCatching { ContextCompat.getColor(context, colorRes) }.getOrDefault(Color.DKGRAY)
    }
}
