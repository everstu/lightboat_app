package com.lightboat.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lightboat.app.databinding.DialogScriptAssociationBinding
import com.lightboat.app.databinding.ItemAssociationHeaderBinding
import com.lightboat.app.databinding.ItemScriptAssociationBinding

internal class ScriptAssociationDialog(
    activity: AppCompatActivity,
    private val config: AppConfig,
    private val script: SharedScript,
    private val save: (Set<String>) -> Boolean,
) : AppCompatDialog(activity, R.style.Theme_Lightboat_ActionDialog), ResponsiveDialog {
    private val binding = DialogScriptAssociationBinding.inflate(activity.layoutInflater)
    private val header = ItemAssociationHeaderBinding.inflate(activity.layoutInflater)
    private val selected = config.profiles.filter { profile -> profile.scripts.any { it.scriptId == script.id } }
        .mapTo(mutableSetOf()) { it.id }
    private var filter = ProfileFilter()
    private var visible = config.profiles
    private val entries = EntryAdapter()
    private val layoutChanged = ViewTreeObserver.OnGlobalLayoutListener { updateLayout() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(binding.root)
        ViewCompat.setAccessibilityHeading(binding.associationTitle, true)
        binding.associationScript.text = script.name
        binding.associationList.layoutManager = LinearLayoutManager(context)
        binding.associationList.adapter = ConcatAdapter(HeaderAdapter(), entries)
        binding.associationList.itemAnimator = null
        binding.associationSearch.doAfterTextChanged { refresh() }
        binding.associationSearch.setOnEditorActionListener { _, _, _ ->
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(binding.root.windowToken, 0)
            binding.root.requestFocus()
            true
        }
        header.selectVisibleAssociations.setOnClickListener {
            val eligible = visible.filter(::canAssociate)
            if (eligible.all { it.id in selected }) selected.removeAll(eligible.map { it.id }.toSet())
            else selected.addAll(eligible.map { it.id })
            refresh()
        }
        binding.cancelAssociations.setOnClickListener { dismiss() }
        binding.saveAssociations.setOnClickListener { if (save(selected.toSet())) dismiss() }
        refresh()
        binding.root.requestFocus()
    }

    private fun canAssociate(profile: Profile) =
        profile.scripts.any { it.scriptId == script.id } || profile.scripts.size < AppConfig.MAX_PROFILE_SCRIPTS

    @SuppressLint("NotifyDataSetChanged")
    private fun refresh() {
        visible = filter.apply(config, binding.associationSearch.text.toString())
        bindProfileCategoryFilter(header.associationCategory, config, filter) { next -> filter = next; refresh() }
        val eligible = visible.filter(::canAssociate)
        header.selectVisibleAssociations.isEnabled = eligible.isNotEmpty()
        header.selectVisibleAssociations.isChecked = eligible.isNotEmpty() && eligible.all { it.id in selected }
        header.associationResults.text = context.getString(R.string.script_association_results, visible.size)
        header.emptyAssociations.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        header.emptyAssociations.setText(if (config.profiles.isEmpty()) R.string.script_association_empty else R.string.profiles_filter_empty)
        binding.associationSelected.text = context.getString(R.string.script_association_selected, selected.size, config.profiles.size)
        binding.saveAssociations.isEnabled = config.profiles.isNotEmpty()
        entries.notifyDataSetChanged()
    }

    override fun onStart() {
        super.onStart()
        @Suppress("DEPRECATION") // Floating dialogs also need IME resizing on Android 8–10.
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        binding.root.viewTreeObserver.addOnGlobalLayoutListener(layoutChanged)
        updateLayout()
    }

    override fun onStop() {
        binding.root.viewTreeObserver.removeOnGlobalLayoutListener(layoutChanged)
        super.onStop()
    }

    override fun updateLayout() {
        // Floating windows can consume the IME insets; the visible frame excludes the keyboard.
        val visible = Rect().also { window?.decorView?.getWindowVisibleDisplayFrame(it) }
        val metrics = context.resources.displayMetrics
        val keyboard = visible.height() > 0 && metrics.heightPixels - visible.bottom > DialogLayout.dp(context, 100)
        binding.associationScript.visibility = if (keyboard) View.GONE else View.VISIBLE
        val horizontal = context.resources.getDimensionPixelSize(R.dimen.ui_page_inset)
        val vertical = if (keyboard) DialogLayout.dp(context, 8) else horizontal
        if (binding.root.paddingTop != vertical) binding.root.setPadding(horizontal, vertical, horizontal, vertical)
        val maximum = (metrics.heightPixels * 0.86f).toInt()
        val height = if (visible.height() > 0) minOf(maximum, visible.height() - DialogLayout.dp(context, 16)) else maximum
        DialogLayout.apply(window, binding.root, DialogLayout.width(context),
            height.coerceAtLeast(1))
    }

    private inner class HeaderAdapter : RecyclerView.Adapter<HeaderAdapter.Holder>() {
        inner class Holder : RecyclerView.ViewHolder(header.root)
        override fun getItemCount() = 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder()
        override fun onBindViewHolder(holder: Holder, position: Int) = Unit
    }

    private inner class EntryAdapter : RecyclerView.Adapter<EntryAdapter.Holder>() {
        inner class Holder(val row: ItemScriptAssociationBinding) : RecyclerView.ViewHolder(row.root)
        override fun getItemCount() = visible.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            ItemScriptAssociationBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val profile = visible[position]
            val row = holder.row
            val reference = profile.scripts.firstOrNull { it.scriptId == script.id }
            val eligible = canAssociate(profile)
            row.associationName.text = profile.name
            row.associationUrl.text = profile.url.substringBefore('?').substringBefore('#')
            row.associationCategoryName.text = config.categories[profile.categoryId] ?: context.getString(R.string.category_none)
            row.associationState.text = when {
                profile.id in selected -> context.getString(R.string.script_association_linked,
                    context.getString(if (reference?.enabled != false) R.string.script_enabled else R.string.script_disabled))
                !eligible -> context.getString(R.string.script_association_full, AppConfig.MAX_PROFILE_SCRIPTS)
                else -> context.getString(R.string.script_association_unlinked)
            }
            row.associateProfile.isChecked = profile.id in selected
            row.associateProfile.isEnabled = eligible
            row.associateProfile.contentDescription = context.getString(R.string.script_association_description, profile.name)
            row.root.isActivated = profile.id in selected
            row.root.alpha = if (eligible) 1f else 0.55f
            row.root.setOnClickListener { if (eligible) row.associateProfile.performClick() }
            row.associateProfile.setOnClickListener {
                if (!selected.remove(profile.id)) selected.add(profile.id)
                refresh()
            }
        }
    }
}
