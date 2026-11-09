package com.lightboat.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lightboat.app.databinding.DialogScriptReferencesBinding
import com.lightboat.app.databinding.ItemScriptReferenceBinding

/** Shows saved references only, including disabled entries; opening it never edits a draft. */
internal class ScriptReferencesDialog(
    activity: AppCompatActivity,
    private val config: AppConfig,
    private val script: SharedScript,
    private val manage: (() -> Unit)? = null,
) : AppCompatDialog(activity, R.style.Theme_Lightboat_ActionDialog), ResponsiveDialog {
    private val binding = DialogScriptReferencesBinding.inflate(activity.layoutInflater)
    private val profiles = config.profiles.filter { profile -> profile.scripts.any { it.scriptId == script.id } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(binding.root)
        ViewCompat.setAccessibilityHeading(binding.referencesTitle, true)
        binding.referencesScript.text = script.name
        binding.referencesSummary.text = context.getString(R.string.script_references_help, profiles.size)
        binding.emptyReferences.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
        binding.referencesList.visibility = if (profiles.isEmpty()) View.GONE else View.VISIBLE
        binding.referencesList.layoutManager = LinearLayoutManager(context)
        binding.referencesList.adapter = ReferenceAdapter()
        binding.closeReferences.setOnClickListener { dismiss() }
        binding.manageReferences.visibility = if (manage != null) View.VISIBLE else View.GONE
        binding.manageReferences.setOnClickListener { manage?.invoke() }
    }

    override fun onStart() { super.onStart(); updateLayout() }

    override fun updateLayout() {
        DialogLayout.apply(window, binding.root, DialogLayout.width(context),
            (context.resources.displayMetrics.heightPixels * 0.86f).toInt())
    }

    private inner class ReferenceAdapter : RecyclerView.Adapter<ReferenceAdapter.Holder>() {
        inner class Holder(val row: ItemScriptReferenceBinding) : RecyclerView.ViewHolder(row.root)
        override fun getItemCount() = profiles.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            ItemScriptReferenceBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val profile = profiles[position]
            val enabled = profile.scripts.first { it.scriptId == script.id }.enabled
            val row = holder.row
            row.referenceName.text = profile.name
            row.referenceCategory.text = config.categories[profile.categoryId] ?: context.getString(R.string.category_none)
            row.referenceState.setText(if (enabled) R.string.script_enabled else R.string.script_disabled)
            row.referenceState.setTextColor(context.getColor(if (enabled) R.color.accent else R.color.muted))
            row.referenceUrl.text = profile.url.substringBefore('?').substringBefore('#')
        }
    }
}
